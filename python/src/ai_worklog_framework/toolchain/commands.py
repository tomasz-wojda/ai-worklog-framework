"""
commands.py — Toolchain CLI for active runtime diagnostics.

Inputs:
  - Parsed CLI arguments for toolchain subcommand.

Outputs:
  - Human-readable runtime inventory.
"""

from ai_worklog_framework.cli import EXIT_SUCCESS, EXIT_USER_ERROR
from ai_worklog_framework.config import load_config
from ai_worklog_framework.paths import resolve_workspace
from ai_worklog_framework.toolchain.resolver import check_toolchain


def run(args) -> int:
    if getattr(args, "toolchain_args", None):
        print("Usage: ai-worklog toolchain")
        return EXIT_USER_ERROR

    workspace = resolve_workspace(
        getattr(args, "workspace", None),
        getattr(args, "workspace_name", None),
    )
    config = load_config(workspace)
    return _check(config.toolchain)


def _check(toolchain_cfg) -> int:
    results = check_toolchain(toolchain_cfg)
    print(results.summary())
    print()
    overall = results.overall_status.value.upper()
    print(f"Toolchain: {overall}")
    return EXIT_SUCCESS if results.ok else EXIT_USER_ERROR
