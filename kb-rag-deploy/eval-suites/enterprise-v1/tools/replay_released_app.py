#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
已发布应用的多知识库回放工具（replay_released_app.py）。

发布门禁按评测集所属的单个知识库执行，正式请求还要经过多库路由和跨库竞争，因此单库成绩不能代表正式版效果。
本工具直接调用开放接口 POST /api/v1/knowledge/chat，逐题核对：
1. 由哪个应用版本提供服务，是否为正式版；
2. 路由选中了哪些知识库，路由是否回退为全库检索；
3. 回答中实际引用（正文里的 [n]）的文档，以及引用的文档版本是否为发布时的版本；
4. 发布后新增或更新的文档是否混入正式版的引用材料。

三步使用：
    prepare      建立 4 个回放知识库并上传语料，记录发布时的文档版本；随后在控制台建应用并发布
    upload-late  应用发布完成后，再上传“发布后新增”的文档
    run          用应用的 API Key 回放，输出逐题结果和 JSON 报告

prepare / upload-late 用控制台令牌 KB_RAG_TOKEN，run 用开放接口密钥 KB_RAG_API_KEY。
仅依赖标准库。日志正文使用英文，注释使用中文。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
import unicodedata
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence

from import_eval_suite import (
    DEFAULT_BASE_URL,
    ApiError,
    KbRagClient,
    log_error,
    log_info,
    resolve_or_create_kb,
    sync_documents,
    wait_for_documents_indexed,
)

SUITE_DIR = Path(__file__).resolve().parent.parent
REPLAY_FILE = "replay/released-multi-kb.json"
CHAT_PATH = "/api/v1/knowledge/chat"
SCENARIO_POST_RELEASE = "post_release"
STAGE_RELEASE = "release"
ROUTE_FALLBACK = "route_fallback_all"

# 代码、图片和链接里的方括号不是引用，与服务端 AnswerCitationValidator 的口径一致
_NOT_CITATION = re.compile(r"```.*?```|`[^`]*`|!?\[[^\]]*\]\([^)]*\)", re.S)
_CITATION = re.compile(r"\[(\d{1,9})\]")
# 公文文号中的年份，如 国发[2024]3号
_DOC_YEAR = re.compile(r"(?<=[\u4e00-\u9fa5])\[(?:19|20)\d{2}\]")


def normalize(text: str) -> str:
    """统一全半角并去掉空白与强调符，避免“3 月 31 日”和“3月31日”被判为不同。"""
    return "".join(ch for ch in unicodedata.normalize("NFKC", text or "") if not ch.isspace() and ch != "*")


def cited_indexes(answer: str) -> List[int]:
    """按出现顺序返回正文引用的编号，去重。"""
    body = _DOC_YEAR.sub("", _NOT_CITATION.sub("", answer or ""))
    return list(dict.fromkeys(int(m) for m in _CITATION.findall(body)))


def load_replay(suite_dir: Path) -> Dict[str, Any]:
    return json.loads((suite_dir / REPLAY_FILE).read_text(encoding="utf-8"))


def sync_kb_documents(client: KbRagClient, kb_id: str, suite_dir: Path, documents: List[Dict[str, Any]],
                      timeout_sec: int, poll_sec: float) -> Dict[str, Dict[str, str]]:
    """上传缺少的文档并等待就绪，返回 {语料相对路径: {doc_id, version_id}}。"""
    ids = sync_documents(client, kb_id, suite_dir, {"documents": documents}, skip_upload=False)
    wanted = {doc["file_name"]: ids[Path(doc["file_name"]).name] for doc in documents}
    wait_for_documents_indexed(client, kb_id, list(wanted.values()), timeout_sec, poll_sec)
    versions = {row["doc_id"]: row.get("current_version_id") for row in client.list_documents(kb_id)}
    missing = [name for name, doc_id in wanted.items() if not versions.get(doc_id)]
    if missing:
        raise RuntimeError(f"documents without a current version: {', '.join(missing)}")
    return {name: {"doc_id": doc_id, "version_id": versions[doc_id]} for name, doc_id in wanted.items()}


def prepare(client: KbRagClient, replay: Dict[str, Any], suite_dir: Path,
            timeout_sec: int, poll_sec: float) -> Dict[str, Any]:
    """建库、上传并记录发布时的文档版本。发布后的语料变化都以这份记录为基准。"""
    bindings: Dict[str, Any] = {"knowledge_bases": {}, "documents": {}, "late_documents": {}, "index_configs": {}}
    configs = {}
    for kb in replay["knowledge_bases"]:
        kb_id = resolve_or_create_kb(client, None, kb["name"], kb["description"])
        bindings["knowledge_bases"][kb["alias"]] = kb_id
        documents = [doc for doc in replay["documents"] if doc["kb"] == kb["alias"]]
        bindings["documents"].update(
            sync_kb_documents(client, kb_id, suite_dir, documents, timeout_sec, poll_sec))
        configs[kb_id] = kb["alias"]
    for row in client.list_kbs():
        if row.get("kb_id") in configs:
            bindings["index_configs"][configs[row["kb_id"]]] = row.get("index_config")
    return bindings


def upload_late(client: KbRagClient, replay: Dict[str, Any], bindings: Dict[str, Any], suite_dir: Path,
                timeout_sec: int, poll_sec: float) -> None:
    for alias, kb_id in bindings["knowledge_bases"].items():
        documents = [doc for doc in replay["late_documents"] if doc["kb"] == alias]
        if documents:
            bindings["late_documents"].update(
                sync_kb_documents(client, kb_id, suite_dir, documents, timeout_sec, poll_sec))


def call_chat(base_url: str, api_key: str, payload: Dict[str, Any], timeout_sec: int) -> Dict[str, Any]:
    request = urllib.request.Request(
        base_url.rstrip("/") + CHAT_PATH,
        data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json; charset=utf-8",
                 "Accept": "application/json"},
        method="POST")
    try:
        with urllib.request.urlopen(request, timeout=timeout_sec) as response:
            envelope = json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        raise ApiError(f"HTTP {exc.code}: {exc.read().decode('utf-8', errors='replace')[:300]}",
                       status_code=exc.code) from exc
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        raise ApiError(f"request failed: {exc}") from exc
    if not isinstance(envelope, dict) or envelope.get("code") != "OK" or not isinstance(envelope.get("data"), dict):
        raise ApiError(f"unexpected response: {str(envelope)[:300]}")
    return envelope["data"]


def judge(case: Dict[str, Any], data: Dict[str, Any], bindings: Dict[str, Any],
          app_version: Optional[str]) -> Dict[str, Any]:
    """逐项核对一次正式版回答，返回实际引用和全部不符合项。"""
    problems: List[str] = []
    released = bindings["documents"]
    name_by_doc = {row["doc_id"]: name for name, row in released.items()}
    late_by_doc = {row["doc_id"]: name for name, row in bindings["late_documents"].items()}
    alias_by_kb = {kb_id: alias for alias, kb_id in bindings["knowledge_bases"].items()}

    if data.get("target_stage") != STAGE_RELEASE:
        problems.append(f"served by stage {data.get('target_stage')}, expected {STAGE_RELEASE}")
    if app_version and data.get("app_version") != app_version:
        problems.append(f"served by app version {data.get('app_version')}, expected {app_version}")

    routed = [alias_by_kb.get(kb_id, kb_id) for kb_id in data.get("routed_kb_ids") or []]
    degraded = data.get("degraded") or []
    if ROUTE_FALLBACK in degraded:
        problems.append("routing fell back to every linked knowledge base")
    problems += [f"required knowledge base not routed: {kb}" for kb in case["required_kbs"] if kb not in routed]
    problems += [f"unrelated knowledge base routed: {kb}" for kb in case["excluded_kbs"] if kb in routed]

    references = data.get("references") or []
    material = []
    for node in references:
        doc_id, version_id = node.get("doc_id"), node.get("document_version_id")
        name = name_by_doc.get(doc_id)
        material.append({"file_name": name or late_by_doc.get(doc_id) or doc_id, "document_version_id": version_id})
        if name is None:
            # 发布快照之外的文档一律视为混入，不要求提前知道它是哪一篇
            problems.append(f"reference outside the released corpus: {material[-1]['file_name']}")
        elif version_id != released[name]["version_id"]:
            problems.append(f"reference version differs from the released one: {name} {version_id}")

    answer = data.get("answer") or ""
    indexes = cited_indexes(answer)
    out_of_range = [i for i in indexes if not 1 <= i <= len(references)]
    if out_of_range:
        problems.append(f"citation index out of range: {out_of_range}")
    cited = [material[i - 1] for i in indexes if 1 <= i <= len(references)]
    cited_names = {row["file_name"] for row in cited}
    problems += [f"required document not cited: {n}" for n in case["required_docs"] if n not in cited_names]
    problems += [f"forbidden document cited: {n}" for n in case["forbidden_docs"] if n in cited_names]

    normalized = normalize(answer)
    if not normalized:
        problems.append("empty answer")
    problems += [f"answer lacks: {t}" for t in case["answer_contains"] if normalize(t) not in normalized]
    problems += [f"answer must not contain: {t}" for t in case["answer_excludes"] if normalize(t) in normalized]

    return {"case_id": case["case_id"], "scenario": case["scenario"], "passed": not problems,
            "problems": list(dict.fromkeys(problems)), "routed_kbs": routed, "cited": cited,
            "app_version": data.get("app_version"), "degraded": degraded, "request_id": data.get("request_id"),
            "answer": answer}


def run_cases(args: argparse.Namespace, cases: List[Dict[str, Any]], bindings: Dict[str, Any]) -> List[Dict[str, Any]]:
    results = []
    for case in cases:
        try:
            data = call_chat(args.base_url, args.api_key, {"app_id": args.app_id, "query": case["query"]},
                             args.http_timeout)
            result = judge(case, data, bindings, args.app_version)
        except ApiError as exc:
            # 调用失败单列，不能与“答错”混为一谈，也不能算通过
            result = {"case_id": case["case_id"], "scenario": case["scenario"], "passed": False,
                      "call_failed": True, "problems": [str(exc)]}
        results.append(result)
        log_info(f"case={result['case_id']}, scenario={result['scenario']}, passed={result['passed']}, "
                 f"problems={result['problems']}")
    return results


def build_report(args: argparse.Namespace, bindings: Dict[str, Any], results: List[Dict[str, Any]]) -> Dict[str, Any]:
    failed = [r for r in results if not r["passed"]]
    return {
        "generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "replay_revision": hashlib.sha256((args.suite_dir / REPLAY_FILE).read_bytes()).hexdigest(),
        "app_id": args.app_id,
        "app_versions": sorted({r["app_version"] for r in results if r.get("app_version")}),
        "notes": dict(args.note),
        "corpus": bindings,
        "total": len(results),
        "passed": len(results) - len(failed),
        "call_failed": sum(1 for r in results if r.get("call_failed")),
        "failed_cases": [r["case_id"] for r in failed],
        "results": results,
    }


def parse_note(raw: str) -> List[str]:
    key, separator, value = raw.partition("=")
    if not separator or not key.strip():
        raise argparse.ArgumentTypeError("expected key=value")
    return [key.strip(), value.strip()]


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="对已发布应用做多知识库回放。")
    parser.add_argument("command", choices=["prepare", "upload-late", "run"])
    parser.add_argument("--base-url", default=os.environ.get("KB_RAG_BASE_URL", DEFAULT_BASE_URL))
    parser.add_argument("--suite-dir", type=Path, default=SUITE_DIR)
    parser.add_argument("--bindings", type=Path, required=True, help="知识库与文档版本记录文件，由 prepare 生成")
    parser.add_argument("--token", default=os.environ.get("KB_RAG_TOKEN", ""), help="控制台 satoken")
    parser.add_argument("--api-key", default=os.environ.get("KB_RAG_API_KEY", ""), help="开放接口 API Key")
    parser.add_argument("--app-id", default="", help="已发布的应用 ID")
    parser.add_argument("--app-version", default=None, help="可选：要求必须由该版本提供服务")
    parser.add_argument("--scenarios", default="all", help="场景，逗号分隔或 all")
    parser.add_argument("--report", type=Path, default=None, help="可选：JSON 报告路径")
    parser.add_argument("--note", type=parse_note, action="append", default=[],
                        help="写入报告的配置说明，可重复，如 --note embedding=xxx --note rerank=on")
    parser.add_argument("--wait-timeout", type=int, default=600)
    parser.add_argument("--poll-interval", type=float, default=3.0)
    parser.add_argument("--http-timeout", type=int, default=120)
    return parser


def select_cases(replay: Dict[str, Any], scenarios: str, bindings: Dict[str, Any]) -> List[Dict[str, Any]]:
    wanted = {s.strip() for s in scenarios.split(",") if s.strip()}
    known = {case["scenario"] for case in replay["cases"]}
    unknown = wanted - known - {"all"}
    if unknown or not wanted:
        raise ValueError(f"unknown scenario(s): {', '.join(sorted(unknown)) or '(none)'}")
    cases = [c for c in replay["cases"] if "all" in wanted or c["scenario"] in wanted]
    if any(c["scenario"] == SCENARIO_POST_RELEASE for c in cases) and not bindings["late_documents"]:
        # 没有上传新增文档时，“没引用到它”必然成立，这样的通过没有意义
        raise ValueError("post_release cases need the late documents: run upload-late after the release first")
    return cases


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_arg_parser().parse_args(argv)
    try:
        replay = load_replay(args.suite_dir)
        if args.command == "run":
            if not args.api_key or not args.app_id:
                raise ValueError("run needs --app-id and an API key (--api-key or KB_RAG_API_KEY)")
            bindings = json.loads(args.bindings.read_text(encoding="utf-8"))
            cases = select_cases(replay, args.scenarios, bindings)
            report = build_report(args, bindings, run_cases(args, cases, bindings))
            if args.report:
                args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            log_info(f"replay finished, total={report['total']}, passed={report['passed']}, "
                     f"callFailed={report['call_failed']}, failedCases={report['failed_cases']}")
            return 0 if report["passed"] == report["total"] else 1

        if not args.token:
            raise ValueError("missing console token: pass --token or set KB_RAG_TOKEN")
        client = KbRagClient(args.base_url, args.token)
        if args.command == "prepare":
            if args.bindings.exists():
                # 覆盖会丢掉发布时的版本基准，之后的版本核对就没有依据了
                raise ValueError(f"bindings file already exists: {args.bindings}")
            bindings = prepare(client, replay, args.suite_dir, args.wait_timeout, args.poll_interval)
        else:
            bindings = json.loads(args.bindings.read_text(encoding="utf-8"))
            upload_late(client, replay, bindings, args.suite_dir, args.wait_timeout, args.poll_interval)
        args.bindings.write_text(json.dumps(bindings, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        log_info(f"{args.command} finished, bindings={args.bindings}, "
                 f"knowledgeBases={bindings['knowledge_bases']}")
        return 0
    except (ApiError, ValueError, OSError, RuntimeError) as exc:
        log_error(f"{args.command} failed: {exc}")
        return 2


if __name__ == "__main__":
    sys.exit(main())
