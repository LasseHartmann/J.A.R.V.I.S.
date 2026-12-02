"""
Zero-VRAM, <150ms local Windows Voice Cancel Kill-Switch powered by Windows's built-in
System.Speech.Recognition constrained grammar (English + German).

Stays warm in a single hidden background process (0% CPU when disarmed, 0 MB RTX GPU VRAM).
ARM/DISARM transitions take <5 ms so saying "cancel", "stop", "abort", "abbrechen", or "stopp"
immediately halts screen piloting, mouse movement, Gemini streaming, and TTS speech.
"""

from __future__ import annotations

import base64
import logging
import re
import subprocess
import sys
import threading
import time
from typing import Callable

log = logging.getLogger("jarvis.cancel")

_CANCEL_PHRASES = {
    "cancel",
    "stop",
    "abort",
    "cancel that",
    "stop that",
    "stop now",
    "please cancel",
    "please stop",
    "abbrechen",
    "abbruch",
    "stopp",
    "aufhören",
    "aufhoeren",
    "halt",
    "bitte abbrechen",
    "bitte stopp",
}

_PREFIX_RE = re.compile(r"^(?:hey\s+|ok\s+|okay\s+|hallo\s+)?jarvis[\s,!.:?-]*", re.IGNORECASE)


def is_cancel_phrase(raw: str) -> bool:
    """Returns True only for standalone quick-cancel triggers (never normal sentences like 'cancel my alarm')."""
    if not raw:
        return False
    norm = raw.strip().lower()
    norm = _PREFIX_RE.sub("", norm).strip(" ,.!?-:")
    return norm in _CANCEL_PHRASES


_PS_HELPER_SCRIPT = r"""
$ErrorActionPreference = 'SilentlyContinue'
Add-Type -AssemblyName System.Speech

$installed = [System.Speech.Recognition.SpeechRecognitionEngine]::InstalledRecognizers()
$engines = New-Object System.Collections.ArrayList

function Add-CancelEngine($recInfo, [string[]]$phrases) {
    try {
        $eng = New-Object System.Speech.Recognition.SpeechRecognitionEngine($recInfo.Culture)
        $choices = New-Object System.Speech.Recognition.Choices
        $choices.Add($phrases)
        $gb = New-Object System.Speech.Recognition.GrammarBuilder($choices)
        $gb.Culture = $recInfo.Culture
        $gCancel = New-Object System.Speech.Recognition.Grammar($gb)
        $gCancel.Name = "CANCEL"
        $gCancel.Priority = 127
        $eng.LoadGrammar($gCancel)

        $gDict = New-Object System.Speech.Recognition.DictationGrammar
        $gDict.Name = "NOISE"
        $gDict.Weight = 0.35
        $eng.LoadGrammar($gDict)

        $eng.SetInputToDefaultAudioDevice()
        [void]$engines.Add($eng)
    } catch {}
}

$enRec = $installed | Where-Object { $_.Culture.Name -like 'en-*' } | Select-Object -First 1
$deRec = $installed | Where-Object { $_.Culture.Name -like 'de-*' } | Select-Object -First 1

if ($enRec) {
    Add-CancelEngine $enRec @("cancel", "stop", "abort", "jarvis cancel", "jarvis stop", "cancel that", "stop now")
}
if ($deRec) {
    Add-CancelEngine $deRec @("abbrechen", "stopp", "stop", "jarvis abbrechen", "jarvis stopp", "aufhoeren", "aufhören")
}
if ($engines.Count -eq 0 -and $installed.Count -gt 0) {
    Add-CancelEngine $installed[0] @("cancel", "stop", "abort")
}

$script:armed = $false
$script:minConf = 0.72
$script:lastEmitTicks = [long]0

foreach ($eng in $engines) {
    Register-ObjectEvent -InputObject $eng -EventName SpeechRecognized -Action {
        if (-not $script:armed) { return }
        $res = $EventArgs.Result
        if ($null -eq $res -or $null -eq $res.Grammar) { return }
        if ($res.Grammar.Name -eq "CANCEL" -and $res.Confidence -ge $script:minConf) {
            $now = [DateTime]::UtcNow.Ticks
            if (($now - $script:lastEmitTicks) -gt 6000000) {
                $script:lastEmitTicks = $now
                [Console]::Out.WriteLine("CANCEL:" + $res.Text + ":" + [Math]::Round($res.Confidence, 3))
                [Console]::Out.Flush()
            }
        }
    } | Out-Null

    Register-ObjectEvent -InputObject $eng -EventName SpeechHypothesized -Action {
        if (-not $script:armed) { return }
        $res = $EventArgs.Result
        if ($null -eq $res -or $null -eq $res.Grammar) { return }
        if ($res.Grammar.Name -eq "CANCEL" -and $res.Confidence -ge ([Math]::Max($script:minConf + 0.12, 0.86))) {
            $now = [DateTime]::UtcNow.Ticks
            if (($now - $script:lastEmitTicks) -gt 6000000) {
                $script:lastEmitTicks = $now
                [Console]::Out.WriteLine("CANCEL:" + $res.Text + ":" + [Math]::Round($res.Confidence, 3))
                [Console]::Out.Flush()
            }
        }
    } | Out-Null
}

[Console]::Out.WriteLine("READY:" + $engines.Count)
[Console]::Out.Flush()

while ($true) {
    $line = [Console]::In.ReadLine()
    if ($null -eq $line) { break }
    $parts = $line.Trim().Split(' ')
    $cmd = $parts[0].ToUpper()
    if ($cmd -eq "ARM") {
        if ($parts.Length -ge 2) {
            $parsed = 0.72
            if ([double]::TryParse($parts[1], [System.Globalization.NumberStyles]::Float, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$parsed)) {
                $script:minConf = $parsed
            }
        } else {
            $script:minConf = 0.72
        }
        if (-not $script:armed) {
            $script:armed = $true
            foreach ($eng in $engines) {
                try { $eng.RecognizeAsync([System.Speech.Recognition.RecognizeMode]::Multiple) } catch {}
            }
        }
    } elseif ($cmd -eq "DISARM") {
        if ($script:armed) {
            $script:armed = $false
            foreach ($eng in $engines) {
                try { $eng.RecognizeAsyncCancel() } catch {}
            }
        }
    } elseif ($cmd -eq "QUIT") {
        break
    }
}

foreach ($eng in $engines) {
    try { $eng.RecognizeAsyncCancel(); $eng.Dispose() } catch {}
}
"""


class VoiceCancelMonitor:
    """Persistent warm Windows SAPI cancel-word kill-switch (0 MB GPU VRAM, 0% idle CPU)."""

    def __init__(self, on_cancel: Callable[[str], None]) -> None:
        self._on_cancel = on_cancel
        self._proc: subprocess.Popen[str] | None = None
        self._reader_thread: threading.Thread | None = None
        self._lock = threading.Lock()
        self._ready = False
        self._armed = False
        self._last_fire_ts = 0.0

    @property
    def is_ready(self) -> bool:
        return self._ready

    def start(self) -> None:
        if sys.platform != "win32":
            return
        with self._lock:
            if self._proc is not None and self._proc.poll() is None:
                return
            encoded = base64.b64encode(_PS_HELPER_SCRIPT.encode("utf-16-le")).decode("ascii")
            try:
                self._proc = subprocess.Popen(
                    [
                        "powershell",
                        "-NoProfile",
                        "-NonInteractive",
                        "-OutputFormat",
                        "Text",
                        "-WindowStyle",
                        "Hidden",
                        "-EncodedCommand",
                        encoded,
                    ],
                    stdin=subprocess.PIPE,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    text=True,
                    encoding="utf-8",
                    errors="ignore",
                    creationflags=subprocess.CREATE_NO_WINDOW,
                )
                self._reader_thread = threading.Thread(
                    target=self._read_loop, daemon=True, name="jarvis-cancel-monitor"
                )
                self._reader_thread.start()
            except Exception as exc:
                log.warning("Failed to start VoiceCancelMonitor: %s", exc)
                self._proc = None

    def arm(self, min_confidence: float = 0.72) -> None:
        with self._lock:
            if self._proc is None or self._proc.poll() is not None or self._proc.stdin is None:
                return
            try:
                self._proc.stdin.write(f"ARM {min_confidence:.2f}\n")
                self._proc.stdin.flush()
                self._armed = True
            except Exception:
                pass

    def disarm(self) -> None:
        with self._lock:
            if not self._armed:
                return
            self._armed = False
            if self._proc is None or self._proc.poll() is not None or self._proc.stdin is None:
                return
            try:
                self._proc.stdin.write("DISARM\n")
                self._proc.stdin.flush()
            except Exception:
                pass

    def stop(self) -> None:
        with self._lock:
            self._armed = False
            self._ready = False
            proc = self._proc
            self._proc = None
        if proc is not None:
            try:
                if proc.stdin:
                    proc.stdin.write("QUIT\n")
                    proc.stdin.flush()
                proc.wait(timeout=1.2)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass

    def _read_loop(self) -> None:
        proc = self._proc
        if proc is None or proc.stdout is None:
            return
        try:
            for line in proc.stdout:
                clean = line.strip()
                if not clean:
                    continue
                if clean.startswith("READY:"):
                    self._ready = True
                    log.info("VoiceCancelMonitor ready (%s recognizers loaded)", clean.split(":", 1)[1])
                elif clean.startswith("CANCEL:"):
                    parts = clean.split(":", 2)
                    phrase = parts[1] if len(parts) > 1 else "cancel"
                    conf = parts[2] if len(parts) > 2 else "?"
                    now = time.monotonic()
                    if (now - self._last_fire_ts) < 0.75:
                        continue
                    self._last_fire_ts = now
                    log.info("INSTANT VOICE CANCEL triggered: '%s' (conf=%s)", phrase, conf)
                    try:
                        self._on_cancel(phrase)
                    except Exception:
                        pass
        except Exception:
            pass
