from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

from .base import BotAdapter


class StoryBlastShizukuAdapter(BotAdapter):
    def __init__(self):
        super().__init__(
            id="storyblast_shizuku",
            name="StoryBlast Shizuku",
            description="Bot StoryBlast chạy qua Shizuku/rish, tự xử lý quảng cáo thưởng.",
            package="com.story.blast.video.play",
        )

    def default_config(self) -> dict[str, Any]:
        return {
            "duration": 0,
            "dry_run": False,
            "debug": False,
            "auto_chain": True,
            "chain_delay": 12.0,
            "chain_cooldown": 90.0,
            "chain_stage_timeout": 60.0,
            "skip_after": 75.0,
            "reward_wait": 120.0,
            "claim_cooldown": 90.0,
            "no_fill_limit": 3,
            "no_fill_long_backoff": 300.0,
            "capture_logcat": False,
            "restore_focus": True,
            "restore_component": "ai.antigem/.MainActivity",
        }

    def config_schema(self) -> list[dict[str, Any]]:
        return [
            {"key": "duration", "label": "Duration (s)", "type": "int", "min": 0, "max": 86400},
            {"key": "chain_delay", "label": "Chain delay", "type": "float", "min": 0, "max": 600},
            {"key": "chain_cooldown", "label": "Cooldown", "type": "float", "min": 0, "max": 3600},
            {"key": "skip_after", "label": "Skip after", "type": "float", "min": 0, "max": 600},
            {"key": "reward_wait", "label": "Reward wait", "type": "float", "min": 1, "max": 600},
            {"key": "claim_cooldown", "label": "Claim cooldown", "type": "float", "min": 0, "max": 3600},
            {"key": "chain_stage_timeout", "label": "Stage timeout", "type": "float", "min": 5, "max": 600},
            {"key": "no_fill_limit", "label": "No-fill limit", "type": "int", "min": 1, "max": 20},
            {"key": "no_fill_long_backoff", "label": "No-fill backoff", "type": "float", "min": 0, "max": 3600},
            {"key": "restore_component", "label": "Restore component", "type": "str"},
            {"key": "auto_chain", "label": "Auto chain", "type": "bool"},
            {"key": "capture_logcat", "label": "Capture logcat", "type": "bool"},
            {"key": "dry_run", "label": "Dry run", "type": "bool"},
            {"key": "debug", "label": "Debug", "type": "bool"},
            {"key": "restore_focus", "label": "Restore focus", "type": "bool"},
        ]

    def build_command(self, config: dict[str, Any], repo_root: Path) -> list[str]:
        cfg = self.sanitize_config(config)
        cmd = [sys.executable, "-m", "storyblast_shizuku"]
        cmd += ["--duration", str(cfg["duration"])]
        cmd += ["--chain-delay", str(cfg["chain_delay"])]
        cmd += ["--chain-cooldown", str(cfg["chain_cooldown"])]
        cmd += ["--chain-stage-timeout", str(cfg["chain_stage_timeout"])]
        cmd += ["--skip-after", str(cfg["skip_after"])]
        cmd += ["--reward-wait", str(cfg["reward_wait"])]
        cmd += ["--claim-cooldown", str(cfg["claim_cooldown"])]
        cmd += ["--no-fill-limit", str(cfg["no_fill_limit"])]
        cmd += ["--no-fill-long-backoff", str(cfg["no_fill_long_backoff"])]
        cmd += ["--restore-component", str(cfg["restore_component"])]
        if cfg["dry_run"]:
            cmd.append("--dry-run")
        if cfg["debug"]:
            cmd.append("--debug")
        if not cfg["auto_chain"]:
            cmd.append("--no-auto-chain")
        if cfg["capture_logcat"]:
            cmd.append("--capture-logcat")
        if not cfg["restore_focus"]:
            cmd.append("--no-restore-focus")
        return cmd

    def log_path(self, repo_root: Path) -> Path:
        return repo_root / "storyblast_shizuku" / "storyblast_shizuku.log"

    def dumps_dir(self, repo_root: Path) -> Path | None:
        return repo_root / "storyblast_shizuku" / "dumps"

    def logcat_dir(self, repo_root: Path) -> Path | None:
        return repo_root / "storyblast_shizuku" / "logcat"
