#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""正式版多库回放工具测试：核对规则、三步流程和各类失败出口。"""

from __future__ import annotations

import copy
import json
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from typing import Any, Dict, List

import replay_released_app as replay_tool
import verify_eval_suites
from test_eval_suite_tools import SUITE_DIR, _make_handler, _MockKbRagState

API_KEY = "test-only-api-key"
APP_ID = "app_replay_test"
CURRENT = "docs/hr-01-leave-and-attendance.md"
ARCHIVED = "replay/docs/archive-01-leave-policy-2025.md"
LATE = "replay/docs/late-01-remote-work-notice.md"


def _bindings() -> Dict[str, Any]:
    replay = replay_tool.load_replay(SUITE_DIR)
    return {
        "knowledge_bases": {kb["alias"]: f"kb_{kb['alias']}" for kb in replay["knowledge_bases"]},
        "documents": {d["file_name"]: {"doc_id": f"doc_{i}", "version_id": f"ver_{i}"}
                      for i, d in enumerate(replay["documents"])},
        "late_documents": {LATE: {"doc_id": "doc_late", "version_id": "ver_late"}},
        "index_configs": {},
    }


def _node(row: Dict[str, str], version_id: str = "") -> Dict[str, str]:
    return {"doc_id": row["doc_id"], "document_version_id": version_id or row["version_id"]}


def _perfect_answer(case: Dict[str, Any], bindings: Dict[str, Any]) -> Dict[str, Any]:
    """按样本期望构造一份完全正确的正式版响应。"""
    references = [_node(bindings["documents"][name]) for name in case["required_docs"]]
    citations = "".join(f"[{i + 1}]" for i in range(len(references)))
    return {
        "answer": ("，".join(case["answer_contains"]) or "知识库中没有相关规定") + citations,
        "references": references, "degraded": [], "app_version": "v3", "target_stage": "release",
        "routed_kb_ids": [bindings["knowledge_bases"][kb] for kb in case["required_kbs"]], "request_id": "req_1",
    }


class JudgeTest(unittest.TestCase):
    def setUp(self) -> None:
        self.bindings = _bindings()
        self.cases = {c["case_id"]: c for c in replay_tool.load_replay(SUITE_DIR)["cases"]}
        self.case = self.cases["rep-001"]
        self.data = _perfect_answer(self.case, self.bindings)

    def _problems(self, **changes: Any) -> List[str]:
        data = {**copy.deepcopy(self.data), **changes}
        return replay_tool.judge(self.case, data, self.bindings, "v3")["problems"]

    def test_every_sample_passes_with_its_expected_answer(self) -> None:
        for case in self.cases.values():
            result = replay_tool.judge(case, _perfect_answer(case, self.bindings), self.bindings, None)
            self.assertEqual([], result["problems"], case["case_id"])

    def test_reports_the_document_actually_cited_not_the_one_merely_recalled(self) -> None:
        documents = self.bindings["documents"]
        references = [_node(documents[CURRENT]), _node(documents[ARCHIVED])]
        # 两版制度都被召回，正文却引用了废止版：只看召回会误判为通过
        problems = self._problems(answer="可顺延至次年 3 月 31 日[2]", references=references)
        self.assertEqual([f"required document not cited: {CURRENT}", f"forbidden document cited: {ARCHIVED}"], problems)
        self.assertEqual([], self._problems(answer="可顺延至次年 3月31日[1]", references=references))

    def test_flags_material_that_was_not_part_of_the_release(self) -> None:
        released = _node(self.bindings["documents"][CURRENT])
        late = _node(self.bindings["late_documents"][LATE])
        self.assertEqual([f"reference outside the released corpus: {LATE}"],
                         self._problems(references=[released, late]))
        self.assertEqual(["reference outside the released corpus: doc_unknown"],
                         self._problems(references=[released, {"doc_id": "doc_unknown", "document_version_id": "x"}]))
        self.assertEqual([f"reference version differs from the released one: {CURRENT} ver_new"],
                         self._problems(references=[_node(self.bindings["documents"][CURRENT], "ver_new")]))

    def test_flags_routing_and_serving_version_problems(self) -> None:
        self.assertEqual(["required knowledge base not routed: hr"], self._problems(routed_kb_ids=["kb_cs"]))
        self.assertEqual(["routing fell back to every linked knowledge base"],
                         self._problems(degraded=["route_fallback_all"]))
        self.assertEqual(["served by stage beta, expected release", "served by app version v4, expected v3"],
                         self._problems(target_stage="beta", app_version="v4"))

    def test_only_body_citations_count(self) -> None:
        self.assertEqual([2, 1], replay_tool.cited_indexes(
            "依据[2]与[1][2]，见国发[2024]3号、`a[7]`、[8](https://example.com)、![9](x.png)\n```\nb[6]\n```"))
        self.assertIn("citation index out of range: [5]", self._problems(answer="3 月 31 日[1][5]"))


class _ChatStub(BaseHTTPRequestHandler):
    respond = staticmethod(lambda payload: {})
    requests: List[Dict[str, Any]] = []

    def do_POST(self) -> None:  # noqa: N802
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        type(self).requests.append(payload)
        authorized = self.headers.get("Authorization") == f"Bearer {API_KEY}"
        body = {"code": "OK", "data": type(self).respond(payload)} if authorized else {"code": "UNAUTHORIZED"}
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(200 if authorized else 401)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def log_message(self, format: str, *args: Any) -> None:
        return


class ReplayFlowTest(unittest.TestCase):
    def _serve(self, handler: Any) -> str:
        server = HTTPServer(("127.0.0.1", 0), handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return f"http://127.0.0.1:{server.server_port}"

    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "bindings.json"
        self.report = Path(directory.name) / "report.json"
        _ChatStub.requests = []

    def test_prepare_release_upload_late_and_run(self) -> None:
        state = _MockKbRagState()
        console = ["--base-url", self._serve(_make_handler(state)), "--token", state.expected_token,
                   "--bindings", str(self.path), "--poll-interval", "0.01"]
        self.assertEqual(0, replay_tool.main(["prepare", *console]))
        bindings = json.loads(self.path.read_text(encoding="utf-8"))
        self.assertEqual({"hr", "cs", "ops", "archive"}, set(bindings["knowledge_bases"]))
        self.assertEqual(10, len(bindings["documents"]))
        self.assertTrue(all(row["version_id"] for row in bindings["documents"].values()))
        # 重跑 prepare 会覆盖发布时的版本基准，必须拒绝
        self.assertEqual(2, replay_tool.main(["prepare", *console]))

        replay = replay_tool.load_replay(SUITE_DIR)
        by_query = {case["query"]: case for case in replay["cases"]}
        _ChatStub.respond = staticmethod(lambda payload: _perfect_answer(by_query[payload["query"]], bindings))
        run = ["run", "--base-url", self._serve(_ChatStub), "--api-key", API_KEY, "--app-id", APP_ID,
               "--bindings", str(self.path), "--report", str(self.report), "--note", "rerank=on"]
        # 新增文档还没上传时，“没引用到它”必然成立，不能算验证过
        self.assertEqual(2, replay_tool.main(run))
        self.assertEqual([], _ChatStub.requests)

        self.assertEqual(0, replay_tool.main(["upload-late", *console]))
        self.assertEqual(0, replay_tool.main(run))
        report = json.loads(self.report.read_text(encoding="utf-8"))
        self.assertEqual((9, 9, 0), (report["total"], report["passed"], report["call_failed"]))
        self.assertEqual((["v3"], {"rerank": "on"}), (report["app_versions"], report["notes"]))
        self.assertEqual({"app_id": APP_ID, "query": replay["cases"][0]["query"]}, _ChatStub.requests[0])
        self.assertNotIn(API_KEY, self.report.read_text(encoding="utf-8"))

    def test_failed_calls_are_reported_separately_and_fail_the_run(self) -> None:
        self.path.write_text(json.dumps(_bindings()), encoding="utf-8")
        code = replay_tool.main(["run", "--base-url", self._serve(_ChatStub), "--api-key", "wrong", "--app-id", APP_ID,
                                 "--bindings", str(self.path), "--scenarios", "misrouting",
                                 "--report", str(self.report)])
        report = json.loads(self.report.read_text(encoding="utf-8"))
        self.assertEqual((1, 3, 0, 3), (code, report["total"], report["passed"], report["call_failed"]))

    def test_rejects_unknown_scenario_and_missing_credentials(self) -> None:
        self.path.write_text(json.dumps(_bindings()), encoding="utf-8")
        base = ["run", "--bindings", str(self.path), "--app-id", APP_ID]
        self.assertEqual(2, replay_tool.main([*base, "--api-key", API_KEY, "--scenarios", "typo"]))
        self.assertEqual(2, replay_tool.main([*base, "--api-key", ""]))


class ReplaySampleTest(unittest.TestCase):
    def test_samples_cover_the_four_scenarios(self) -> None:
        errors, scenarios = verify_eval_suites.verify_replay(SUITE_DIR)
        self.assertEqual([], errors)
        self.assertEqual({"similar_policy": 3, "misrouting": 3, "figure_only": 2, "post_release": 1}, scenarios)


if __name__ == "__main__":
    unittest.main()
