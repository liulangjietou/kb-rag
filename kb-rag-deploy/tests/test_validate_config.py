import sys
import tempfile
import unittest
from pathlib import Path


SCRIPTS_DIR = Path(__file__).resolve().parents[1] / "scripts"
sys.path.insert(0, str(SCRIPTS_DIR))

from validate_config import (  # noqa: E402
    validate_defaults_in_sync,
    validate_env_example,
    validate_loopback_ports,
    validate_no_personal_paths,
    validate_synced_documents,
)


class ValidateConfigTest(unittest.TestCase):

    def test_valid_env_example_passes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / ".env.example"
            path.write_text("PORT=20000\nDATA_DIR=../demo\n", encoding="utf-8")

            self.assertEqual([], validate_env_example(path))

    def test_duplicate_env_key_reports_both_lines(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / ".env.example"
            path.write_text("MAX_TOKENS=3072\nMAX_TOKENS=2048\n", encoding="utf-8")

            issues = validate_env_example(path)

            self.assertEqual(1, len(issues))
            self.assertIn("duplicate environment key MAX_TOKENS", issues[0])
            self.assertIn("first declared at line 1", issues[0])

    def test_developer_machine_paths_are_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            env_path = root / ".env.example"
            yaml_path = root / "application.yml"
            env_path.write_text("DATA_DIR=/Users/example/project/demo\n", encoding="utf-8")
            yaml_path.write_text("data-dir: ${DATA_DIR:/home/example/demo}\n", encoding="utf-8")

            self.assertEqual(1, len(validate_env_example(env_path)))
            self.assertEqual(1, len(validate_no_personal_paths(yaml_path)))

    def test_defaults_must_match_the_application_configuration(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            application = root / "application.yml"
            env_example = root / ".env.example"
            application.write_text(
                "provider: ${PROVIDER:redis}\nkey: ${SPECIFIC_KEY:${SHARED_KEY:}}\n"
                "password: ${PASSWORD:}\ntimeout: ${TIMEOUT:20}\n",
                encoding="utf-8",
            )
            env_example.write_text(
                "PROVIDER=local\nSPECIFIC_KEY=\nPASSWORD=CHANGE_ME_password\nTIMEOUT=20\nCOMPOSE_ONLY=1\n",
                encoding="utf-8",
            )

            issues = validate_defaults_in_sync(application, env_example)

            self.assertEqual(2, len(issues))
            self.assertIn("PROVIDER", issues[0])
            self.assertIn("SPECIFIC_KEY", issues[1])

    def test_ports_published_on_every_interface_are_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "docker-compose.yml"
            path.write_text(
                "services:\n  es:\n    ports:\n"
                "      # 说明\n"
                '      - "${KB_BIND_ADDRESS:-127.0.0.1}:${ES_PORT:-9200}:9200"\n'
                '      - "${ES_PORT:-9200}:9200"\n'
                "      - 9300:9300\n"
                "    volumes:\n      - data:/data\n",
                encoding="utf-8",
            )

            issues = validate_loopback_ports(path)

            self.assertEqual(2, len(issues))
            self.assertIn(":6:", issues[0])
            self.assertIn(":7:", issues[1])

    def test_requirement_document_copies_must_match(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            primary = root / "primary.md"
            mirror = root / "mirror.md"
            primary.write_text("same", encoding="utf-8")
            mirror.write_text("same", encoding="utf-8")
            self.assertEqual([], validate_synced_documents(primary, mirror))

            mirror.write_text("different", encoding="utf-8")
            self.assertEqual(1, len(validate_synced_documents(primary, mirror)))


if __name__ == "__main__":
    unittest.main()
