from __future__ import annotations

import json
from pathlib import Path
from typing import Any


class ConfigStore:
    def __init__(self, path: Path):
        self.path = path
        self.path.parent.mkdir(parents=True, exist_ok=True)

    def _read_all(self) -> dict[str, Any]:
        if not self.path.exists():
            return {}
        try:
            return json.loads(self.path.read_text(encoding="utf-8"))
        except Exception:
            return {}

    def _write_all(self, data: dict[str, Any]) -> None:
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        tmp.replace(self.path)

    def get(self, bot_id: str, defaults: dict[str, Any]) -> dict[str, Any]:
        data = self._read_all()
        raw = data.get(bot_id, {})
        merged = dict(defaults)
        if isinstance(raw, dict):
            merged.update(raw)
        return merged

    def set(self, bot_id: str, config: dict[str, Any]) -> None:
        data = self._read_all()
        data[bot_id] = config
        self._write_all(data)
