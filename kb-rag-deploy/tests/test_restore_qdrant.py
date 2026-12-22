"""用假的 docker/curl 跑一遍 restore.sh，验证 Qdrant 段会重建别名。

不需要真实中间件：脚本对外只有 docker 与 curl 两个出口，把它们换成记录参数的替身即可。
"""
import os
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

RESTORE_SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "restore.sh"

FAKE_DOCKER = r"""#!/usr/bin/env bash
printf '%s\n' "docker $*" >> "$CALL_LOG"
case "$*" in
  "ps --format"*) printf 'kb-rag-mysql\nkb-rag-es\nkb-rag-minio\n' ;;
  *t_kb_index_registry*) [[ -n "${REGISTRY_FAILS:-}" ]] && exit 1; printf "$REGISTRY_ROWS" ;;
  *"exec -i"*) cat > /dev/null ;;
esac
exit 0
"""

FAKE_CURL = r"""#!/usr/bin/env bash
printf '%s\n' "curl $*" >> "$CALL_LOG"
case "$*" in
  *_cat/indices*) echo kb_index ;;
  *collections/aliases*) printf '%s' "${ALIAS_CODE:-200}" ;;
  *) printf 200 ;;
esac
"""


class RestoreQdrantTest(unittest.TestCase):

    def setUp(self) -> None:
        self.root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root)
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        for name, body in (("docker", FAKE_DOCKER), ("curl", FAKE_CURL)):
            path = bin_dir / name
            path.write_text(body, encoding="utf-8")
            path.chmod(path.stat().st_mode | stat.S_IXUSR)
        # 脚本会读取自己上级目录的 .env；拷贝一份再运行，避免带入开发机的真实配置。
        scripts = self.root / "deploy" / "scripts"
        scripts.mkdir(parents=True)
        self.script = scripts / "restore.sh"
        shutil.copy(RESTORE_SCRIPT, self.script)

        self.backup = self.root / "backup"
        (self.backup / "mysql").mkdir(parents=True)
        (self.backup / "minio" / "kb-files").mkdir(parents=True)
        (self.backup / "qdrant").mkdir()
        subprocess.run("printf 'SELECT 1;' | gzip -c > mysql/kb_rag.sql.gz",
                       shell=True, cwd=self.backup, check=True)
        (self.backup / "manifest.json").write_text("{}", encoding="utf-8")
        (self.backup / "es-snapshot.json").write_text(
            '{"repo": "r", "snapshot": "s", "indices_pattern": "kb_*"}', encoding="utf-8")
        (self.backup / "qdrant" / "kb_a_v1.snapshot").write_text("x", encoding="utf-8")
        self.log = self.root / "calls.log"

    def restore(self, **env: str) -> subprocess.CompletedProcess:
        environment = {
            "PATH": f"{self.root / 'bin'}:{os.environ['PATH']}",
            "CALL_LOG": str(self.log),
            "QDRANT_URI": "http://qdrant:6333",
            "REGISTRY_ROWS": "kb_a\\tkb_a_v1\\nkb_gone\\tkb_gone_v1\\n",
            **env,
        }
        return subprocess.run(["bash", str(self.script), str(self.backup), "--yes"],
                              env=environment, capture_output=True, text=True, timeout=30)

    def alias_calls(self) -> list[str]:
        return [line for line in self.log.read_text(encoding="utf-8").splitlines()
                if "collections/aliases" in line]

    def test_aliases_are_rebuilt_for_restored_collections_only(self) -> None:
        result = self.restore()

        self.assertEqual(0, result.returncode, result.stderr)
        calls = self.alias_calls()
        # 应用只通过别名读写，缺了别名，恢复出来的集合等于不存在。
        self.assertEqual(1, len(calls))
        self.assertIn('"alias_name":"kb_a"', calls[0])
        self.assertIn('"collection_name":"kb_a_v1"', calls[0])

    def test_alias_failure_fails_the_restore(self) -> None:
        self.assertEqual(1, self.restore(ALIAS_CODE="500").returncode)

    def test_unreadable_registry_fails_the_restore(self) -> None:
        self.assertEqual(1, self.restore(REGISTRY_FAILS="1").returncode)


if __name__ == "__main__":
    unittest.main()
