#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
企业评测集离线校验器与 CLI 导入脚本自动化测试（unittest）。

覆盖内容：
1. 对真实 enterprise-v1 语料与 4 套 96 条用例执行全量校验（SHA-256、Schema、NFKC 子串匹配、均衡分布）；
2. 启动本地 Mock HTTP Server 模拟 kb-rag-server 管理端完整接口（satoken 鉴权、KB 建库、
   multipart 文档上传、PARSING -> INDEXED 状态轮询、评测集创建、batch-import 校验）；
3. 覆盖干跑模式（--dry-run）、全套导入、二次幂等跳过、合并评测集（--merge-dataset）、
   载荷导出（--export-batch-dir）以及鉴权失败与文档解析失败分支。
"""

from __future__ import annotations

import json
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from typing import Any, Dict, List
from urllib.parse import urlparse

import import_eval_suite
import verify_eval_suites

SUITE_DIR = Path(__file__).resolve().parent.parent


class _MockKbRagState:
    def __init__(self, expected_token: str = "valid-satoken-123", fail_doc_name: str = ""):
        self.expected_token = expected_token
        self.fail_doc_name = fail_doc_name
        self.kbs: List[Dict[str, Any]] = []
        self.docs_by_kb: Dict[str, List[Dict[str, Any]]] = {}
        self.doc_polls = 0
        self.datasets_by_kb: Dict[str, List[Dict[str, Any]]] = {}
        self.imported_batches: List[Dict[str, Any]] = []


def _make_handler(state: _MockKbRagState):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, payload: Dict[str, Any], status: int = 200) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _check_auth(self) -> bool:
            if self.headers.get("satoken") != state.expected_token:
                self._send_json({"code": "UNAUTHORIZED", "message": "invalid satoken"}, status=401)
                return False
            return True

        def _read_body(self) -> bytes:
            length = int(self.headers.get("Content-Length") or "0")
            return self.rfile.read(length) if length > 0 else b""

        def do_GET(self) -> None:
            if not self._check_auth():
                return
            path = urlparse(self.path).path
            if path == "/api/v1/kb":
                self._send_json({"code": "OK", "data": state.kbs})
                return
            parts = path.strip("/").split("/")
            if len(parts) == 5 and parts[:3] == ["api", "v1", "kb"] and parts[4] == "documents":
                kb_id = parts[3]
                state.doc_polls += 1
                docs = state.docs_by_kb.get(kb_id, [])
                # 首次轮询模拟 PARSING，第二次变为 INDEXED（或指定文件模拟失败）
                response_docs = []
                for doc in docs:
                    item = dict(doc)
                    if state.fail_doc_name and item["file_name"] == state.fail_doc_name:
                        item["process_status"] = "PARSE_FAILED"
                        item["fail_reason"] = "simulated parser failure"
                    elif state.doc_polls >= 2:
                        item["process_status"] = "INDEXED"
                        item["current_version_id"] = f"dv_{item['doc_id']}"
                    response_docs.append(item)
                self._send_json({"code": "OK", "data": {"items": response_docs, "total": len(response_docs)}})
                return
            if len(parts) == 5 and parts[:3] == ["api", "v1", "kb"] and parts[4] == "eval-datasets":
                kb_id = parts[3]
                self._send_json({"code": "OK", "data": state.datasets_by_kb.get(kb_id, [])})
                return
            self._send_json({"code": "NOT_FOUND", "message": path}, status=404)

        def do_POST(self) -> None:
            if not self._check_auth():
                return
            path = urlparse(self.path).path
            body = self._read_body()
            if path == "/api/v1/kb":
                data = json.loads(body.decode("utf-8"))
                kb = {
                    "kb_id": f"kb_{len(state.kbs) + 1:04d}",
                    "name": data["name"],
                    "description": data.get("description", ""),
                }
                state.kbs.append(kb)
                state.docs_by_kb[kb["kb_id"]] = []
                state.datasets_by_kb[kb["kb_id"]] = []
                self._send_json({"code": "OK", "data": kb})
                return

            parts = path.strip("/").split("/")
            if len(parts) == 5 and parts[:3] == ["api", "v1", "kb"] and parts[4] == "documents":
                kb_id = parts[3]
                # 从 multipart 头中解析 filename
                marker = b'filename="'
                idx = body.find(marker)
                end_idx = body.find(b'"', idx + len(marker))
                file_name = body[idx + len(marker) : end_idx].decode("utf-8")
                docs = state.docs_by_kb.setdefault(kb_id, [])
                doc = {
                    "doc_id": f"doc_{kb_id}_{len(docs) + 1:04d}",
                    "kb_id": kb_id,
                    "file_name": file_name,
                    "process_status": "PARSING",
                    "current_version_id": None,
                }
                docs.append(doc)
                self._send_json({"code": "OK", "data": doc})
                return

            if len(parts) == 5 and parts[:3] == ["api", "v1", "kb"] and parts[4] == "eval-datasets":
                kb_id = parts[3]
                data = json.loads(body.decode("utf-8"))
                ds_list = state.datasets_by_kb.setdefault(kb_id, [])
                ds = {
                    "dataset_id": f"evds_{len(ds_list) + 1:04d}",
                    "kb_id": kb_id,
                    "name": data["name"],
                    "description": data.get("description", ""),
                    "case_count": 0,
                }
                ds_list.append(ds)
                self._send_json({"code": "OK", "data": ds})
                return

            if (
                len(parts) == 6
                and parts[:3] == ["api", "v1", "eval-datasets"]
                and parts[4:] == ["cases", "batch-import"]
            ):
                dataset_id = parts[3]
                data = json.loads(body.decode("utf-8"))
                cases = data.get("cases") or []
                # 镜像后端 EvalDatasetService#validate 核心约束
                for c in cases:
                    if not c.get("query", "").strip():
                        self._send_json({"code": "INVALID_PARAM", "message": "blank query"}, status=400)
                        return
                    refusal = bool(c.get("expected_refusal", False))
                    evidences = c.get("evidences")
                    if not isinstance(evidences, list):
                        self._send_json({"code": "INVALID_PARAM", "message": "evidences required"}, status=400)
                        return
                    if not refusal and len(evidences) == 0:
                        self._send_json({"code": "INVALID_PARAM", "message": "evidence required"}, status=400)
                        return
                    if c.get("anchor_type") == "SPAN" and evidences:
                        for ev in evidences:
                            if not ev.get("doc_id") or not (ev.get("span") or "").strip():
                                self._send_json({"code": "INVALID_PARAM", "message": "span required"}, status=400)
                                return
                state.imported_batches.append({"dataset_id": dataset_id, "cases": cases})
                for ds_list in state.datasets_by_kb.values():
                    for ds in ds_list:
                        if ds["dataset_id"] == dataset_id:
                            ds["case_count"] += len(cases)
                self._send_json({"code": "OK", "data": {"imported_count": len(cases), "cases": []}})
                return

            self._send_json({"code": "NOT_FOUND", "message": path}, status=404)

    return Handler


class EvalSuiteToolsTest(unittest.TestCase):
    def test_verify_enterprise_v1_passes_with_96_balanced_cases(self) -> None:
        errors, stats = verify_eval_suites.verify_suite(SUITE_DIR)
        self.assertEqual([], errors)
        self.assertEqual(96, stats["total_cases"])
        self.assertEqual({"hr": 32, "cs": 32, "ops": 32}, dict(stats["domains"]))
        self.assertEqual(14, stats["multi_turn_count"])
        self.assertEqual(16, stats["refusal_count"])
        self.assertGreaterEqual(stats["multi_evidence_count"], 10)
        self.assertEqual(9, len(stats["doc_coverage"]))

    def test_dry_run_and_export_payloads(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            export_dir = Path(tmp_dir) / "out"
            rc = import_eval_suite.main(
                ["--suite-dir", str(SUITE_DIR), "--dry-run", "--export-batch-dir", str(export_dir)]
            )
            self.assertEqual(0, rc)
            exported_files = sorted(p.name for p in export_dir.glob("*.json"))
            self.assertEqual(4, len(exported_files))
            payload = json.loads((export_dir / "04-refusal-and-final-answer.batch-import.json").read_text())
            self.assertEqual(24, len(payload["cases"]))
            refusal_cases = [c for c in payload["cases"] if c["expected_refusal"]]
            self.assertEqual(16, len(refusal_cases))
            self.assertTrue(all(c["evidences"] == [] for c in refusal_cases))

    def test_full_import_idempotency_and_merge_against_mock_server(self) -> None:
        state = _MockKbRagState()
        server = HTTPServer(("127.0.0.1", 0), _make_handler(state))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        base_url = f"http://127.0.0.1:{server.server_port}"
        try:
            # 1. 首次全量导入：建库 + 上传 9 篇文档 + 轮询 INDEXED + 创建 4 套评测集并导入 96 条用例
            rc1 = import_eval_suite.main(
                [
                    "--base-url",
                    base_url,
                    "--token",
                    state.expected_token,
                    "--suite-dir",
                    str(SUITE_DIR),
                    "--poll-interval",
                    "0.05",
                ]
            )
            self.assertEqual(0, rc1)
            self.assertEqual(1, len(state.kbs))
            kb_id = state.kbs[0]["kb_id"]
            self.assertEqual(9, len(state.docs_by_kb[kb_id]))
            self.assertEqual(4, len(state.datasets_by_kb[kb_id]))
            total_imported = sum(len(b["cases"]) for b in state.imported_batches)
            self.assertEqual(96, total_imported)

            # 2. 二次运行验证幂等：不重复建库、不重复传文档、同名评测集自动跳过
            rc2 = import_eval_suite.main(
                [
                    "--base-url",
                    base_url,
                    "--token",
                    state.expected_token,
                    "--suite-dir",
                    str(SUITE_DIR),
                    "--poll-interval",
                    "0.05",
                ]
            )
            self.assertEqual(0, rc2)
            self.assertEqual(1, len(state.kbs))
            self.assertEqual(9, len(state.docs_by_kb[kb_id]))
            self.assertEqual(4, len(state.datasets_by_kb[kb_id]))
            self.assertEqual(4, len(state.imported_batches))

            # 3. 验证合并导入为单套 96 条全量回归集
            rc3 = import_eval_suite.main(
                [
                    "--base-url",
                    base_url,
                    "--token",
                    state.expected_token,
                    "--suite-dir",
                    str(SUITE_DIR),
                    "--kb-id",
                    kb_id,
                    "--skip-upload",
                    "--merge-dataset",
                    "企业全量回归96条合并集",
                    "--poll-interval",
                    "0.05",
                ]
            )
            self.assertEqual(0, rc3)
            self.assertEqual(5, len(state.datasets_by_kb[kb_id]))
            self.assertEqual(96, len(state.imported_batches[-1]["cases"]))

            # 4. 验证错误 token 快速失败
            rc_auth_fail = import_eval_suite.main(
                ["--base-url", base_url, "--token", "wrong-token", "--suite-dir", str(SUITE_DIR)]
            )
            self.assertEqual(1, rc_auth_fail)
        finally:
            server.shutdown()
            server.server_close()

    def test_document_parse_failure_aborts_import(self) -> None:
        state = _MockKbRagState(fail_doc_name="hr-01-leave-and-attendance.md")
        server = HTTPServer(("127.0.0.1", 0), _make_handler(state))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        base_url = f"http://127.0.0.1:{server.server_port}"
        try:
            rc = import_eval_suite.main(
                [
                    "--base-url",
                    base_url,
                    "--token",
                    state.expected_token,
                    "--suite-dir",
                    str(SUITE_DIR),
                    "--poll-interval",
                    "0.05",
                ]
            )
            self.assertEqual(1, rc)
            self.assertEqual(0, len(state.imported_batches))
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
