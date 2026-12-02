"""Windows file search, open path, and voice/click-confirmed PowerShell execution."""

from __future__ import annotations

import asyncio
import os
import subprocess
import sys
from pathlib import Path
from typing import Any

from .base import JarvisTool, RiskLevel, ToolContext, ToolParam, ToolResult, ToolSpec


def search_files_sync(query: str, folder: str | None = None, limit: int = 15) -> list[str]:
    q = query.strip().lower()
    if not q:
        return []
    home = Path.home()
    roots: list[Path] = []
    if folder:
        p = Path(folder).expanduser()
        if p.exists():
            roots.append(p)
    if not roots:
        for sub in ("Desktop", "Documents", "Downloads", "Pictures", "Videos"):
            cand = home / sub
            if cand.exists():
                roots.append(cand)
        src_d = Path("D:/Source")
        if src_d.exists():
            roots.append(src_d)

    results: list[str] = []
    skip_dirs = {"node_modules", ".git", ".venv", "__pycache__", "build", "dist", ".gradle", "AppData"}

    for root in roots:
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [d for d in dirnames if d not in skip_dirs and not d.startswith(".")]
            # Limit depth to 5 for instant responsiveness
            rel_depth = len(Path(dirpath).relative_to(root).parts)
            if rel_depth > 5:
                dirnames.clear()
                continue
            for fn in filenames:
                if q in fn.lower():
                    results.append(str(Path(dirpath) / fn))
                    if len(results) >= limit:
                        return results
    return results


class PcSearchFilesTool(JarvisTool):
    spec = ToolSpec(
        name="pc_search_files",
        description="Searches for files by name across Desktop, Documents, Downloads, Pictures, and Source folders (or a specified folder).",
        risk_level=RiskLevel.SAFE,
        params=[
            ToolParam("query", "string", "Filename substring or extension to search for (e.g. 'invoice', 'resume.pdf').", required=True),
            ToolParam("folder", "string", "Optional folder path to restrict search."),
        ],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        q = str(args.get("query") or "").strip()
        folder = str(args.get("folder") or "").strip() or None
        found = await asyncio.to_thread(search_files_sync, q, folder, 15)
        if not found:
            return ToolResult.ok(f"No files matched '{q}'.")
        return ToolResult.ok("Found files:\n" + "\n".join(f"- {p}" for p in found), data={"files": found})


class PcOpenPathTool(JarvisTool):
    spec = ToolSpec(
        name="pc_open_path",
        description="Opens a local file or folder in Windows Explorer or its default associated application.",
        risk_level=RiskLevel.SAFE,
        params=[ToolParam("path", "string", "Full file or folder path to open.", required=True)],
    )

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        raw = str(args.get("path") or "").strip()
        p = Path(raw).expanduser()
        if not p.exists():
            return ToolResult.fail(f"Path does not exist: {raw}")
        if sys.platform == "win32":
            os.startfile(str(p))  # type: ignore[attr-defined]
        return ToolResult.ok(f"Opened {p}.")


class PcRunPowerShellTool(JarvisTool):
    spec = ToolSpec(
        name="pc_run_powershell",
        description=(
            "Runs a Windows PowerShell command and returns its output. "
            "ALWAYS requires explicit user voice or 1-click confirmation before running."
        ),
        risk_level=RiskLevel.SENSITIVE,
        params=[
            ToolParam("command", "string", "The exact PowerShell command to execute.", required=True),
            ToolParam("cwd", "string", "Optional working directory."),
        ],
    )

    def requires_confirmation(self, args: dict[str, Any], safety_mode: str = "AUTONOMOUS") -> tuple[bool, str]:
        cmd = str(args.get("command") or "").strip()
        preview = cmd if len(cmd) <= 95 else cmd[:92] + "..."
        return True, f"run PowerShell command: {preview}"

    async def execute(self, args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        cmd = str(args.get("command") or "").strip()
        cwd = str(args.get("cwd") or "").strip() or None
        if not cmd:
            return ToolResult.fail("Missing PowerShell command.")

        def _run() -> tuple[int, str]:
            creationflags = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0
            proc = subprocess.run(
                ["powershell", "-NoProfile", "-NonInteractive", "-Command", cmd],
                cwd=cwd if (cwd and Path(cwd).exists()) else None,
                capture_output=True,
                text=True,
                timeout=20,
                creationflags=creationflags,
            )
            out = (proc.stdout or "").strip()
            err = (proc.stderr or "").strip()
            combined = out if not err else (f"{out}\nSTDERR:\n{err}" if out else f"STDERR:\n{err}")
            return proc.returncode, combined[:1800]

        try:
            code, output = await asyncio.to_thread(_run)
            if code == 0:
                return ToolResult.ok(output or "PowerShell command succeeded with no output.")
            return ToolResult.fail(f"PowerShell exited with code {code}:\n{output}")
        except subprocess.TimeoutExpired:
            return ToolResult.fail("PowerShell command timed out after 20 seconds.")
        except Exception as exc:
            return ToolResult.fail(f"PowerShell execution error: {exc}")


def file_and_powershell_tools() -> list[JarvisTool]:
    return [PcSearchFilesTool(), PcOpenPathTool(), PcRunPowerShellTool()]
