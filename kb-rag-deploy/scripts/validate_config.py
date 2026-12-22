#!/usr/bin/env python3
"""校验单仓配置事实源，阻止重复环境变量和开发机路径进入版本库。"""

from __future__ import annotations

import re
import sys
from pathlib import Path


ENV_ASSIGNMENT = re.compile(r"^([A-Z][A-Z0-9_]*)=(.*)$")
YAML_PLACEHOLDER = re.compile(r"\$\{([A-Z][A-Z0-9_]*):((?:[^{}]|\{[^{}]*\})*)\}")
REQUIRED_VALUE_PREFIX = "CHANGE_ME"
COMPOSE_PORT = re.compile(r"^\s*-\s*[\"']?([^\s\"']*:\d+)[\"']?\s*$")
LOOPBACK_BINDING = "${KB_BIND_ADDRESS:-127.0.0.1}:"
PERSONAL_PATH = re.compile(r"^(?:/Users/[^/]+/|/home/[^/]+/|[A-Za-z]:\\Users\\[^\\]+\\)")


def validate_env_example(path: Path) -> list[str]:
    """检查环境变量模板中的重复键和开发机绝对路径。"""
    issues: list[str] = []
    first_lines: dict[str, int] = {}
    for line_number, raw_line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        match = ENV_ASSIGNMENT.match(raw_line.strip())
        if match is None:
            continue
        key, raw_value = match.groups()
        if key in first_lines:
            issues.append(
                f"{path}:{line_number}: duplicate environment key {key} "
                f"(first declared at line {first_lines[key]})"
            )
        else:
            first_lines[key] = line_number
        value = raw_value.strip().strip("'\"")
        if PERSONAL_PATH.match(value):
            issues.append(f"{path}:{line_number}: {key} contains a developer-machine absolute path")
    return issues


def validate_no_personal_paths(path: Path) -> list[str]:
    """检查应用默认配置中是否固化了 macOS/Linux/Windows 用户目录。"""
    issues: list[str] = []
    for line_number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        if re.search(r"/Users/[^/\s]+/|/home/[^/\s]+/|[A-Za-z]:\\Users\\[^\\\s]+\\", line):
            issues.append(f"{path}:{line_number}: contains a developer-machine absolute path")
    return issues


def validate_defaults_in_sync(application_yml: Path, env_example: Path) -> list[str]:
    """要求同一个键在两处的默认值一致：漂移之后，照模板部署和直接启动 jar 会得到两种行为。

    模板里写成空值也算漂移，因为空的环境变量会覆盖 application.yml 的非空默认值；这类键应当注释掉。
    """
    issues: list[str] = []
    defaults: dict[str, str] = {}
    for key, default in YAML_PLACEHOLDER.findall(application_yml.read_text(encoding="utf-8")):
        defaults.setdefault(key, default.strip().strip("'\""))
    for line_number, raw_line in enumerate(env_example.read_text(encoding="utf-8").splitlines(), start=1):
        match = ENV_ASSIGNMENT.match(raw_line.strip())
        if match is None or match.group(1) not in defaults:
            continue
        key, value = match.group(1), match.group(2).strip().strip("'\"")
        if not value.startswith(REQUIRED_VALUE_PREFIX) and value != defaults[key]:
            # 不打印取值，避免把误提交的密钥写进 CI 日志。
            issues.append(f"{env_example}:{line_number}: {key} differs from its default in {application_yml.name}")
    return issues


def validate_loopback_ports(path: Path) -> list[str]:
    """要求中间件端口默认只绑定本机：Elasticsearch 未启用鉴权，漏写绑定地址就会暴露到所有网卡。"""
    issues: list[str] = []
    in_ports = False
    for line_number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        stripped = line.strip()
        if stripped == "ports:":
            in_ports = True
            continue
        if not in_ports or not stripped or stripped.startswith("#"):
            continue
        match = COMPOSE_PORT.match(line)
        if match is None:
            in_ports = False
        elif not match.group(1).startswith(LOOPBACK_BINDING):
            issues.append(f"{path}:{line_number}: published port must start with {LOOPBACK_BINDING}")
    return issues


def validate_synced_documents(primary: Path, mirror: Path) -> list[str]:
    """需求文档有两处入口，要求内容逐字一致，避免阅读到不同契约。"""
    if primary.read_bytes() == mirror.read_bytes():
        return []
    return [f"{primary} and {mirror} differ; update both requirement document copies together"]


def validate_repository(repo_root: Path) -> list[str]:
    """执行仓库级配置契约检查。"""
    deploy_root = repo_root / "kb-rag-deploy"
    env_example = deploy_root / ".env.example"
    application_yml = repo_root / "kb-rag-server/kb-api/src/main/resources/application.yml"
    issues = validate_env_example(env_example)
    issues.extend(validate_no_personal_paths(application_yml))
    issues.extend(validate_defaults_in_sync(application_yml, env_example))
    for compose_file in sorted(deploy_root.glob("docker-compose*.yml")):
        issues.extend(validate_loopback_ports(compose_file))
    issues.extend(
        validate_synced_documents(
            repo_root / "docs/知识库需求文档.md",
            deploy_root / "docs/知识库需求文档.md",
        )
    )
    return issues


def main() -> int:
    repo_root = Path(__file__).resolve().parents[2]
    issues = validate_repository(repo_root)
    if issues:
        for issue in issues:
            print(f"[ERROR] {issue}", file=sys.stderr)
        print(f"[ERROR] configuration validation failed with {len(issues)} issue(s)", file=sys.stderr)
        return 1
    print("[INFO] configuration validation passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
