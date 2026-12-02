"""PyInstaller-safe top-level entrypoint for J.A.R.V.I.S. for Windows core sidecar."""

from __future__ import annotations

import multiprocessing
import os
import sys
from pathlib import Path


def _ensure_stdio() -> None:
    """PyInstaller --noconsole sets sys.stdout/sys.stderr to None; redirect to %LOCALAPPDATA%\\JarvisWindows\\backend.log."""
    if sys.stdout is not None and sys.stderr is not None:
        return
    try:
        base = Path(os.environ.get("LOCALAPPDATA") or str(Path.home())) / "JarvisWindows"
        base.mkdir(parents=True, exist_ok=True)
        log_file = open(base / "backend.log", "a", encoding="utf-8", buffering=1)
        if sys.stdout is None:
            sys.stdout = log_file  # type: ignore[assignment]
        if sys.stderr is None:
            sys.stderr = log_file  # type: ignore[assignment]
    except Exception:
        devnull = open(os.devnull, "w", encoding="utf-8")
        if sys.stdout is None:
            sys.stdout = devnull  # type: ignore[assignment]
        if sys.stderr is None:
            sys.stderr = devnull  # type: ignore[assignment]


if __name__ == "__main__":
    multiprocessing.freeze_support()
    _ensure_stdio()
    from jarvis_win.main import run_server

    run_server()
