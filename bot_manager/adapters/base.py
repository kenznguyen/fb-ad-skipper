from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path
from typing import Any


@dataclass
class BotAdapter:
    id: str
    name: str
    description: str
    package: str = ""

    def default_config(self) -> dict[str, Any]:
        return {}

    def config_schema(self) -> list[dict[str, Any]]:
        return []

    def build_command(self, config: dict[str, Any], repo_root: Path) -> list[str]:
        raise NotImplementedError

    def log_path(self, repo_root: Path) -> Path:
        raise NotImplementedError

    def dumps_dir(self, repo_root: Path) -> Path | None:
        return None

    def logcat_dir(self, repo_root: Path) -> Path | None:
        return None

    def sanitize_config(self, config: dict[str, Any]) -> dict[str, Any]:
        defaults = self.default_config()
        out = dict(defaults)
        schema = {f["key"]: f for f in self.config_schema()}
        for key, value in (config or {}).items():
            if key not in defaults:
                continue
            spec = schema.get(key, {})
            typ = spec.get("type", type(defaults[key]).__name__)
            try:
                if typ == "bool":
                    out[key] = bool(value)
                elif typ == "int":
                    v = int(value)
                    mn = spec.get("min")
                    mx = spec.get("max")
                    if mn is not None:
                        v = max(int(mn), v)
                    if mx is not None:
                        v = min(int(mx), v)
                    out[key] = v
                elif typ == "float":
                    v = float(value)
                    mn = spec.get("min")
                    mx = spec.get("max")
                    if mn is not None:
                        v = max(float(mn), v)
                    if mx is not None:
                        v = min(float(mx), v)
                    out[key] = v
                elif typ == "str":
                    out[key] = str(value)
                else:
                    out[key] = value
            except Exception:
                out[key] = defaults[key]
        return out
