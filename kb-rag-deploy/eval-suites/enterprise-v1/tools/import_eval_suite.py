#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
企业评测集 CLI 批量导入工具（import_eval_suite.py）。

纯 Python 3 标准库实现（零第三方依赖），通过 kb-rag-server 现有管理接口完成：
1. 创建或复用目标知识库（POST/GET /api/v1/kb）；
2. 幂等上传语料文档（POST /api/v1/kb/{kbId}/documents，同名已存在则复用）；
3. 轮询等待文档解析与索引完成（process_status == INDEXED，确保 current_version_id 就绪）；
4. 创建或复用评测集（POST/GET /api/v1/kb/{kbId}/eval-datasets）；
5. 按 file_name 自动映射 doc_id，调用现有批量导入接口
   POST /api/v1/eval-datasets/{datasetId}/cases/batch-import（单批 <= 500 条）导入用例。

鉴权说明：
    kb-rag-server 管理接口通过自定义请求头 `satoken` 校验控制台登录会话令牌
    （见 application.yml `sa-token.token-name: satoken`），登录管理台后在浏览器开发者工具
    请求头中复制 `satoken` 传入 `--token` 或环境变量 `KB_RAG_TOKEN`。

日志规范：仅 info/error 两级，日志正文使用英文，注释使用中文。
"""

from __future__ import annotations

import argparse
import json
import mimetypes
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

DEFAULT_BASE_URL = "http://127.0.0.1:20000"
DEFAULT_WAIT_TIMEOUT_SEC = 300
DEFAULT_POLL_INTERVAL_SEC = 3.0
DEFAULT_HTTP_TIMEOUT_SEC = 60
MAX_BATCH_IMPORT_SIZE = 500
SESSION_HEADER_NAME = "satoken"
DOC_STATUS_INDEXED = "INDEXED"
DOC_FAILED_STATUSES = {"PARSE_FAILED", "INDEX_FAILED"}
DOC_PENDING_CONFIRM = "PENDING_CONFIRM"


def log_info(msg: str) -> None:
    print(f"[INFO]  {msg}", flush=True)


def log_error(msg: str) -> None:
    print(f"[ERROR] {msg}", file=sys.stderr, flush=True)


class ApiError(RuntimeError):
    """封装 kb-rag-server REST 接口非成功响应。"""

    def __init__(self, message: str, status_code: Optional[int] = None, error_code: Optional[str] = None):
        super().__init__(message)
        self.status_code = status_code
        self.error_code = error_code


class KbRagClient:
    """kb-rag-server 管理端轻量 HTTP 客户端（基于标准库 urllib）。"""

    def __init__(self, base_url: str, token: str, timeout: int = DEFAULT_HTTP_TIMEOUT_SEC):
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.timeout = timeout

    def _headers(self, extra: Optional[Dict[str, str]] = None) -> Dict[str, str]:
        headers = {
            "Accept": "application/json",
            SESSION_HEADER_NAME: self.token,
        }
        if extra:
            headers.update(extra)
        return headers

    def _request_json(
        self,
        method: str,
        path: str,
        payload: Optional[Dict[str, Any]] = None,
    ) -> Any:
        url = f"{self.base_url}{path}"
        body = None
        extra_headers: Dict[str, str] = {}
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            extra_headers["Content-Type"] = "application/json; charset=utf-8"

        req = urllib.request.Request(url, data=body, headers=self._headers(extra_headers), method=method)
        return self._execute(req, method, path)

    def _request_multipart(self, path: str, field_name: str, file_path: Path) -> Any:
        """构造标准 multipart/form-data 请求体上传单个文档文件。"""
        boundary = f"----kbrag-{uuid.uuid4().hex}"
        mime_type = mimetypes.guess_type(file_path.name)[0] or "application/octet-stream"
        file_bytes = file_path.read_bytes()

        parts = [
            f"--{boundary}\r\n".encode("utf-8"),
            (
                f'Content-Disposition: form-data; name="{field_name}"; '
                f'filename="{file_path.name}"\r\n'
            ).encode("utf-8"),
            f"Content-Type: {mime_type}\r\n\r\n".encode("utf-8"),
            file_bytes,
            f"\r\n--{boundary}--\r\n".encode("utf-8"),
        ]
        body = b"".join(parts)
        url = f"{self.base_url}{path}"
        headers = self._headers({"Content-Type": f"multipart/form-data; boundary={boundary}"})
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        return self._execute(req, "POST", path)

    def _execute(self, req: urllib.request.Request, method: str, path: str) -> Any:
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                raw = resp.read().decode("utf-8")
                status = resp.getcode()
        except urllib.error.HTTPError as exc:
            err_body = exc.read().decode("utf-8", errors="replace")
            raise ApiError(
                f"HTTP {exc.code} on {method} {path}: {err_body}",
                status_code=exc.code,
            ) from exc
        except urllib.error.URLError as exc:
            raise ApiError(f"connection failed on {method} {path}: {exc.reason}") from exc

        try:
            envelope = json.loads(raw) if raw else {}
        except json.JSONDecodeError as exc:
            raise ApiError(f"non-JSON response on {method} {path} (HTTP {status}): {raw[:200]}") from exc

        code = envelope.get("code")
        if code != "OK":
            raise ApiError(
                f"API error on {method} {path}: code={code}, message={envelope.get('message')}",
                status_code=status,
                error_code=str(code),
            )
        return envelope.get("data")

    def list_kbs(self) -> List[Dict[str, Any]]:
        return self._request_json("GET", "/api/v1/kb") or []

    def create_kb(self, name: str, description: str) -> Dict[str, Any]:
        return self._request_json("POST", "/api/v1/kb", {"name": name, "description": description})

    def list_documents(self, kb_id: str) -> List[Dict[str, Any]]:
        """分页拉取目标知识库内的全部文档记录。"""
        items: List[Dict[str, Any]] = []
        page = 1
        page_size = 200
        while True:
            query = urllib.parse.urlencode({"page": page, "size": page_size})
            data = self._request_json("GET", f"/api/v1/kb/{kb_id}/documents?{query}") or {}
            batch = data.get("items") or []
            items.extend(batch)
            total = int(data.get("total") or len(items))
            if not batch or len(items) >= total:
                break
            page += 1
        return items

    def upload_document(self, kb_id: str, file_path: Path) -> Dict[str, Any]:
        return self._request_multipart(f"/api/v1/kb/{kb_id}/documents", "file", file_path)

    def list_eval_datasets(self, kb_id: str) -> List[Dict[str, Any]]:
        return self._request_json("GET", f"/api/v1/kb/{kb_id}/eval-datasets") or []

    def create_eval_dataset(self, kb_id: str, name: str, description: str) -> Dict[str, Any]:
        return self._request_json(
            "POST",
            f"/api/v1/kb/{kb_id}/eval-datasets",
            {"name": name, "description": description},
        )

    def batch_import_cases(self, dataset_id: str, cases: List[Dict[str, Any]]) -> Dict[str, Any]:
        return self._request_json(
            "POST",
            f"/api/v1/eval-datasets/{dataset_id}/cases/batch-import",
            {"cases": cases},
        )


def load_manifest_and_datasets(
    suite_dir: Path, selected_suites: Optional[Sequence[str]] = None
) -> Tuple[Dict[str, Any], List[Dict[str, Any]]]:
    """加载 manifest.json 与待导入的评测集 JSON 文件，并在入口一次性完成合法性校验。"""
    manifest_path = suite_dir / "manifest.json"
    if not manifest_path.is_file():
        raise ValueError(f"manifest.json not found in {suite_dir}")

    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    all_entries = manifest.get("datasets") or []
    selected_set = None if not selected_suites or "all" in selected_suites else set(selected_suites)

    loaded_datasets: List[Dict[str, Any]] = []
    for entry in all_entries:
        suite_id = entry["suite_id"]
        if selected_set is not None and suite_id not in selected_set:
            continue
        ds_path = suite_dir / entry["file_name"]
        if not ds_path.is_file():
            raise ValueError(f"dataset file not found: {ds_path}")
        ds_data = json.loads(ds_path.read_text(encoding="utf-8"))
        loaded_datasets.append(ds_data)

    if selected_set is not None:
        found_ids = {d["suite_id"] for d in loaded_datasets}
        missing = sorted(selected_set - found_ids)
        if missing:
            raise ValueError(f"unknown suite_id(s): {', '.join(missing)}")

    if not loaded_datasets:
        raise ValueError("no evaluation datasets selected for import")

    return manifest, loaded_datasets


def to_batch_import_case(case: Dict[str, Any], doc_id_by_leaf_name: Dict[str, str]) -> Dict[str, Any]:
    """将离线评测用例转换为 POST /cases/batch-import 所需的 EvalCaseRequest 结构。"""
    expected_refusal = bool(case.get("expected_refusal", False))
    anchor_type = str(case.get("anchor_type") or "SPAN").upper()

    resolved_evidences: List[Dict[str, Any]] = []
    if not expected_refusal:
        for ev in case.get("evidences") or []:
            doc_ref = ev.get("doc_ref") or {}
            rel_name = doc_ref.get("file_name") or ""
            leaf_name = Path(rel_name).name
            doc_id = doc_id_by_leaf_name.get(leaf_name)
            if not doc_id:
                raise ValueError(
                    f"case {case.get('case_id')} references unresolved document {leaf_name}"
                )
            resolved_evidences.append(
                {
                    "doc_id": doc_id,
                    "span": ev.get("span") if anchor_type == "SPAN" else None,
                }
            )

    payload: Dict[str, Any] = {
        "query": case["query"],
        "expected_answer": case.get("expected_answer"),
        "expected_refusal": expected_refusal,
        "anchor_type": anchor_type,
        "evidences": resolved_evidences,
        "note": case.get("note"),
    }
    if case.get("messages"):
        payload["messages"] = [
            {"role": m["role"], "content": m["content"]} for m in case["messages"]
        ]
    return payload


def resolve_or_create_kb(client: KbRagClient, kb_id: Optional[str], kb_name: str, kb_desc: str) -> str:
    """按 --kb-id 或名称复用/创建目标知识库。"""
    if kb_id:
        log_info(f"using specified knowledge base, kbId={kb_id}")
        return kb_id

    for kb in client.list_kbs():
        if kb.get("name") == kb_name:
            found_id = kb["kb_id"]
            log_info(f"reusing existing knowledge base, kbId={found_id}, name={kb_name}")
            return found_id

    created = client.create_kb(kb_name, kb_desc)
    new_id = created["kb_id"]
    log_info(f"created knowledge base, kbId={new_id}, name={kb_name}")
    return new_id


def sync_documents(
    client: KbRagClient,
    kb_id: str,
    suite_dir: Path,
    manifest: Dict[str, Any],
    skip_upload: bool,
) -> Dict[str, str]:
    """确保 manifest 中的文档均已存在于知识库，返回 {leaf_file_name: doc_id} 映射。"""
    existing_docs = client.list_documents(kb_id)
    doc_id_by_name: Dict[str, str] = {
        doc["file_name"]: doc["doc_id"] for doc in existing_docs if doc.get("file_name") and doc.get("doc_id")
    }

    for entry in manifest.get("documents") or []:
        file_path = suite_dir / entry["file_name"]
        leaf_name = file_path.name
        if leaf_name in doc_id_by_name:
            log_info(f"document already exists, reusing file={leaf_name}, docId={doc_id_by_name[leaf_name]}")
            continue
        if skip_upload:
            raise ValueError(f"document {leaf_name} not found in kbId={kb_id} and --skip-upload is set")
        if not file_path.is_file():
            raise ValueError(f"local corpus document missing: {file_path}")
        uploaded = client.upload_document(kb_id, file_path)
        doc_id = uploaded["doc_id"]
        doc_id_by_name[leaf_name] = doc_id
        log_info(
            f"uploaded document, file={leaf_name}, docId={doc_id}, status={uploaded.get('process_status')}"
        )

    return doc_id_by_name


def wait_for_documents_indexed(
    client: KbRagClient,
    kb_id: str,
    target_doc_ids: Sequence[str],
    timeout_sec: int,
    poll_interval_sec: float,
) -> None:
    """轮询等待全部目标文档进入 INDEXED 状态，保证 current_version_id 已生成。"""
    target_set = set(target_doc_ids)
    deadline = time.monotonic() + timeout_sec
    while True:
        docs = client.list_documents(kb_id)
        by_id = {d["doc_id"]: d for d in docs if d.get("doc_id") in target_set}

        failed = []
        pending_confirm = []
        not_ready = []
        for doc_id in target_doc_ids:
            info = by_id.get(doc_id)
            if not info:
                not_ready.append(f"{doc_id}:MISSING")
                continue
            status = info.get("process_status") or "UNKNOWN"
            if status in DOC_FAILED_STATUSES:
                failed.append(f"{info.get('file_name')}({doc_id}):{status}:{info.get('fail_reason')}")
            elif status == DOC_PENDING_CONFIRM:
                pending_confirm.append(f"{info.get('file_name')}({doc_id})")
            elif status != DOC_STATUS_INDEXED:
                not_ready.append(f"{info.get('file_name')}:{status}")

        if failed:
            raise RuntimeError("document processing failed: " + "; ".join(failed))
        if pending_confirm:
            raise RuntimeError(
                "documents waiting for manual parse confirmation (PENDING_CONFIRM): "
                + ", ".join(pending_confirm)
            )
        if not not_ready:
            log_info(f"all {len(target_doc_ids)} documents are INDEXED")
            return
        if time.monotonic() >= deadline:
            raise TimeoutError(
                f"timed out after {timeout_sec}s waiting for documents to index: {', '.join(not_ready)}"
            )
        log_info(f"waiting for documents to finish indexing: {', '.join(not_ready)}")
        time.sleep(poll_interval_sec)


def import_datasets(
    client: KbRagClient,
    kb_id: str,
    datasets: List[Dict[str, Any]],
    doc_id_by_name: Dict[str, str],
    merge_dataset_name: Optional[str],
    allow_duplicate_name: bool,
) -> List[Dict[str, Any]]:
    """按套件或合并模式创建评测集并调用 batch-import 接口导入用例。"""
    plans: List[Tuple[str, str, List[Dict[str, Any]]]] = []
    if merge_dataset_name:
        merged_cases: List[Dict[str, Any]] = []
        for ds in datasets:
            merged_cases.extend(ds.get("cases") or [])
        plans.append(
            (
                merge_dataset_name,
                f"合并导入自 {len(datasets)} 套企业回归评测集，共 {len(merged_cases)} 条用例。",
                merged_cases,
            )
        )
    else:
        for ds in datasets:
            plans.append((ds["dataset_name"], ds.get("description") or "", ds.get("cases") or []))

    existing_by_name = {
        ds["name"]: ds for ds in client.list_eval_datasets(kb_id) if ds.get("name")
    }

    summaries: List[Dict[str, Any]] = []
    for ds_name, ds_desc, raw_cases in plans:
        if ds_name in existing_by_name and not allow_duplicate_name:
            existing = existing_by_name[ds_name]
            log_info(
                f"dataset already exists, skipping import: name={ds_name}, "
                f"datasetId={existing.get('dataset_id')}, caseCount={existing.get('case_count')}"
            )
            summaries.append(
                {
                    "dataset_name": ds_name,
                    "dataset_id": existing.get("dataset_id"),
                    "skipped": True,
                    "imported_count": 0,
                }
            )
            continue

        batch_cases = [to_batch_import_case(case, doc_id_by_name) for case in raw_cases]
        created = client.create_eval_dataset(kb_id, ds_name, ds_desc)
        dataset_id = created["dataset_id"]
        imported_total = 0
        for offset in range(0, len(batch_cases), MAX_BATCH_IMPORT_SIZE):
            chunk = batch_cases[offset : offset + MAX_BATCH_IMPORT_SIZE]
            resp = client.batch_import_cases(dataset_id, chunk)
            imported_total += int(resp.get("imported_count") or len(chunk))

        log_info(
            f"dataset imported successfully, name={ds_name}, datasetId={dataset_id}, "
            f"importedCount={imported_total}"
        )
        summaries.append(
            {
                "dataset_name": ds_name,
                "dataset_id": dataset_id,
                "skipped": False,
                "imported_count": imported_total,
            }
        )
    return summaries


def export_batch_payloads(
    export_dir: Path,
    datasets: List[Dict[str, Any]],
    doc_id_by_name: Dict[str, str],
    merge_dataset_name: Optional[str],
) -> None:
    """将映射好 doc_id 的 batch-import 请求体导出到本地 JSON 文件，便于审计或手动调用。"""
    export_dir.mkdir(parents=True, exist_ok=True)
    if merge_dataset_name:
        merged_cases = [
            to_batch_import_case(case, doc_id_by_name)
            for ds in datasets
            for case in (ds.get("cases") or [])
        ]
        out_path = export_dir / "merged-batch-import.json"
        out_path.write_text(
            json.dumps({"cases": merged_cases}, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
        log_info(f"exported merged batch-import payload, path={out_path}, count={len(merged_cases)}")
        return

    for ds in datasets:
        batch_cases = [to_batch_import_case(case, doc_id_by_name) for case in (ds.get("cases") or [])]
        out_path = export_dir / f"{ds['suite_id']}.batch-import.json"
        out_path.write_text(
            json.dumps({"cases": batch_cases}, ensure_ascii=False, indent=2),
            encoding="utf-8",
        )
        log_info(f"exported batch-import payload, path={out_path}, count={len(batch_cases)}")


def build_arg_parser() -> argparse.ArgumentParser:
    default_suite_dir = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description="上传企业评测语料并通过 batch-import 接口导入 kb-rag 评测集（零第三方依赖）。"
    )
    parser.add_argument("--base-url", default=os.environ.get("KB_RAG_BASE_URL", DEFAULT_BASE_URL),
                        help=f"kb-rag-server 地址，默认 {DEFAULT_BASE_URL}")
    parser.add_argument("--token", default=os.environ.get("KB_RAG_TOKEN") or os.environ.get("SATOKEN") or "",
                        help="控制台会话令牌 satoken（也可通过环境变量 KB_RAG_TOKEN 传入）")
    parser.add_argument("--suite-dir", type=Path, default=default_suite_dir,
                        help="评测套组目录（包含 manifest.json），默认当前 enterprise-v1")
    parser.add_argument("--kb-id", default=None, help="导入到已有知识库 ID（指定后不再新建知识库）")
    parser.add_argument("--kb-name", default=None, help="新建或按名称复用的知识库名称")
    parser.add_argument("--suites", default="all",
                        help="要导入的套件 ID，逗号分隔或 all（如 01-single-turn-retrieval,04-refusal-and-final-answer）")
    parser.add_argument("--merge-dataset", default=None,
                        help="可选：将所选套件合并导入为单个指定名称的评测集")
    parser.add_argument("--skip-upload", action="store_true",
                        help="跳过文档上传，直接按文件名匹配目标知识库中已有文档")
    parser.add_argument("--skip-wait", action="store_true",
                        help="上传后不等待文档变为 INDEXED（仅在确认文档均已就绪时使用）")
    parser.add_argument("--wait-timeout", type=int, default=DEFAULT_WAIT_TIMEOUT_SEC,
                        help=f"等待文档索引完成超时秒数，默认 {DEFAULT_WAIT_TIMEOUT_SEC}")
    parser.add_argument("--poll-interval", type=float, default=DEFAULT_POLL_INTERVAL_SEC,
                        help=f"轮询文档状态间隔秒数，默认 {DEFAULT_POLL_INTERVAL_SEC}")
    parser.add_argument("--allow-duplicate-name", action="store_true",
                        help="即使知识库中已存在同名评测集，仍新建一份评测集（默认同名跳过保持幂等）")
    parser.add_argument("--export-batch-dir", type=Path, default=None,
                        help="可选：将转换后的 batch-import JSON 载荷同时导出到指定目录")
    parser.add_argument("--dry-run", action="store_true",
                        help="仅演练校验本地语料与评测集映射，不发起任何 HTTP 请求")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)

    # 入口唯一参数校验点：fast-fail，避免跑一半才发现配置缺失
    suite_dir: Path = args.suite_dir.resolve()
    selected_suites = [s.strip() for s in args.suites.split(",") if s.strip()]
    try:
        manifest, datasets = load_manifest_and_datasets(suite_dir, selected_suites)
    except ValueError as exc:
        log_error(f"invalid suite configuration: {exc}")
        return 1

    if args.dry_run:
        placeholder_map = {
            Path(doc["file_name"]).name: f"doc_placeholder_{idx + 1:02d}"
            for idx, doc in enumerate(manifest.get("documents") or [])
        }
        total_cases = 0
        for ds in datasets:
            converted = [to_batch_import_case(c, placeholder_map) for c in (ds.get("cases") or [])]
            total_cases += len(converted)
            log_info(
                f"[dry-run] suite={ds['suite_id']}, dataset_name={ds['dataset_name']}, cases={len(converted)}"
            )
        if args.export_batch_dir:
            export_batch_payloads(args.export_batch_dir, datasets, placeholder_map, args.merge_dataset)
        log_info(
            f"[dry-run] validation finished, documents={len(placeholder_map)}, "
            f"suites={len(datasets)}, total_cases={total_cases}"
        )
        return 0

    if not args.token:
        log_error("missing session token: pass --token <satoken> or set KB_RAG_TOKEN environment variable")
        return 1
    if args.wait_timeout <= 0 or args.poll_interval <= 0:
        log_error("wait-timeout and poll-interval must be positive numbers")
        return 1

    client = KbRagClient(args.base_url, args.token)
    kb_name = args.kb_name or manifest.get("default_kb_name") or "企业场景评测库"
    kb_desc = manifest.get("default_kb_description") or ""

    try:
        kb_id = resolve_or_create_kb(client, args.kb_id, kb_name, kb_desc)
        doc_id_by_name = sync_documents(client, kb_id, suite_dir, manifest, args.skip_upload)
        target_doc_ids = [
            doc_id_by_name[Path(doc["file_name"]).name]
            for doc in (manifest.get("documents") or [])
        ]
        if not args.skip_wait:
            wait_for_documents_indexed(
                client, kb_id, target_doc_ids, args.wait_timeout, args.poll_interval
            )
        if args.export_batch_dir:
            export_batch_payloads(args.export_batch_dir, datasets, doc_id_by_name, args.merge_dataset)
        summaries = import_datasets(
            client,
            kb_id,
            datasets,
            doc_id_by_name,
            args.merge_dataset,
            args.allow_duplicate_name,
        )
    except (ApiError, ValueError, RuntimeError, TimeoutError) as exc:
        log_error(f"import failed: {exc}")
        return 1

    imported_sum = sum(item["imported_count"] for item in summaries)
    log_info(
        f"import completed, kbId={kb_id}, datasets={len(summaries)}, totalImportedCases={imported_sum}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
