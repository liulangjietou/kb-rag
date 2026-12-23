#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
企业评测集离线校验器（verify_eval_suites.py）。

严格对齐 kb-rag-server 后端校验与命中判定逻辑：
1. 校验 manifest.json 中全部文档存在且 SHA-256 哈希一致；
2. 校验 datasets/*.json 的字段契约（对齐 EvalCaseRequest 与 EvalDatasetService#validate）；
3. 校验每条 SPAN 证据均为对应文档解析文本的精确连续子串（采用与
   OverlapRatioCalculator / ChunkTextHasher 完全一致的 NFKC + 去空白 + 去 '*' 归一化）；
4. 统计各套件、业务域、锚定类型、单/多轮、拒答与多证据分布；
5. 校验正式版多库回放样本（replay/）：语料哈希、引用关系、答案要点确有出处，
   以及“仅图表能回答”“发布后新增”两类样本没有在其他文字里泄露答案。

用法：
    python3 verify_eval_suites.py
"""

from __future__ import annotations

import hashlib
import json
import sys
import unicodedata
from collections import Counter
from pathlib import Path
from typing import Dict, List, Tuple

from docx import Document as DocxDocument
import fitz
import openpyxl

SUITE_DIR = Path(__file__).resolve().parent.parent
REPLAY_FILE = "replay/released-multi-kb.json"
MAX_NOTE_LENGTH = 1024
VALID_ANCHOR_TYPES = {"SPAN", "DOCUMENT"}
VALID_ROLES = {"user", "assistant"}


def log_info(msg: str) -> None:
    print(f"[INFO]  {msg}")


def log_error(msg: str) -> None:
    print(f"[ERROR] {msg}", file=sys.stderr)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def normalize_for_overlap(text: str) -> str:
    """对齐 Java 侧 ChunkTextHasher#normalize + OverlapRatioCalculator#normalize。"""
    if not text:
        return ""
    nfkc = unicodedata.normalize("NFKC", text)
    return "".join(ch for ch in nfkc if not ch.isspace() and ch != "*")


def extract_document_text(path: Path) -> str:
    """按文档格式抽取与 kb-rag-parser 一致的文本内容，用于校验 SPAN 精确子串。"""
    ext = path.suffix.lower()
    if ext in {".md", ".txt"}:
        return path.read_text(encoding="utf-8")
    if ext == ".docx":
        doc = DocxDocument(str(path))
        parts = [p.text for p in doc.paragraphs if p.text]
        for table in doc.tables:
            for row in table.rows:
                parts.append("\t".join(cell.text for cell in row.cells))
        return "\n".join(parts)
    if ext == ".xlsx":
        wb = openpyxl.load_workbook(str(path), data_only=True, read_only=True)
        try:
            parts: List[str] = []
            for sheet in wb.worksheets:
                parts.append(f"## Sheet: {sheet.title}")
                for row in sheet.iter_rows(values_only=True):
                    cells = ["" if v is None else str(v) for v in row]
                    parts.append("| " + " | ".join(cells) + " |")
            return "\n".join(parts)
        finally:
            wb.close()
    if ext == ".pdf":
        pdf = fitz.open(str(path))
        try:
            return "\n".join(page.get_text() for page in pdf)
        finally:
            pdf.close()
    raise ValueError(f"unsupported document extension: {ext}")


def verify_suite(suite_dir: Path = SUITE_DIR) -> Tuple[List[str], Dict[str, object]]:
    """执行全量离线校验，返回 (错误列表, 统计摘要)。"""
    errors: List[str] = []
    manifest_path = suite_dir / "manifest.json"
    if not manifest_path.is_file():
        return [f"manifest.json not found under {suite_dir}"], {}

    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    doc_hashes: Dict[str, str] = {}
    doc_norm_texts: Dict[str, str] = {}

    for doc_entry in manifest.get("documents", []):
        rel_name = doc_entry["file_name"]
        doc_path = suite_dir / rel_name
        if not doc_path.is_file():
            errors.append(f"missing document file: {rel_name}")
            continue
        actual_hash = sha256_file(doc_path)
        expected_hash = doc_entry.get("content_hash_sha256", "")
        if actual_hash.lower() != expected_hash.lower():
            errors.append(
                f"manifest hash mismatch for {rel_name}: expected={expected_hash}, actual={actual_hash}"
            )
        doc_hashes[rel_name] = actual_hash
        doc_norm_texts[rel_name] = normalize_for_overlap(extract_document_text(doc_path))

    seen_case_ids = set()
    stats = {
        "total_cases": 0,
        "suites": {},
        "domains": Counter(),
        "categories": Counter(),
        "difficulties": Counter(),
        "anchor_types": Counter(),
        "multi_turn_count": 0,
        "single_turn_count": 0,
        "refusal_count": 0,
        "multi_evidence_count": 0,
        "doc_coverage": Counter(),
    }

    for ds_entry in manifest.get("datasets", []):
        ds_rel = ds_entry["file_name"]
        ds_path = suite_dir / ds_rel
        if not ds_path.is_file():
            errors.append(f"missing dataset file: {ds_rel}")
            continue

        ds_data = json.loads(ds_path.read_text(encoding="utf-8"))
        cases = ds_data.get("cases", [])
        if ds_entry.get("case_count") != len(cases):
            errors.append(
                f"case_count mismatch in {ds_rel}: manifest={ds_entry.get('case_count')}, actual={len(cases)}"
            )

        stats["suites"][ds_data.get("suite_id", ds_rel)] = len(cases)

        for idx, case in enumerate(cases):
            cid = case.get("case_id", f"{ds_rel}#{idx}")
            if cid in seen_case_ids:
                errors.append(f"duplicate case_id: {cid}")
            seen_case_ids.add(cid)
            stats["total_cases"] += 1

            query = (case.get("query") or "").strip()
            if not query:
                errors.append(f"{cid}: query must not be blank")

            anchor_type = str(case.get("anchor_type") or "").upper()
            if anchor_type not in VALID_ANCHOR_TYPES:
                errors.append(f"{cid}: invalid anchor_type={anchor_type}")
            stats["anchor_types"][anchor_type] += 1

            expected_refusal = bool(case.get("expected_refusal", False))
            evidences = case.get("evidences")
            if not isinstance(evidences, list):
                errors.append(f"{cid}: evidences must be a list")
                evidences = []

            if expected_refusal:
                stats["refusal_count"] += 1
                if len(evidences) != 0:
                    errors.append(f"{cid}: expected_refusal=true should have empty evidences")
            else:
                if len(evidences) == 0:
                    errors.append(f"{cid}: expected_refusal=false requires at least one evidence")
                if len(evidences) >= 2:
                    stats["multi_evidence_count"] += 1

            if not (case.get("expected_answer") or "").strip():
                errors.append(f"{cid}: expected_answer should not be blank")

            note = case.get("note") or ""
            if len(note) > MAX_NOTE_LENGTH:
                errors.append(f"{cid}: note exceeds {MAX_NOTE_LENGTH} chars")

            messages = case.get("messages")
            if messages:
                stats["multi_turn_count"] += 1
                if not isinstance(messages, list):
                    errors.append(f"{cid}: messages must be a list or null")
                else:
                    for m_idx, msg in enumerate(messages):
                        role = msg.get("role")
                        content = (msg.get("content") or "").strip()
                        if role not in VALID_ROLES:
                            errors.append(f"{cid}: message[{m_idx}] invalid role={role}")
                        if not content:
                            errors.append(f"{cid}: message[{m_idx}] content must not be blank")
            else:
                stats["single_turn_count"] += 1

            stats["domains"][case.get("domain", "unknown")] += 1
            stats["categories"][case.get("category", "unknown")] += 1
            stats["difficulties"][case.get("difficulty", "unknown")] += 1

            for e_idx, ev in enumerate(evidences):
                doc_ref = ev.get("doc_ref") or {}
                file_name = doc_ref.get("file_name")
                ev_hash = doc_ref.get("content_hash_sha256", "")
                if file_name not in doc_hashes:
                    errors.append(f"{cid}: evidence[{e_idx}] unknown doc_ref file_name={file_name}")
                    continue
                if ev_hash.lower() != doc_hashes[file_name].lower():
                    errors.append(
                        f"{cid}: evidence[{e_idx}] hash mismatch for {file_name}: "
                        f"expected={doc_hashes[file_name]}, got={ev_hash}"
                    )
                stats["doc_coverage"][file_name] += 1

                if anchor_type == "SPAN":
                    span = (ev.get("span") or "").strip()
                    if not span:
                        errors.append(f"{cid}: evidence[{e_idx}] SPAN anchor requires non-blank span")
                        continue
                    norm_span = normalize_for_overlap(span)
                    if not norm_span or norm_span not in doc_norm_texts[file_name]:
                        errors.append(
                            f"{cid}: evidence[{e_idx}] span not found verbatim in {file_name}: {span[:60]!r}"
                        )

    # 确认全部文档均被至少一条用例覆盖
    for rel_name in doc_hashes:
        if stats["doc_coverage"][rel_name] == 0:
            errors.append(f"document has zero eval case coverage: {rel_name}")

    return errors, stats


def verify_replay(suite_dir: Path = SUITE_DIR) -> Tuple[List[str], Dict[str, int]]:
    """校验正式版多库回放样本，返回 (错误列表, 各场景题数)。"""
    errors: List[str] = []
    replay = json.loads((suite_dir / REPLAY_FILE).read_text(encoding="utf-8"))
    aliases = {kb["alias"] for kb in replay["knowledge_bases"]}
    texts: Dict[str, str] = {}
    for group in ("documents", "late_documents"):
        for doc in replay[group]:
            name, path = doc["file_name"], suite_dir / doc["file_name"]
            if doc["kb"] not in aliases:
                errors.append(f"replay: unknown knowledge base {doc['kb']} for {name}")
            if not path.is_file():
                errors.append(f"replay: missing document file: {name}")
                continue
            if sha256_file(path) != doc["content_hash_sha256"]:
                errors.append(f"replay: hash mismatch for {name}")
            texts[name] = normalize_for_overlap(extract_document_text(path))
    released = {doc["file_name"] for doc in replay["documents"]}
    late = {doc["file_name"] for doc in replay["late_documents"]}

    scenarios: Counter = Counter()
    seen = set()
    for case in replay["cases"]:
        cid, scenario = case["case_id"], case["scenario"]
        scenarios[scenario] += 1
        if cid in seen:
            errors.append(f"{cid}: duplicate case_id")
        seen.add(cid)
        if not case["query"].strip():
            errors.append(f"{cid}: query must not be blank")
        for kb in case["required_kbs"] + case["excluded_kbs"]:
            if kb not in aliases:
                errors.append(f"{cid}: unknown knowledge base {kb}")
        for name in case["required_docs"] + case["forbidden_docs"]:
            if name not in released:
                errors.append(f"{cid}: document is not part of the released corpus: {name}")

        required_text = "".join(texts.get(name, "") for name in case["required_docs"])
        if scenario == "figure_only":
            # 要点一旦出现在文字层，这道题就测不出图表能力
            for token in case.get("figure_text") or case["answer_contains"]:
                if any(normalize_for_overlap(token) in texts.get(name, "") for name in released):
                    errors.append(f"{cid}: figure-only text also appears in the text layer: {token}")
        else:
            for token in case["answer_contains"]:
                if normalize_for_overlap(token) not in required_text:
                    errors.append(f"{cid}: expected answer text has no source: {token}")
        if scenario == "post_release":
            for token in case["answer_excludes"]:
                norm = normalize_for_overlap(token)
                if any(norm in texts.get(name, "") for name in released):
                    errors.append(f"{cid}: post-release text already exists in the released corpus: {token}")
                if not any(norm in texts.get(name, "") for name in late):
                    errors.append(f"{cid}: post-release text has no source: {token}")
    return errors, dict(scenarios)


def main() -> int:
    errors, stats = verify_suite(SUITE_DIR)
    replay_errors, scenarios = verify_replay(SUITE_DIR)
    errors = errors + replay_errors
    if errors:
        for err in errors:
            log_error(err)
        log_error(f"verification failed with {len(errors)} error(s)")
        return 1

    log_info(f"verification passed: total_cases={stats['total_cases']}")
    log_info(f"suites={dict(stats['suites'])}")
    log_info(f"domains={dict(stats['domains'])}")
    log_info(f"anchor_types={dict(stats['anchor_types'])}")
    log_info(
        f"turns: single_turn={stats['single_turn_count']}, multi_turn={stats['multi_turn_count']}"
    )
    log_info(
        f"special: refusal={stats['refusal_count']}, multi_evidence={stats['multi_evidence_count']}"
    )
    log_info(f"difficulties={dict(stats['difficulties'])}")
    log_info(f"doc_coverage={dict(stats['doc_coverage'])}")
    log_info(f"released replay scenarios={scenarios}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
