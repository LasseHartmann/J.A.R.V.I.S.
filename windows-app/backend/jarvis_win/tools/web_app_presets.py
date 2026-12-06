"""
J.A.R.V.I.S. v6.1.0 — Built-In Floating Interactive Web App Presets Library.

10 self-contained, 100% offline HTML5/CSS3/JS mini-apps styled with Stark dark-glass
CSS variables (`--accent`, `--accent-rgb`, `--bg`, `--surface`, `--text`, `--muted`, `--border`)
and accepting optional `config` JSON injected as `window.__JARVIS_CONFIG__`.
"""

from __future__ import annotations

import json
import re
from typing import Any

WEB_APP_CSP = (
    "default-src 'none'; "
    "style-src 'unsafe-inline'; "
    "script-src 'unsafe-inline'; "
    "img-src data: blob:; "
    "font-src data:; "
    "media-src data: blob:;"
)

_HEX_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})$")

WEB_APP_PRESET_CATALOG: list[dict[str, Any]] = [
    {
        "id": "dice",
        "title": "Polyhedral Dice Roller",
        "short_label": "Dice Roller",
        "category": "Games",
        "default_width": 390,
        "default_height": 470,
        "aliases": ["d20", "d6", "dice_roller", "roll", "roller", "wuerfel", "würfel", "dnd", "rpg"],
    },
    {
        "id": "stopwatch",
        "title": "Precision Stopwatch",
        "short_label": "Stopwatch",
        "category": "Time",
        "default_width": 360,
        "default_height": 430,
        "aliases": ["stoppuhr", "lap_timer", "chronograph", "chrono"],
    },
    {
        "id": "timer",
        "title": "Countdown Timer",
        "short_label": "Timer",
        "category": "Time",
        "default_width": 360,
        "default_height": 450,
        "aliases": ["countdown", "egg_timer", "alarm_timer", "wecker", "kuechentimer", "küchentimer"],
    },
    {
        "id": "pomodoro",
        "title": "Pomodoro Focus",
        "short_label": "Pomodoro",
        "category": "Productivity",
        "default_width": 370,
        "default_height": 460,
        "aliases": ["pomo", "focus_timer", "study_timer", "fokus", "arbeitszeit"],
    },
    {
        "id": "calculator",
        "title": "Stark Calculator",
        "short_label": "Calculator",
        "category": "Utilities",
        "default_width": 360,
        "default_height": 490,
        "aliases": ["calc", "scientific_calculator", "rechner", "taschenrechner", "math"],
    },
    {
        "id": "counter",
        "title": "Tally & Scoreboard",
        "short_label": "Counter",
        "category": "Productivity",
        "default_width": 370,
        "default_height": 440,
        "aliases": ["tally", "scoreboard", "score", "zaehler", "zähler", "punktestand"],
    },
    {
        "id": "coin_flip",
        "title": "Coin Flip & Spin Wheel",
        "short_label": "Coin & Wheel",
        "category": "Games",
        "default_width": 390,
        "default_height": 470,
        "aliases": ["coin", "flip", "wheel", "spin_wheel", "spinner", "decision", "muenze", "münze", "gluecksrad", "glücksrad"],
    },
    {
        "id": "unit_converter",
        "title": "Unit & Currency Converter",
        "short_label": "Converter",
        "category": "Utilities",
        "default_width": 390,
        "default_height": 450,
        "aliases": ["converter", "units", "currency", "umrechner", "einheiten", "waehrung", "währung"],
    },
    {
        "id": "metronome",
        "title": "BPM Metronome",
        "short_label": "Metronome",
        "category": "Music",
        "default_width": 360,
        "default_height": 440,
        "aliases": ["bpm", "tempo", "beat", "metronom", "takt"],
    },
    {
        "id": "notepad",
        "title": "Checklist & Scratchpad",
        "short_label": "Checklist & Notes",
        "category": "Productivity",
        "default_width": 390,
        "default_height": 460,
        "aliases": ["todo", "checklist", "notes", "scratchpad", "notizen", "notizblock", "aufgaben"],
    },
]

VALID_WEB_APP_PRESETS: tuple[str, ...] = tuple(item["id"] for item in WEB_APP_PRESET_CATALOG)

_PRESET_BY_ID: dict[str, dict[str, Any]] = {item["id"]: item for item in WEB_APP_PRESET_CATALOG}
_ALIAS_MAP: dict[str, str] = {}
for _item in WEB_APP_PRESET_CATALOG:
    _pid = _item["id"]
    _ALIAS_MAP[_pid] = _pid
    _ALIAS_MAP[_pid.replace("_", "")] = _pid
    _ALIAS_MAP[_item["short_label"].lower()] = _pid
    _ALIAS_MAP[_item["title"].lower()] = _pid
    for _al in _item.get("aliases") or []:
        _clean = str(_al).strip().lower()
        _ALIAS_MAP[_clean] = _pid
        _ALIAS_MAP[_clean.replace("_", "")] = _pid


def resolve_preset_key(raw: str | None) -> str | None:
    """Resolves a preset ID or natural-language alias (EN/DE) into a canonical preset ID."""
    if not raw:
        return None
    s = str(raw).strip().lower()
    if not s:
        return None
    s_norm = re.sub(r"[\s\-]+", "_", s)
    if s in _ALIAS_MAP:
        return _ALIAS_MAP[s]
    if s_norm in _ALIAS_MAP:
        return _ALIAS_MAP[s_norm]
    s_flat = re.sub(r"[^a-z0-9äöüß]+", "", s)
    if s_flat in _ALIAS_MAP:
        return _ALIAS_MAP[s_flat]
    return None


def get_preset_meta(preset_key: str) -> dict[str, Any] | None:
    resolved = resolve_preset_key(preset_key)
    if resolved is None:
        return None
    return dict(_PRESET_BY_ID[resolved])


def _hex_to_rgb_triplet(accent_hex: str) -> tuple[str, str]:
    clean = str(accent_hex or "#F0B44C").strip()
    if not _HEX_COLOR_RE.match(clean):
        clean = "#F0B44C"
    hx = clean[1:]
    if len(hx) == 3:
        r, g, b = int(hx[0] * 2, 16), int(hx[1] * 2, 16), int(hx[2] * 2, 16)
    else:
        r, g, b = int(hx[0:2], 16), int(hx[2:4], 16), int(hx[4:6], 16)
    return clean, f"{r}, {g}, {b}"


def _safe_json_for_script(obj: Any) -> str:
    raw = json.dumps(obj if isinstance(obj, dict) else {}, ensure_ascii=False, separators=(",", ":"))
    return raw.replace("</", "<\\/").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")


_SHARED_BASE_CSS = """
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent;}
html,body{margin:0;padding:0;width:100%;height:100%;background:var(--bg);color:var(--text);
  font-family:"Segoe UI Variable","Segoe UI",system-ui,-apple-system,sans-serif;font-size:13px;
  overflow:hidden;user-select:none;}
body{background:radial-gradient(circle at 50% -15%,rgba(var(--accent-rgb),0.14),transparent 62%),var(--bg);}
.app{display:flex;flex-direction:column;height:100%;padding:12px;gap:10px;overflow:hidden;}
.scroll{overflow-y:auto;scrollbar-width:thin;scrollbar-color:rgba(var(--accent-rgb),0.35) transparent;}
.scroll::-webkit-scrollbar{width:5px;}
.scroll::-webkit-scrollbar-thumb{background:rgba(var(--accent-rgb),0.35);border-radius:99px;}
.card{background:var(--surface);border:1px solid var(--border);border-radius:12px;padding:10px;}
.row{display:flex;align-items:center;gap:6px;}
.row-between{display:flex;align-items:center;justify-content:space-between;gap:6px;}
.wrap{flex-wrap:wrap;}
.pill{padding:5px 10px;border-radius:99px;border:1px solid var(--border);background:rgba(255,255,255,0.04);
  color:var(--muted);font-size:11.5px;font-weight:600;cursor:pointer;transition:all .14s ease;}
.pill:hover{border-color:rgba(var(--accent-rgb),0.5);color:var(--text);background:rgba(var(--accent-rgb),0.1);}
.pill.active{border-color:var(--accent);background:rgba(var(--accent-rgb),0.2);color:var(--accent);
  box-shadow:0 0 12px rgba(var(--accent-rgb),0.18);}
.btn{display:inline-flex;align-items:center;justify-content:center;gap:5px;padding:8px 13px;border-radius:10px;
  border:1px solid var(--border);background:rgba(255,255,255,0.055);color:var(--text);font-size:12.5px;
  font-weight:600;cursor:pointer;transition:transform .08s ease,background .14s,border-color .14s,box-shadow .14s;}
.btn:hover:not(:disabled){background:rgba(255,255,255,0.1);border-color:rgba(var(--accent-rgb),0.45);}
.btn:active:not(:disabled){transform:scale(0.97);}
.btn:disabled{opacity:.38;cursor:not-allowed;}
.btn-primary{background:linear-gradient(135deg,var(--accent),rgba(var(--accent-rgb),0.78));
  border-color:var(--accent);color:#090b10;font-weight:700;box-shadow:0 4px 16px rgba(var(--accent-rgb),0.26);}
.btn-primary:hover:not(:disabled){filter:brightness(1.07);box-shadow:0 6px 20px rgba(var(--accent-rgb),0.36);}
.btn-danger{border-color:rgba(248,113,113,0.45);background:rgba(248,113,113,0.12);color:#fca5a5;}
.btn-danger:hover:not(:disabled){background:rgba(248,113,113,0.22);border-color:#f87171;}
.btn-sm{padding:5px 9px;font-size:11.5px;border-radius:8px;}
.input{background:rgba(0,0,0,0.34);border:1px solid var(--border);border-radius:8px;color:var(--text);
  padding:6px 9px;font-size:12.5px;outline:none;transition:border-color .14s;}
.input:focus{border-color:var(--accent);}
.mono{font-variant-numeric:tabular-nums;font-family:"Cascadia Mono","Consolas",ui-monospace,monospace;}
.muted{color:var(--muted);font-size:11.5px;}
.tabs{display:flex;gap:4px;padding:3px;border-radius:10px;background:rgba(0,0,0,0.35);border:1px solid var(--border);}
.tab{flex:1;padding:6px 8px;border:none;border-radius:7px;background:transparent;color:var(--muted);
  font-size:11.5px;font-weight:600;cursor:pointer;transition:all .14s;}
.tab.active{background:rgba(var(--accent-rgb),0.2);color:var(--accent);box-shadow:inset 0 0 0 1px rgba(var(--accent-rgb),0.45);}
"""


def _wrap_preset_document(
    title: str,
    extra_css: str,
    body_html: str,
    script_js: str,
    config: dict[str, Any] | None,
    accent_hex: str,
) -> str:
    clean_hex, rgb_str = _hex_to_rgb_triplet(accent_hex)
    cfg_json = _safe_json_for_script(config or {})
    safe_title = str(title or "J.A.R.V.I.S. App").replace("<", "&lt;").replace(">", "&gt;")
    return (
        "<!DOCTYPE html>\n"
        '<html lang="en">\n'
        "<head>\n"
        '<meta charset="utf-8">\n'
        '<meta name="viewport" content="width=device-width,initial-scale=1">\n'
        f'<meta http-equiv="Content-Security-Policy" content="{WEB_APP_CSP}">\n'
        f"<title>{safe_title}</title>\n"
        "<style>\n"
        f":root{{--accent:{clean_hex};--accent-rgb:{rgb_str};--bg:#070a10;--surface:rgba(15,20,30,0.88);"
        "--text:#f1f5f9;--muted:#94a3b8;--border:rgba(255,255,255,0.11);--ok:#34d399;--err:#f87171;--cyan:#38bdf8;}\n"
        f"{_SHARED_BASE_CSS}\n"
        f"{extra_css}\n"
        "</style>\n"
        "</head>\n"
        "<body>\n"
        f"{body_html}\n"
        f"<script>window.__JARVIS_CONFIG__={cfg_json};\n{script_js}\n</script>\n"
        "</body>\n"
        "</html>"
    )


# ---------------------------------------------------------------------------
# 1. Polyhedral Dice Roller (`dice`)
# ---------------------------------------------------------------------------
def _build_dice(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.dice-pills{display:flex;gap:4px;flex-wrap:wrap;}
.dice-pills .pill{flex:1;min-width:42px;text-align:center;padding:5px 4px;}
.stepper{display:inline-flex;align-items:center;gap:4px;background:rgba(0,0,0,0.3);border:1px solid var(--border);
  border-radius:8px;padding:2px 4px;}
.step-btn{width:22px;height:22px;border:none;border-radius:6px;background:rgba(255,255,255,0.06);color:var(--text);
  font-weight:700;cursor:pointer;}
.step-btn:hover{background:rgba(var(--accent-rgb),0.22);color:var(--accent);}
.step-val{min-width:26px;text-align:center;font-weight:700;font-size:12.5px;}
.tray{flex:1;min-height:110px;display:flex;flex-direction:column;align-items:center;justify-content:center;
  gap:8px;position:relative;overflow:hidden;transition:box-shadow .28s,border-color .28s;}
.tray.nat20{border-color:#facc15;box-shadow:0 0 26px rgba(250,204,21,0.36),inset 0 0 24px rgba(250,204,21,0.14);}
.tray.nat1{border-color:#f87171;box-shadow:0 0 26px rgba(248,113,113,0.4),inset 0 0 24px rgba(248,113,113,0.15);
  animation:nat1Pulse .6s ease;}
@keyframes nat1Pulse{0%,100%{transform:translateX(0);}20%{transform:translateX(-4px);}40%{transform:translateX(4px);}60%{transform:translateX(-3px);}80%{transform:translateX(3px);}}
.dice-stage{display:flex;flex-wrap:wrap;justify-content:center;gap:8px;max-height:112px;overflow-y:auto;padding:2px;}
.die-chip{position:relative;width:50px;height:50px;display:flex;align-items:center;justify-content:center;
  transition:opacity .2s,transform .2s;}
.die-chip.dropped{opacity:.34;transform:scale(0.86);}
.die-chip.rolling svg{animation:tumble .36s cubic-bezier(.2,.8,.3,1.2);}
@keyframes tumble{0%{transform:rotate(0deg) scale(0.75);}55%{transform:rotate(210deg) scale(1.14);}100%{transform:rotate(360deg) scale(1);}}
.die-num{position:absolute;font-weight:800;font-size:15px;color:#fff;text-shadow:0 1px 6px rgba(0,0,0,0.85);}
.total-wrap{display:flex;align-items:baseline;gap:8px;}
.total-num{font-size:32px;font-weight:800;letter-spacing:-0.02em;color:var(--accent);}
.tray.nat20 .total-num{color:#fde047;text-shadow:0 0 18px rgba(250,204,21,0.55);}
.tray.nat1 .total-num{color:#fca5a5;text-shadow:0 0 16px rgba(248,113,113,0.55);}
.crit-badge{font-size:10.5px;font-weight:800;padding:2px 8px;border-radius:99px;letter-spacing:0.06em;text-transform:uppercase;}
.crit-20{background:rgba(250,204,21,0.22);color:#fde047;border:1px solid rgba(250,204,21,0.6);}
.crit-1{background:rgba(248,113,113,0.22);color:#fca5a5;border:1px solid rgba(248,113,113,0.6);}
.hist{max-height:92px;display:flex;flex-direction:column;gap:4px;}
.hist-row{display:flex;justify-content:space-between;align-items:center;padding:4px 8px;border-radius:7px;
  background:rgba(255,255,255,0.035);font-size:11.5px;}
"""
    body = """
<div class="app">
  <div class="dice-pills" id="diePills"></div>
  <div class="row-between wrap">
    <div class="row"><span class="muted">Qty</span>
      <div class="stepper"><button class="step-btn" id="qtyDec">−</button><span class="step-val mono" id="qtyVal">1</span><button class="step-btn" id="qtyInc">+</button></div>
    </div>
    <div class="row"><span class="muted">Mod</span>
      <div class="stepper"><button class="step-btn" id="modDec">−</button><span class="step-val mono" id="modVal">+0</span><button class="step-btn" id="modInc">+</button></div>
    </div>
    <div class="row" id="advWrap" style="display:none;gap:3px;">
      <button class="pill" data-adv="normal" id="advNormal">Norm</button>
      <button class="pill" data-adv="advantage" id="advAdv">Adv</button>
      <button class="pill" data-adv="disadvantage" id="advDis">Dis</button>
    </div>
  </div>
  <div class="card tray" id="tray">
    <div class="dice-stage" id="diceStage"><span class="muted">Select dice & press Roll</span></div>
    <div class="total-wrap">
      <span class="total-num mono" id="totalNum">—</span>
      <span id="critBadge"></span>
    </div>
    <div class="muted mono" id="formulaTxt">1d20</div>
  </div>
  <div class="row">
    <button class="btn btn-primary" id="rollBtn" style="flex:1.2;">Roll Dice</button>
    <input class="input mono" id="customExpr" placeholder="e.g. 3d6+2" style="flex:1;min-width:90px;">
    <button class="btn btn-sm" id="customRollBtn">Go</button>
  </div>
  <div class="card" style="padding:7px 9px;">
    <div class="row-between" style="margin-bottom:4px;">
      <span class="muted" style="font-weight:700;">Roll History</span>
      <button class="btn btn-sm" id="clearHistBtn" style="padding:2px 7px;font-size:10.5px;">Clear</button>
    </div>
    <div class="hist scroll" id="histList"><div class="muted" style="text-align:center;padding:6px;">No rolls yet</div></div>
  </div>
</div>
"""
    js = r"""
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  const DIE_TYPES = [4,6,8,10,12,20,100];
  let sides = DIE_TYPES.includes(Number(cfg.sides)) ? Number(cfg.sides) : 20;
  let count = Math.max(1, Math.min(12, parseInt(cfg.count || 1, 10) || 1));
  let mod = Math.max(-20, Math.min(20, parseInt(cfg.modifier || 0, 10) || 0));
  let adv = "normal";
  if (cfg.advantage === true || String(cfg.advantage||"").toLowerCase() === "advantage") adv = "advantage";
  else if (String(cfg.advantage||"").toLowerCase() === "disadvantage") adv = "disadvantage";
  const history = [];

  const diePills = document.getElementById("diePills");
  const qtyVal = document.getElementById("qtyVal");
  const modVal = document.getElementById("modVal");
  const advWrap = document.getElementById("advWrap");
  const tray = document.getElementById("tray");
  const diceStage = document.getElementById("diceStage");
  const totalNum = document.getElementById("totalNum");
  const critBadge = document.getElementById("critBadge");
  const formulaTxt = document.getElementById("formulaTxt");
  const histList = document.getElementById("histList");
  const customExpr = document.getElementById("customExpr");

  function dieSvg(s, isNat20, isNat1){
    const stroke = isNat20 ? "#fde047" : (isNat1 ? "#f87171" : "var(--accent)");
    const fill = isNat20 ? "rgba(250,204,21,0.22)" : (isNat1 ? "rgba(248,113,113,0.22)" : "rgba(var(--accent-rgb),0.15)");
    let shape = '<polygon points="25,3 45,14 45,36 25,47 5,36 5,14"';
    if (s === 4) shape = '<polygon points="25,4 46,42 4,42"';
    else if (s === 6) shape = '<rect x="6" y="6" width="38" height="38" rx="8"';
    else if (s === 8 || s === 10) shape = '<polygon points="25,3 46,25 25,47 4,25"';
    else if (s === 12) shape = '<polygon points="25,3 46,18 38,44 12,44 4,18"';
    return '<svg viewBox="0 0 50 50" width="48" height="48">' + shape + ' fill="'+fill+'" stroke="'+stroke+'" stroke-width="2.2"/></svg>';
  }

  function fmtMod(m){ return m > 0 ? "+" + m : (m < 0 ? String(m) : "+0"); }

  function renderControls(){
    diePills.innerHTML = DIE_TYPES.map(d =>
      '<button class="pill' + (d===sides ? ' active' : '') + '" data-d="' + d + '">D' + d + '</button>'
    ).join("");
    diePills.querySelectorAll("button").forEach(b => b.onclick = () => {
      sides = Number(b.dataset.d);
      if (sides !== 20) adv = "normal";
      renderControls();
    });
    qtyVal.textContent = String(count);
    modVal.textContent = fmtMod(mod);
    advWrap.style.display = (sides === 20 && count === 1) ? "flex" : "none";
    ["advNormal","advAdv","advDis"].forEach(id => {
      const el = document.getElementById(id);
      el.classList.toggle("active", el.dataset.adv === adv);
    });
    const mStr = mod === 0 ? "" : (mod > 0 ? "+" + mod : String(mod));
    const advTag = (sides === 20 && count === 1 && adv !== "normal") ? (" (" + adv.slice(0,3).toUpperCase() + ")") : "";
    formulaTxt.textContent = count + "d" + sides + mStr + advTag;
  }

  function renderHistory(){
    if (!history.length){
      histList.innerHTML = '<div class="muted" style="text-align:center;padding:6px;">No rolls yet</div>';
      return;
    }
    histList.innerHTML = history.map(h =>
      '<div class="hist-row"><span class="mono muted">' + h.expr + ' → [' + h.rolls.join(", ") + ']</span>' +
      '<strong class="mono" style="color:' + (h.crit===20?'#fde047':(h.crit===1?'#fca5a5':'var(--accent)')) + '">' + h.total + '</strong></div>'
    ).join("");
  }

  function rollOnce(n, s, m, advMode){
    const useAdv = (s === 20 && n === 1 && (advMode === "advantage" || advMode === "disadvantage"));
    const rollCount = useAdv ? 2 : n;
    const raw = [];
    for (let i = 0; i < rollCount; i++) raw.push(Math.floor(Math.random() * s) + 1);

    let keptIdx = raw.map((_, i) => i);
    if (useAdv){
      const best = advMode === "advantage" ? (raw[0] >= raw[1] ? 0 : 1) : (raw[0] <= raw[1] ? 0 : 1);
      keptIdx = [best];
    }
    const keptVals = keptIdx.map(i => raw[i]);
    const total = keptVals.reduce((a,b) => a + b, 0) + m;
    const isNat20 = (s === 20 && keptVals.length === 1 && keptVals[0] === 20);
    const isNat1 = (s === 20 && keptVals.length === 1 && keptVals[0] === 1);

    tray.classList.remove("nat20","nat1");
    void tray.offsetWidth;
    if (isNat20) tray.classList.add("nat20");
    else if (isNat1) tray.classList.add("nat1");

    diceStage.innerHTML = raw.map((val, i) => {
      const kept = keptIdx.includes(i);
      const n20 = kept && s === 20 && val === 20;
      const n1 = kept && s === 20 && val === 1;
      return '<div class="die-chip rolling' + (kept ? '' : ' dropped') + '">' +
        dieSvg(s, n20, n1) + '<span class="die-num mono">' + val + '</span></div>';
    }).join("");

    totalNum.textContent = String(total);
    if (isNat20) critBadge.innerHTML = '<span class="crit-badge crit-20">NAT 20!</span>';
    else if (isNat1) critBadge.innerHTML = '<span class="crit-badge crit-1">NAT 1</span>';
    else critBadge.innerHTML = "";

    const mStr = m === 0 ? "" : (m > 0 ? "+" + m : String(m));
    const tag = useAdv ? (advMode === "advantage" ? " ADV" : " DIS") : "";
    const expr = n + "d" + s + mStr + tag;
    formulaTxt.textContent = expr + " = " + keptVals.join(" + ") + (m !== 0 ? (" " + (m>0?"+ ":"- ") + Math.abs(m)) : "");
    history.unshift({ expr, rolls: raw, total, crit: isNat20 ? 20 : (isNat1 ? 1 : 0) });
    if (history.length > 25) history.pop();
    renderHistory();
  }

  document.getElementById("qtyDec").onclick = () => { count = Math.max(1, count - 1); renderControls(); };
  document.getElementById("qtyInc").onclick = () => { count = Math.min(12, count + 1); renderControls(); };
  document.getElementById("modDec").onclick = () => { mod = Math.max(-20, mod - 1); renderControls(); };
  document.getElementById("modInc").onclick = () => { mod = Math.min(20, mod + 1); renderControls(); };
  ["advNormal","advAdv","advDis"].forEach(id => {
    document.getElementById(id).onclick = () => { adv = document.getElementById(id).dataset.adv; renderControls(); };
  });
  document.getElementById("rollBtn").onclick = () => rollOnce(count, sides, mod, adv);
  document.getElementById("clearHistBtn").onclick = () => { history.length = 0; renderHistory(); };

  function runCustom(){
    const txt = customExpr.value.trim().toLowerCase().replace(/\s+/g,"");
    const m = txt.match(/^(\d*)d(\d+)([+-]\d+)?$/);
    if (!m){ customExpr.style.borderColor = "#f87171"; setTimeout(() => customExpr.style.borderColor = "", 700); return; }
    const cn = Math.max(1, Math.min(20, parseInt(m[1] || "1", 10)));
    const cs = Math.max(2, Math.min(1000, parseInt(m[2], 10)));
    const cm = m[3] ? parseInt(m[3], 10) : 0;
    rollOnce(cn, cs, cm, "normal");
  }
  document.getElementById("customRollBtn").onclick = runCustom;
  customExpr.onkeydown = (e) => { if (e.key === "Enter") runCustom(); };

  renderControls();
  if (cfg.auto_roll) rollOnce(count, sides, mod, adv);
})();
"""
    return _wrap_preset_document("Polyhedral Dice Roller", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 2. Precision Stopwatch (`stopwatch`)
# ---------------------------------------------------------------------------
def _build_stopwatch(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.clock-card{display:flex;flex-direction:column;align-items:center;justify-content:center;padding:18px 12px;gap:4px;}
.clock-readout{font-size:42px;font-weight:800;letter-spacing:-0.02em;color:var(--text);
  text-shadow:0 0 22px rgba(var(--accent-rgb),0.26);}
.clock-cs{color:var(--accent);font-size:30px;}
.laps-card{flex:1;min-height:0;display:flex;flex-direction:column;gap:6px;padding:8px 10px;}
.lap-list{flex:1;display:flex;flex-direction:column;gap:4px;}
.lap-row{display:grid;grid-template-columns:48px 1fr 1fr auto;align-items:center;gap:6px;
  padding:5px 8px;border-radius:8px;background:rgba(255,255,255,0.035);font-size:12px;}
.badge{font-size:9.5px;font-weight:800;padding:2px 6px;border-radius:99px;text-transform:uppercase;letter-spacing:0.04em;}
.badge-fast{background:rgba(52,211,153,0.18);color:#34d399;border:1px solid rgba(52,211,153,0.45);}
.badge-slow{background:rgba(248,113,113,0.18);color:#f87171;border:1px solid rgba(248,113,113,0.45);}
"""
    body = """
<div class="app">
  <div class="card clock-card">
    <div class="clock-readout mono" id="display">00:00<span class="clock-cs">.00</span></div>
    <div class="muted mono" id="splitSub">Current Lap: 00:00.00</div>
  </div>
  <div class="row">
    <button class="btn btn-primary" id="startBtn" style="flex:1.4;">Start</button>
    <button class="btn" id="lapBtn" style="flex:1;" disabled>Lap</button>
    <button class="btn" id="resetBtn" style="flex:0.9;">Reset</button>
  </div>
  <div class="card laps-card">
    <div class="row-between"><span class="muted" style="font-weight:700;">Laps</span><span class="muted mono" id="lapCount">0 laps</span></div>
    <div class="lap-list scroll" id="lapList"><div class="muted" style="text-align:center;padding:18px 0;">Press Lap while running</div></div>
  </div>
</div>
"""
    js = """
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  let running = false, startPerf = 0, elapsed = 0, lastLapTotal = 0, rafId = 0;
  const laps = [];
  const display = document.getElementById("display");
  const splitSub = document.getElementById("splitSub");
  const startBtn = document.getElementById("startBtn");
  const lapBtn = document.getElementById("lapBtn");
  const resetBtn = document.getElementById("resetBtn");
  const lapList = document.getElementById("lapList");
  const lapCount = document.getElementById("lapCount");

  function fmt(ms, html){
    const totalCs = Math.floor(Math.max(0, ms) / 10);
    const cs = totalCs % 100;
    const totalSec = Math.floor(totalCs / 100);
    const sec = totalSec % 60;
    const min = Math.floor(totalSec / 60) % 60;
    const hr = Math.floor(totalSec / 3600);
    const p2 = n => String(n).padStart(2, "0");
    const main = (hr > 0 ? p2(hr) + ":" : "") + p2(min) + ":" + p2(sec);
    return html ? main + '<span class="clock-cs">.' + p2(cs) + '</span>' : main + "." + p2(cs);
  }

  function nowElapsed(){ return running ? elapsed + (performance.now() - startPerf) : elapsed; }

  function renderClock(){
    const cur = nowElapsed();
    display.innerHTML = fmt(cur, true);
    splitSub.textContent = "Current Lap: " + fmt(cur - lastLapTotal, false);
    if (running) rafId = requestAnimationFrame(renderClock);
  }

  function renderLaps(){
    lapCount.textContent = laps.length + (laps.length === 1 ? " lap" : " laps");
    if (!laps.length){
      lapList.innerHTML = '<div class="muted" style="text-align:center;padding:18px 0;">Press Lap while running</div>';
      return;
    }
    let minSplit = Infinity, maxSplit = -1;
    if (laps.length >= 2){
      laps.forEach(l => { if (l.split < minSplit) minSplit = l.split; if (l.split > maxSplit) maxSplit = l.split; });
    }
    lapList.innerHTML = laps.slice().reverse().map(l => {
      let badge = "";
      if (laps.length >= 2 && l.split === minSplit) badge = '<span class="badge badge-fast">Fastest</span>';
      else if (laps.length >= 2 && l.split === maxSplit) badge = '<span class="badge badge-slow">Slowest</span>';
      return '<div class="lap-row mono"><span class="muted">#' + l.num + '</span><span>+' + fmt(l.split,false) + '</span><span class="muted">' + fmt(l.total,false) + '</span><span>' + badge + '</span></div>';
    }).join("");
  }

  function toggle(){
    if (!running){
      running = true;
      startPerf = performance.now();
      startBtn.textContent = "Pause";
      lapBtn.disabled = false;
      rafId = requestAnimationFrame(renderClock);
    } else {
      elapsed += performance.now() - startPerf;
      running = false;
      cancelAnimationFrame(rafId);
      startBtn.textContent = "Resume";
      renderClock();
    }
  }

  function recordLap(){
    if (!running) return;
    const total = nowElapsed();
    const split = total - lastLapTotal;
    lastLapTotal = total;
    laps.push({ num: laps.length + 1, split, total });
    renderLaps();
  }

  function reset(){
    running = false;
    cancelAnimationFrame(rafId);
    elapsed = 0; lastLapTotal = 0; laps.length = 0;
    startBtn.textContent = "Start";
    lapBtn.disabled = true;
    renderClock();
    renderLaps();
  }

  startBtn.onclick = toggle;
  lapBtn.onclick = recordLap;
  resetBtn.onclick = reset;
  window.addEventListener("keydown", e => {
    if (e.code === "Space"){ e.preventDefault(); toggle(); }
    else if (e.key.toLowerCase() === "l"){ recordLap(); }
    else if (e.key.toLowerCase() === "r"){ reset(); }
  });

  renderClock();
  if (cfg.auto_start) toggle();
})();
"""
    return _wrap_preset_document("Precision Stopwatch", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 3. Countdown Timer (`timer`)
# ---------------------------------------------------------------------------
def _build_timer(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.ring-wrap{flex:1;display:flex;flex-direction:column;align-items:center;justify-content:center;position:relative;min-height:170px;}
.ring-svg{width:176px;height:176px;transform:rotate(-90deg);}
.ring-bg{fill:none;stroke:rgba(255,255,255,0.08);stroke-width:9;}
.ring-fg{fill:none;stroke:var(--accent);stroke-width:9;stroke-linecap:round;transition:stroke-dashoffset .12s linear,stroke .25s;}
.ring-center{position:absolute;display:flex;flex-direction:column;align-items:center;gap:2px;}
.ring-time{font-size:30px;font-weight:800;letter-spacing:-0.01em;}
.ring-label{font-size:11px;color:var(--accent);font-weight:700;max-width:136px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}
.done-pulse .ring-fg{stroke:#34d399;filter:drop-shadow(0 0 10px rgba(52,211,153,0.65));}
.done-pulse .ring-time{color:#34d399;}
.hms-grid{display:grid;grid-template-columns:1fr 1fr 1fr;gap:6px;}
.hms-box{display:flex;flex-direction:column;align-items:center;gap:2px;}
.hms-box input{width:100%;text-align:center;font-weight:700;}
"""
    body = """
<div class="app">
  <div class="row wrap" id="presets" style="justify-content:center;">
    <button class="pill" data-s="60">1m</button>
    <button class="pill" data-s="180">3m</button>
    <button class="pill" data-s="300">5m</button>
    <button class="pill" data-s="600">10m</button>
    <button class="pill" data-s="900">15m</button>
    <button class="pill" data-s="1500">25m</button>
  </div>
  <div class="card ring-wrap" id="ringCard">
    <svg class="ring-svg" viewBox="0 0 180 180">
      <circle class="ring-bg" cx="90" cy="90" r="76"/>
      <circle class="ring-fg" id="ringFg" cx="90" cy="90" r="76"/>
    </svg>
    <div class="ring-center">
      <div class="ring-label" id="lblTxt"></div>
      <div class="ring-time mono" id="timeTxt">05:00</div>
      <div class="muted" id="statusTxt">Ready</div>
    </div>
  </div>
  <div class="hms-grid">
    <div class="hms-box"><span class="muted">Hours</span><input class="input mono" id="inH" type="number" min="0" max="23" value="0"></div>
    <div class="hms-box"><span class="muted">Min</span><input class="input mono" id="inM" type="number" min="0" max="59" value="5"></div>
    <div class="hms-box"><span class="muted">Sec</span><input class="input mono" id="inS" type="number" min="0" max="59" value="0"></div>
  </div>
  <div class="row">
    <button class="btn btn-primary" id="startBtn" style="flex:1.4;">Start</button>
    <button class="btn" id="plusMinBtn">+1m</button>
    <button class="btn" id="resetBtn">Reset</button>
  </div>
</div>
"""
    js = """
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  const C = 2 * Math.PI * 76;
  const ringFg = document.getElementById("ringFg");
  ringFg.style.strokeDasharray = String(C);
  const ringCard = document.getElementById("ringCard");
  const timeTxt = document.getElementById("timeTxt");
  const statusTxt = document.getElementById("statusTxt");
  const lblTxt = document.getElementById("lblTxt");
  const inH = document.getElementById("inH"), inM = document.getElementById("inM"), inS = document.getElementById("inS");
  const startBtn = document.getElementById("startBtn");

  let initSec = 300;
  if (cfg.seconds != null && Number(cfg.seconds) > 0) initSec = Math.round(Number(cfg.seconds));
  else if (cfg.minutes != null && Number(cfg.minutes) > 0) initSec = Math.round(Number(cfg.minutes) * 60);
  if (cfg.label) lblTxt.textContent = String(cfg.label).slice(0, 32);

  let totalMs = initSec * 1000, remMs = totalMs, running = false, endPerf = 0, rafId = 0;

  function playStarkChime(){
    try {
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      if (!AudioCtx) return;
      const ctx = new AudioCtx();
      const notes = [880, 1174.66, 1760];
      notes.forEach((freq, idx) => {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.type = "triangle";
        osc.frequency.value = freq;
        const t0 = ctx.currentTime + idx * 0.19;
        gain.gain.setValueAtTime(0.0001, t0);
        gain.gain.exponentialRampToValueAtTime(0.24, t0 + 0.02);
        gain.gain.exponentialRampToValueAtTime(0.0001, t0 + 0.48);
        osc.connect(gain); gain.connect(ctx.destination);
        osc.start(t0); osc.stop(t0 + 0.5);
      });
    } catch(_e){}
  }

  function syncInputs(sec){
    const s = Math.max(0, Math.round(sec));
    inH.value = String(Math.floor(s / 3600));
    inM.value = String(Math.floor((s % 3600) / 60));
    inS.value = String(s % 60);
  }

  function fmt(ms){
    const s = Math.ceil(Math.max(0, ms) / 1000);
    const hr = Math.floor(s / 3600), mn = Math.floor((s % 3600) / 60), sc = s % 60;
    const p = n => String(n).padStart(2, "0");
    return hr > 0 ? p(hr)+":"+p(mn)+":"+p(sc) : p(mn)+":"+p(sc);
  }

  function render(){
    const cur = running ? Math.max(0, endPerf - performance.now()) : remMs;
    timeTxt.textContent = fmt(cur);
    const frac = totalMs > 0 ? (cur / totalMs) : 0;
    ringFg.style.strokeDashoffset = String(C * (1 - Math.max(0, Math.min(1, frac))));
    if (running){
      if (cur <= 0){
        running = false; remMs = 0;
        ringCard.classList.add("done-pulse");
        statusTxt.textContent = "Complete";
        startBtn.textContent = "Start";
        playStarkChime();
        return;
      }
      rafId = requestAnimationFrame(render);
    }
  }

  function setSeconds(sec){
    running = false; cancelAnimationFrame(rafId);
    ringCard.classList.remove("done-pulse");
    const clean = Math.max(1, Math.min(86399, Math.round(sec)));
    totalMs = clean * 1000; remMs = totalMs;
    syncInputs(clean);
    statusTxt.textContent = "Ready";
    startBtn.textContent = "Start";
    document.querySelectorAll("#presets .pill").forEach(b => b.classList.toggle("active", Number(b.dataset.s) === clean));
    render();
  }

  function readInputs(){
    const sec = (parseInt(inH.value||0,10)*3600) + (parseInt(inM.value||0,10)*60) + parseInt(inS.value||0,10);
    setSeconds(Math.max(1, sec));
  }

  function toggle(){
    if (!running){
      if (remMs <= 0) remMs = totalMs;
      ringCard.classList.remove("done-pulse");
      running = true;
      endPerf = performance.now() + remMs;
      statusTxt.textContent = "Running";
      startBtn.textContent = "Pause";
      rafId = requestAnimationFrame(render);
    } else {
      remMs = Math.max(0, endPerf - performance.now());
      running = false;
      cancelAnimationFrame(rafId);
      statusTxt.textContent = "Paused";
      startBtn.textContent = "Resume";
      render();
    }
  }

  document.querySelectorAll("#presets .pill").forEach(b => b.onclick = () => setSeconds(Number(b.dataset.s)));
  [inH, inM, inS].forEach(inp => inp.onchange = readInputs);
  startBtn.onclick = toggle;
  document.getElementById("plusMinBtn").onclick = () => {
    totalMs += 60000;
    if (running) endPerf += 60000; else remMs += 60000;
    ringCard.classList.remove("done-pulse");
    render();
  };
  document.getElementById("resetBtn").onclick = () => setSeconds(Math.round(totalMs / 1000));

  setSeconds(initSec);
  if (cfg.auto_start) toggle();
})();
"""
    return _wrap_preset_document("Countdown Timer", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 4. Pomodoro Focus (`pomodoro`)
# ---------------------------------------------------------------------------
def _build_pomodoro(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.pomo-ring-wrap{flex:1;display:flex;flex-direction:column;align-items:center;justify-content:center;position:relative;min-height:172px;}
.pomo-svg{width:176px;height:176px;transform:rotate(-90deg);}
.pomo-bg{fill:none;stroke:rgba(255,255,255,0.08);stroke-width:9;}
.pomo-fg{fill:none;stroke:var(--accent);stroke-width:9;stroke-linecap:round;transition:stroke-dashoffset .12s linear,stroke .25s;}
.pomo-center{position:absolute;display:flex;flex-direction:column;align-items:center;gap:4px;}
.pomo-time{font-size:32px;font-weight:800;}
.dots{display:flex;gap:7px;align-items:center;}
.dot{width:10px;height:10px;border-radius:50%;border:1.5px solid rgba(var(--accent-rgb),0.55);background:transparent;transition:all .2s;}
.dot.done{background:var(--accent);box-shadow:0 0 8px rgba(var(--accent-rgb),0.65);}
.cfg-grid{display:grid;grid-template-columns:1fr 1fr 1fr;gap:6px;}
.cfg-item{display:flex;flex-direction:column;align-items:center;gap:2px;}
.cfg-item input{width:100%;text-align:center;font-weight:700;padding:4px 6px;}
"""
    body = """
<div class="app">
  <div class="tabs">
    <button class="tab active" data-mode="focus">Focus</button>
    <button class="tab" data-mode="short">Short Break</button>
    <button class="tab" data-mode="long">Long Break</button>
  </div>
  <div class="card pomo-ring-wrap">
    <svg class="pomo-svg" viewBox="0 0 180 180">
      <circle class="pomo-bg" cx="90" cy="90" r="76"/>
      <circle class="pomo-fg" id="pomoFg" cx="90" cy="90" r="76"/>
    </svg>
    <div class="pomo-center">
      <div class="muted" id="phaseLbl" style="font-weight:700;letter-spacing:0.06em;text-transform:uppercase;">Focus</div>
      <div class="pomo-time mono" id="pomoTime">25:00</div>
      <div class="dots" id="dots"></div>
    </div>
  </div>
  <div class="row">
    <button class="btn btn-primary" id="startBtn" style="flex:1.4;">Start</button>
    <button class="btn" id="skipBtn">Next</button>
    <button class="btn" id="resetBtn">Reset</button>
  </div>
  <div class="card cfg-grid" style="padding:8px;">
    <div class="cfg-item"><span class="muted">Focus (m)</span><input class="input mono" id="dFocus" type="number" min="1" max="90" value="25"></div>
    <div class="cfg-item"><span class="muted">Short (m)</span><input class="input mono" id="dShort" type="number" min="1" max="30" value="5"></div>
    <div class="cfg-item"><span class="muted">Long (m)</span><input class="input mono" id="dLong" type="number" min="1" max="60" value="15"></div>
  </div>
</div>
"""
    js = """
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  const C = 2 * Math.PI * 76;
  const fg = document.getElementById("pomoFg");
  fg.style.strokeDasharray = String(C);
  const timeEl = document.getElementById("pomoTime");
  const phaseLbl = document.getElementById("phaseLbl");
  const dotsEl = document.getElementById("dots");
  const startBtn = document.getElementById("startBtn");
  const dFocus = document.getElementById("dFocus");
  const dShort = document.getElementById("dShort");
  const dLong = document.getElementById("dLong");

  const mins = {
    focus: Math.max(1, Math.min(90, parseInt(cfg.focus_min || 25, 10) || 25)),
    short: Math.max(1, Math.min(30, parseInt(cfg.short_min || 5, 10) || 5)),
    long: Math.max(1, Math.min(60, parseInt(cfg.long_min || 15, 10) || 15)),
  };
  dFocus.value = mins.focus; dShort.value = mins.short; dLong.value = mins.long;

  let mode = "focus", sessionsDone = 0, running = false, totalMs = mins.focus * 60000, remMs = totalMs, endPerf = 0, rafId = 0;

  function chime(){
    try {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      const ctx = new AC();
      [659.25, 987.77, 1318.5].forEach((f, i) => {
        const o = ctx.createOscillator(), g = ctx.createGain();
        o.type = "sine"; o.frequency.value = f;
        const t = ctx.currentTime + i * 0.16;
        g.gain.setValueAtTime(0.0001, t);
        g.gain.exponentialRampToValueAtTime(0.22, t + 0.02);
        g.gain.exponentialRampToValueAtTime(0.0001, t + 0.42);
        o.connect(g); g.connect(ctx.destination);
        o.start(t); o.stop(t + 0.45);
      });
    } catch(_e){}
  }

  function renderDots(){
    const filled = sessionsDone % 4;
    let html = "";
    for (let i = 0; i < 4; i++) html += '<span class="dot' + (i < filled ? ' done' : '') + '"></span>';
    dotsEl.innerHTML = html;
  }

  function modeColor(m){
    if (m === "short") return "#34d399";
    if (m === "long") return "#38bdf8";
    return "var(--accent)";
  }

  function setMode(nextMode){
    running = false; cancelAnimationFrame(rafId);
    mode = nextMode;
    totalMs = mins[mode] * 60000; remMs = totalMs;
    phaseLbl.textContent = mode === "focus" ? "Focus" : (mode === "short" ? "Short Break" : "Long Break");
    fg.style.stroke = modeColor(mode);
    startBtn.textContent = "Start";
    document.querySelectorAll(".tab").forEach(t => t.classList.toggle("active", t.dataset.mode === mode));
    render();
  }

  function advancePhase(withChime){
    if (withChime) chime();
    if (mode === "focus"){
      sessionsDone += 1;
      renderDots();
      setMode(sessionsDone % 4 === 0 ? "long" : "short");
    } else {
      setMode("focus");
    }
  }

  function render(){
    const cur = running ? Math.max(0, endPerf - performance.now()) : remMs;
    const s = Math.ceil(cur / 1000);
    timeEl.textContent = String(Math.floor(s / 60)).padStart(2, "0") + ":" + String(s % 60).padStart(2, "0");
    fg.style.strokeDashoffset = String(C * (1 - (totalMs > 0 ? cur / totalMs : 0)));
    if (running){
      if (cur <= 0){ advancePhase(true); return; }
      rafId = requestAnimationFrame(render);
    }
  }

  function toggle(){
    if (!running){
      running = true; endPerf = performance.now() + remMs; startBtn.textContent = "Pause";
      rafId = requestAnimationFrame(render);
    } else {
      remMs = Math.max(0, endPerf - performance.now()); running = false; cancelAnimationFrame(rafId);
      startBtn.textContent = "Resume"; render();
    }
  }

  document.querySelectorAll(".tab").forEach(t => t.onclick = () => setMode(t.dataset.mode));
  startBtn.onclick = toggle;
  document.getElementById("skipBtn").onclick = () => advancePhase(false);
  document.getElementById("resetBtn").onclick = () => setMode(mode);
  [dFocus, dShort, dLong].forEach(el => el.onchange = () => {
    mins.focus = Math.max(1, Math.min(90, parseInt(dFocus.value||25,10)));
    mins.short = Math.max(1, Math.min(30, parseInt(dShort.value||5,10)));
    mins.long = Math.max(1, Math.min(60, parseInt(dLong.value||15,10)));
    if (!running) setMode(mode);
  });

  renderDots();
  setMode("focus");
  if (cfg.auto_start) toggle();
})();
"""
    return _wrap_preset_document("Pomodoro Focus", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 5. Stark Calculator (`calculator`)
# ---------------------------------------------------------------------------
def _build_calculator(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.calc-screen{padding:10px 12px;display:flex;flex-direction:column;align-items:flex-end;gap:3px;min-height:74px;}
.calc-expr{font-size:12px;color:var(--muted);min-height:16px;word-break:break-all;text-align:right;}
.calc-res{font-size:28px;font-weight:800;color:var(--text);word-break:break-all;text-align:right;}
.calc-grid{display:grid;grid-template-columns:repeat(4,1fr);gap:6px;flex:1;}
.sci-grid{display:grid;grid-template-columns:repeat(5,1fr);gap:5px;}
.key{border:1px solid var(--border);border-radius:9px;background:rgba(255,255,255,0.05);color:var(--text);
  font-size:14px;font-weight:700;cursor:pointer;display:flex;align-items:center;justify-content:center;
  min-height:36px;transition:all .1s;}
.key:hover{background:rgba(255,255,255,0.11);border-color:rgba(var(--accent-rgb),0.45);}
.key:active{transform:scale(0.95);}
.key-op{color:var(--accent);background:rgba(var(--accent-rgb),0.12);border-color:rgba(var(--accent-rgb),0.26);}
.key-eq{background:var(--accent);color:#090b10;border-color:var(--accent);font-weight:800;}
.key-sci{min-height:30px;font-size:11.5px;color:#cbd5e1;}
.hist-pop{max-height:72px;display:flex;flex-direction:column;gap:3px;}
.hist-item{display:flex;justify-content:space-between;font-size:11px;padding:3px 7px;border-radius:6px;
  background:rgba(255,255,255,0.04);cursor:pointer;}
.hist-item:hover{background:rgba(var(--accent-rgb),0.15);}
"""
    body = """
<div class="app" style="gap:7px;">
  <div class="row-between">
    <div class="row">
      <button class="pill active" id="sciToggle">Scientific</button>
      <button class="pill" id="degToggle">DEG</button>
    </div>
    <button class="pill" id="histToggle">History (0)</button>
  </div>
  <div class="card hist-pop scroll" id="histBox" style="display:none;padding:6px;"></div>
  <div class="card calc-screen">
    <div class="calc-expr mono" id="exprEl"></div>
    <div class="calc-res mono" id="resEl">0</div>
  </div>
  <div class="sci-grid" id="sciRow">
    <button class="key key-sci" data-v="sin(">sin</button>
    <button class="key key-sci" data-v="cos(">cos</button>
    <button class="key key-sci" data-v="tan(">tan</button>
    <button class="key key-sci" data-v="log(">log</button>
    <button class="key key-sci" data-v="ln(">ln</button>
    <button class="key key-sci" data-v="√(">√</button>
    <button class="key key-sci" data-v="^">xʸ</button>
    <button class="key key-sci" data-v="π">π</button>
    <button class="key key-sci" data-v="(">(</button>
    <button class="key key-sci" data-v=")">)</button>
  </div>
  <div class="calc-grid" id="stdGrid">
    <button class="key key-op" data-act="clear">C</button>
    <button class="key key-op" data-act="back">⌫</button>
    <button class="key key-op" data-v="%">%</button>
    <button class="key key-op" data-v="÷">÷</button>
    <button class="key" data-v="7">7</button>
    <button class="key" data-v="8">8</button>
    <button class="key" data-v="9">9</button>
    <button class="key key-op" data-v="×">×</button>
    <button class="key" data-v="4">4</button>
    <button class="key" data-v="5">5</button>
    <button class="key" data-v="6">6</button>
    <button class="key key-op" data-v="-">−</button>
    <button class="key" data-v="1">1</button>
    <button class="key" data-v="2">2</button>
    <button class="key" data-v="3">3</button>
    <button class="key key-op" data-v="+">+</button>
    <button class="key" data-act="neg">±</button>
    <button class="key" data-v="0">0</button>
    <button class="key" data-v=".">.</button>
    <button class="key key-eq" data-act="eq">=</button>
  </div>
</div>
"""
    js = r"""
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  let expr = "", useDeg = true, showSci = true, showHist = false, justEvaluated = false;
  const hist = [];
  const exprEl = document.getElementById("exprEl");
  const resEl = document.getElementById("resEl");
  const sciRow = document.getElementById("sciRow");
  const sciToggle = document.getElementById("sciToggle");
  const degToggle = document.getElementById("degToggle");
  const histToggle = document.getElementById("histToggle");
  const histBox = document.getElementById("histBox");

  function evalMath(raw){
    if (!raw || !raw.trim()) return null;
    let s = raw.replace(/×/g,"*").replace(/÷/g,"/").replace(/−/g,"-")
      .replace(/π/g,"(Math.PI)").replace(/√\(/g,"Math.sqrt(").replace(/√(\d+(?:\.\d+)?)/g,"Math.sqrt($1)")
      .replace(/(\d|\))(?=\(|Math\.)/g,"$1*")
      .replace(/(\d+(?:\.\d+)?)%/g,"($1/100)")
      .replace(/\^/g,"**");
    const trigK = useDeg ? "(Math.PI/180)*" : "";
    s = s.replace(/\bsin\(/g,"Math.sin("+trigK)
         .replace(/\bcos\(/g,"Math.cos("+trigK)
         .replace(/\btan\(/g,"Math.tan("+trigK)
         .replace(/\blog\(/g,"Math.log10(")
         .replace(/\bln\(/g,"Math.log(");
    // Strict whitelist check: only math tokens, digits, operators, parens
    const stripped = s.replace(/Math\.(?:PI|E|sqrt|sin|cos|tan|log10|log)/g, "");
    if (/[^0-9+\-*/().\s]/.test(stripped)) return null;
    try {
      const val = Function('"use strict";return (' + s + ');')();
      if (typeof val !== "number" || !Number.isFinite(val)) return null;
      return Math.round(val * 1e11) / 1e11;
    } catch(_e){ return null; }
  }

  function fmtNum(n){
    if (n === null || n === undefined) return "Error";
    if (Math.abs(n) >= 1e12 || (Math.abs(n) > 0 && Math.abs(n) < 1e-7)) return n.toExponential(6);
    return String(n);
  }

  function updateDisplay(){
    exprEl.textContent = expr || "";
    const preview = evalMath(expr);
    if (!expr) resEl.textContent = "0";
    else if (preview !== null) resEl.textContent = fmtNum(preview);
    else resEl.textContent = expr;
  }

  function renderHist(){
    histToggle.textContent = "History (" + hist.length + ")";
    histBox.innerHTML = hist.length ? hist.map((h, i) =>
      '<div class="hist-item mono" data-i="' + i + '"><span class="muted">' + h.e + '</span><strong style="color:var(--accent)">' + h.r + '</strong></div>'
    ).join("") : '<div class="muted" style="text-align:center;">No history yet</div>';
    histBox.querySelectorAll(".hist-item").forEach(el => el.onclick = () => {
      expr = hist[Number(el.dataset.i)].r; justEvaluated = false; updateDisplay();
    });
  }

  function commitEq(){
    const val = evalMath(expr);
    if (val === null){ resEl.textContent = "Error"; return; }
    const formatted = fmtNum(val);
    hist.unshift({ e: expr, r: formatted });
    if (hist.length > 20) hist.pop();
    renderHist();
    exprEl.textContent = expr + " =";
    resEl.textContent = formatted;
    expr = formatted;
    justEvaluated = true;
  }

  function pushVal(v){
    if (justEvaluated && /^[0-9.π(]$/.test(v)) expr = "";
    justEvaluated = false;
    expr += v;
    updateDisplay();
  }

  document.querySelectorAll(".key").forEach(btn => {
    btn.onclick = () => {
      const act = btn.dataset.act;
      if (act === "clear"){ expr = ""; justEvaluated = false; updateDisplay(); }
      else if (act === "back"){ expr = expr.slice(0, -1); justEvaluated = false; updateDisplay(); }
      else if (act === "neg"){ expr = expr.startsWith("-") ? expr.slice(1) : "-" + expr; updateDisplay(); }
      else if (act === "eq"){ commitEq(); }
      else if (btn.dataset.v){ pushVal(btn.dataset.v); }
    };
  });

  sciToggle.onclick = () => { showSci = !showSci; sciToggle.classList.toggle("active", showSci); sciRow.style.display = showSci ? "grid" : "none"; };
  degToggle.onclick = () => { useDeg = !useDeg; degToggle.textContent = useDeg ? "DEG" : "RAD"; updateDisplay(); };
  histToggle.onclick = () => { showHist = !showHist; histToggle.classList.toggle("active", showHist); histBox.style.display = showHist ? "flex" : "none"; renderHist(); };

  window.addEventListener("keydown", e => {
    if (e.key >= "0" && e.key <= "9") pushVal(e.key);
    else if (["+","-","(",")",".","^","%"].includes(e.key)) pushVal(e.key);
    else if (e.key === "*") pushVal("×");
    else if (e.key === "/") { e.preventDefault(); pushVal("÷"); }
    else if (e.key === "Enter" || e.key === "="){ e.preventDefault(); commitEq(); }
    else if (e.key === "Backspace"){ expr = expr.slice(0,-1); updateDisplay(); }
    else if (e.key === "Escape"){ expr = ""; updateDisplay(); }
  });

  if (cfg.expression){
    expr = String(cfg.expression);
    commitEq();
  } else {
    updateDisplay();
  }
})();
"""
    return _wrap_preset_document("Stark Calculator", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 6. Multi-Tally Counter & Scoreboard (`counter`)
# ---------------------------------------------------------------------------
def _build_counter(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.list{flex:1;min-height:0;display:flex;flex-direction:column;gap:8px;}
.c-card{display:flex;flex-direction:column;gap:8px;padding:10px 11px;}
.c-name{background:transparent;border:none;border-bottom:1px solid transparent;color:var(--text);font-weight:700;
  font-size:13px;outline:none;padding:2px 0;flex:1;min-width:60px;}
.c-name:focus{border-bottom-color:var(--accent);}
.c-val{font-size:28px;font-weight:800;color:var(--accent);min-width:56px;text-align:right;}
.c-btns{display:flex;gap:5px;}
.c-btns .btn{flex:1;padding:6px 4px;font-size:12px;}
"""
    body = """
<div class="app">
  <div class="row-between">
    <span class="pill active mono" id="totalPill">Total: 0</span>
    <div class="row">
      <button class="btn btn-sm btn-primary" id="addBtn">+ Add</button>
      <button class="btn btn-sm" id="resetAllBtn">Reset All</button>
    </div>
  </div>
  <div class="list scroll" id="counterList"></div>
</div>
"""
    js = """
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  let items = [];
  if (Array.isArray(cfg.counters) && cfg.counters.length){
    items = cfg.counters.slice(0, 12).map((c, i) => {
      if (typeof c === "string") return { id: i+1, name: c, value: 0 };
      if (c && typeof c === "object") return { id: i+1, name: String(c.name || ("Counter " + (i+1))), value: Number(c.value || 0) || 0 };
      return { id: i+1, name: "Counter " + (i+1), value: 0 };
    });
  } else {
    items = [{ id: 1, name: "Player 1", value: 0 }, { id: 2, name: "Player 2", value: 0 }];
  }
  let nextId = items.length + 1;
  const listEl = document.getElementById("counterList");
  const totalPill = document.getElementById("totalPill");

  function render(){
    const sum = items.reduce((a, b) => a + b.value, 0);
    totalPill.textContent = "Total: " + sum;
    listEl.innerHTML = items.map(it =>
      '<div class="card c-card" data-id="' + it.id + '">' +
        '<div class="row-between">' +
          '<input class="c-name" value="' + it.name.replace(/"/g,"&quot;") + '" aria-label="Counter name"/>' +
          '<span class="c-val mono">' + it.value + '</span>' +
        '</div>' +
        '<div class="c-btns">' +
          '<button class="btn" data-d="-1">−1</button>' +
          '<button class="btn btn-primary" data-d="1">+1</button>' +
          '<button class="btn" data-d="5">+5</button>' +
          '<button class="btn" data-act="zero">0</button>' +
          (items.length > 1 ? '<button class="btn btn-danger" data-act="del" style="flex:0.55;">×</button>' : '') +
        '</div>' +
      '</div>'
    ).join("");

    listEl.querySelectorAll(".c-card").forEach(card => {
      const id = Number(card.dataset.id);
      const item = items.find(x => x.id === id);
      if (!item) return;
      card.querySelector(".c-name").oninput = e => { item.name = e.target.value; };
      card.querySelectorAll("button").forEach(btn => btn.onclick = () => {
        if (btn.dataset.d){ item.value += Number(btn.dataset.d); render(); }
        else if (btn.dataset.act === "zero"){ item.value = 0; render(); }
        else if (btn.dataset.act === "del"){ items = items.filter(x => x.id !== id); render(); }
      });
    });
  }

  document.getElementById("addBtn").onclick = () => {
    if (items.length >= 16) return;
    items.push({ id: nextId++, name: "Counter " + (items.length + 1), value: 0 });
    render();
  };
  document.getElementById("resetAllBtn").onclick = () => { items.forEach(x => x.value = 0); render(); };
  render();
})();
"""
    return _wrap_preset_document("Tally & Scoreboard", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 7. Coin Flip & Decision Spin Wheel (`coin_flip`)
# ---------------------------------------------------------------------------
def _build_coin_flip(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.pane{flex:1;min-height:0;display:flex;flex-direction:column;gap:9px;}
.coin-stage{flex:1;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;perspective:700px;}
.coin{width:116px;height:116px;position:relative;transform-style:preserve-3d;transition:transform 1.05s cubic-bezier(.18,.82,.26,1);}
.face{position:absolute;inset:0;border-radius:50%;backface-visibility:hidden;display:flex;flex-direction:column;
  align-items:center;justify-content:center;font-weight:800;letter-spacing:0.08em;border:3px solid var(--accent);
  box-shadow:0 8px 26px rgba(0,0,0,0.55),inset 0 0 22px rgba(var(--accent-rgb),0.25);}
.face-heads{background:radial-gradient(circle at 32% 28%,rgba(var(--accent-rgb),0.45),#1a2030 70%);color:#fff;}
.face-tails{transform:rotateY(180deg);background:radial-gradient(circle at 32% 28%,rgba(56,189,248,0.36),#111827 70%);
  border-color:#38bdf8;color:#e0f2fe;}
.stats{display:grid;grid-template-columns:repeat(3,1fr);gap:6px;text-align:center;}
.stat-v{font-size:16px;font-weight:800;color:var(--accent);}
.wheel-wrap{position:relative;display:flex;flex-direction:column;align-items:center;justify-content:center;padding:6px;}
.pointer{width:0;height:0;border-left:9px solid transparent;border-right:9px solid transparent;
  border-top:14px solid var(--accent);filter:drop-shadow(0 2px 6px rgba(var(--accent-rgb),0.65));margin-bottom:-6px;z-index:2;}
.wheel-svg{width:176px;height:176px;transition:transform 3.1s cubic-bezier(.12,.84,.18,1);}
.winner-banner{padding:6px 12px;border-radius:99px;background:rgba(var(--accent-rgb),0.18);
  border:1px solid var(--accent);color:var(--accent);font-weight:800;font-size:13px;text-align:center;}
.opt-list{display:flex;flex-wrap:wrap;gap:4px;max-height:68px;}
.opt-chip{display:inline-flex;align-items:center;gap:4px;padding:3px 8px;border-radius:99px;
  background:rgba(255,255,255,0.06);border:1px solid var(--border);font-size:11px;}
.opt-chip button{background:none;border:none;color:var(--muted);cursor:pointer;padding:0;font-weight:700;}
.opt-chip button:hover{color:#f87171;}
"""
    body = """
<div class="app">
  <div class="tabs">
    <button class="tab active" id="tabCoin">Coin Flip</button>
    <button class="tab" id="tabWheel">Spin Wheel</button>
  </div>
  <div class="pane" id="paneCoin">
    <div class="card coin-stage">
      <div class="coin" id="coinEl">
        <div class="face face-heads"><span style="font-size:26px;">★</span><span>HEADS</span></div>
        <div class="face face-tails"><span style="font-size:26px;">◈</span><span>TAILS</span></div>
      </div>
      <div id="coinOutcome" style="font-size:15px;font-weight:800;color:var(--accent);">Ready to Flip</div>
    </div>
    <div class="card stats">
      <div><div class="muted">Heads</div><div class="stat-v mono" id="stH">0</div></div>
      <div><div class="muted">Tails</div><div class="stat-v mono" id="stT" style="color:#38bdf8;">0</div></div>
      <div><div class="muted">Total</div><div class="stat-v mono" id="stAll" style="color:var(--text);">0</div></div>
    </div>
    <div class="row">
      <button class="btn btn-primary" id="flipBtn" style="flex:1.5;">Flip Coin</button>
      <button class="btn" id="resetCoinBtn">Reset</button>
    </div>
  </div>
  <div class="pane" id="paneWheel" style="display:none;">
    <div class="card wheel-wrap">
      <div class="pointer"></div>
      <svg class="wheel-svg" id="wheelSvg" viewBox="-100 -100 200 200"></svg>
    </div>
    <div class="winner-banner" id="winnerEl">Spin to decide!</div>
    <div class="row">
      <input class="input" id="optInput" placeholder="Add option..." style="flex:1;">
      <button class="btn btn-sm" id="addOptBtn">Add</button>
      <button class="btn btn-sm btn-primary" id="spinBtn">Spin</button>
    </div>
    <div class="opt-list scroll" id="optList"></div>
  </div>
</div>
"""
    js = """
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  const tabCoin = document.getElementById("tabCoin"), tabWheel = document.getElementById("tabWheel");
  const paneCoin = document.getElementById("paneCoin"), paneWheel = document.getElementById("paneWheel");
  const coinEl = document.getElementById("coinEl"), coinOutcome = document.getElementById("coinOutcome");
  let heads = 0, tails = 0, coinAngle = 0, coinBusy = false;

  function setTab(m){
    const isW = m === "wheel";
    tabCoin.classList.toggle("active", !isW); tabWheel.classList.toggle("active", isW);
    paneCoin.style.display = isW ? "none" : "flex"; paneWheel.style.display = isW ? "flex" : "none";
  }
  tabCoin.onclick = () => setTab("coin");
  tabWheel.onclick = () => setTab("wheel");

  function flipCoin(){
    if (coinBusy) return;
    coinBusy = true;
    const isHeads = Math.random() < 0.5;
    const baseSpins = 1440;
    const targetMod = isHeads ? 0 : 180;
    const curMod = ((coinAngle % 360) + 360) % 360;
    coinAngle += baseSpins + ((targetMod - curMod + 360) % 360);
    coinEl.style.transform = "rotateY(" + coinAngle + "deg)";
    coinOutcome.textContent = "Flipping...";
    setTimeout(() => {
      if (isHeads) heads++; else tails++;
      document.getElementById("stH").textContent = String(heads);
      document.getElementById("stT").textContent = String(tails);
      document.getElementById("stAll").textContent = String(heads + tails);
      coinOutcome.textContent = isHeads ? "HEADS ★" : "TAILS ◈";
      coinBusy = false;
    }, 1060);
  }
  document.getElementById("flipBtn").onclick = flipCoin;
  document.getElementById("resetCoinBtn").onclick = () => {
    heads = 0; tails = 0;
    document.getElementById("stH").textContent = "0";
    document.getElementById("stT").textContent = "0";
    document.getElementById("stAll").textContent = "0";
    coinOutcome.textContent = "Ready to Flip";
  };

  const PALETTE = ["#f0b44c","#38bdf8","#34d399","#f472b6","#a78bfa","#fb923c","#f87171","#2dd4bf"];
  let options = Array.isArray(cfg.options) && cfg.options.length >= 2
    ? cfg.options.slice(0, 12).map(x => String(x).trim()).filter(Boolean)
    : ["Pizza", "Sushi", "Burgers", "Tacos", "Pasta"];
  let wheelDeg = 0, spinning = false;
  const wheelSvg = document.getElementById("wheelSvg");
  const winnerEl = document.getElementById("winnerEl");
  const optList = document.getElementById("optList");
  const optInput = document.getElementById("optInput");

  function renderWheel(){
    const n = Math.max(2, options.length);
    const step = 360 / n;
    let svg = "";
    for (let i = 0; i < n; i++){
      const a0 = (i * step - 90) * Math.PI / 180;
      const a1 = ((i + 1) * step - 90) * Math.PI / 180;
      const x1 = 94 * Math.cos(a0), y1 = 94 * Math.sin(a0);
      const x2 = 94 * Math.cos(a1), y2 = 94 * Math.sin(a1);
      const large = step > 180 ? 1 : 0;
      const col = PALETTE[i % PALETTE.length];
      svg += '<path d="M0,0 L'+x1.toFixed(1)+','+y1.toFixed(1)+' A94,94 0 '+large+',1 '+x2.toFixed(1)+','+y2.toFixed(1)+' Z" fill="'+col+'" fill-opacity="0.82" stroke="#070a10" stroke-width="2"/>';
      const mid = (i + 0.5) * step - 90;
      const lbl = (options[i] || "").slice(0, 11).replace(/[<>&]/g,"");
      svg += '<text x="54" y="4" fill="#090b10" font-size="10.5" font-weight="800" text-anchor="middle" transform="rotate('+mid.toFixed(1)+')">'+lbl+'</text>';
    }
    svg += '<circle cx="0" cy="0" r="14" fill="#070a10" stroke="var(--accent)" stroke-width="2.5"/>';
    wheelSvg.innerHTML = svg;
    optList.innerHTML = options.map((o, i) =>
      '<span class="opt-chip"><span>'+o.replace(/[<>&]/g,"")+'</span>' +
      (options.length > 2 ? '<button data-i="'+i+'">×</button>' : '') + '</span>'
    ).join("");
    optList.querySelectorAll("button").forEach(b => b.onclick = () => { options.splice(Number(b.dataset.i), 1); renderWheel(); });
  }

  function spinWheel(){
    if (spinning || options.length < 2) return;
    spinning = true;
    const extra = 1440 + Math.random() * 720;
    wheelDeg += extra;
    wheelSvg.style.transform = "rotate(" + wheelDeg + "deg)";
    winnerEl.textContent = "Spinning...";
    setTimeout(() => {
      const n = options.length;
      const norm = ((360 - (wheelDeg % 360)) + 360) % 360;
      const idx = Math.floor(norm / (360 / n)) % n;
      winnerEl.textContent = "Winner: " + options[idx];
      spinning = false;
    }, 3150);
  }

  document.getElementById("spinBtn").onclick = spinWheel;
  function addOpt(){
    const v = optInput.value.trim();
    if (!v || options.length >= 12) return;
    options.push(v); optInput.value = ""; renderWheel();
  }
  document.getElementById("addOptBtn").onclick = addOpt;
  optInput.onkeydown = e => { if (e.key === "Enter") addOpt(); };

  renderWheel();
  const initMode = String(cfg.mode || "").toLowerCase() === "wheel" || (Array.isArray(cfg.options) && cfg.options.length >= 2 && String(cfg.mode||"").toLowerCase() !== "coin") ? "wheel" : "coin";
  setTab(initMode);
  if (cfg.auto_spin){
    setTimeout(() => { if (initMode === "wheel") spinWheel(); else flipCoin(); }, 180);
  }
})();
"""
    return _wrap_preset_document("Coin Flip & Spin Wheel", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 8. Unit & Currency Converter (`unit_converter`)
# ---------------------------------------------------------------------------
def _build_unit_converter(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.cats{display:flex;gap:4px;flex-wrap:wrap;}
.cats .pill{padding:4px 8px;font-size:11px;}
.conv-card{display:flex;flex-direction:column;gap:8px;padding:12px;}
.conv-row{display:flex;gap:6px;align-items:center;}
.conv-row input{flex:1;font-size:18px;font-weight:700;padding:8px 10px;}
.conv-row select{width:118px;background:rgba(0,0,0,0.45);border:1px solid var(--border);border-radius:8px;
  color:var(--text);padding:8px 6px;font-size:12px;font-weight:600;outline:none;}
.swap-wrap{display:flex;justify-content:center;}
.swap-btn{width:34px;height:34px;border-radius:50%;border:1px solid rgba(var(--accent-rgb),0.55);
  background:rgba(var(--accent-rgb),0.16);color:var(--accent);font-size:16px;font-weight:800;cursor:pointer;}
.swap-btn:hover{background:rgba(var(--accent-rgb),0.3);transform:rotate(180deg);transition:transform .22s;}
.formula-card{padding:8px 11px;font-size:11.5px;color:var(--muted);display:flex;justify-content:space-between;align-items:center;}
"""
    body = """
<div class="app">
  <div class="cats" id="catPills"></div>
  <div class="card conv-card" style="flex:1;justify-content:center;">
    <div class="muted" style="font-weight:700;">From</div>
    <div class="conv-row">
      <input class="input mono" id="valA" type="number" step="any" value="1">
      <select id="unitA"></select>
    </div>
    <div class="swap-wrap"><button class="swap-btn" id="swapBtn" title="Swap units">⇅</button></div>
    <div class="muted" style="font-weight:700;">To</div>
    <div class="conv-row">
      <input class="input mono" id="valB" type="number" step="any" value="">
      <select id="unitB"></select>
    </div>
  </div>
  <div class="card formula-card">
    <span class="mono" id="rateTxt">1 m = 3.28084 ft</span>
    <button class="btn btn-sm" id="copyBtn">Copy</button>
  </div>
</div>
"""
    js = """
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  const CATS = {
    length: { label:"Length", units:{ m:["Meters",1], km:["Kilometers",1000], cm:["Centimeters",0.01], mm:["Millimeters",0.001], mi:["Miles",1609.344], yd:["Yards",0.9144], ft:["Feet",0.3048], in:["Inches",0.0254] }, def:["km","mi"] },
    weight: { label:"Weight", units:{ kg:["Kilograms",1], g:["Grams",0.001], mg:["Milligrams",1e-6], lb:["Pounds",0.45359237], oz:["Ounces",0.028349523], t:["Tonnes",1000] }, def:["kg","lb"] },
    temp:   { label:"Temp", units:{ C:["Celsius °C",1], F:["Fahrenheit °F",1], K:["Kelvin K",1] }, def:["C","F"] },
    speed:  { label:"Speed", units:{ kmh:["km/h",1/3.6], ms:["m/s",1], mph:["mph",0.44704], kn:["Knots",0.514444] }, def:["kmh","mph"] },
    volume: { label:"Volume", units:{ L:["Liters",1], mL:["Milliliters",0.001], gal:["US Gallons",3.78541178], qt:["Quarts",0.9463529], cup:["Cups",0.236588], floz:["fl oz",0.0295735] }, def:["L","gal"] },
    data:   { label:"Data", units:{ B:["Bytes",1], KB:["KB",1024], MB:["MB",1048576], GB:["GB",1073741824], TB:["TB",1099511627776] }, def:["GB","MB"] },
    currency:{ label:"Currency", units:{ EUR:["EUR €",1], USD:["USD $",0.92], GBP:["GBP £",1.17], JPY:["JPY ¥",0.0061], CHF:["CHF Fr",1.04] }, def:["EUR","USD"] }
  };

  let activeCat = CATS[String(cfg.category||"").toLowerCase()] ? String(cfg.category).toLowerCase() : "length";
  const catPills = document.getElementById("catPills");
  const valA = document.getElementById("valA"), valB = document.getElementById("valB");
  const unitA = document.getElementById("unitA"), unitB = document.getElementById("unitB");
  const rateTxt = document.getElementById("rateTxt"), copyBtn = document.getElementById("copyBtn");

  function conv(v, fromU, toU, catKey){
    if (!Number.isFinite(v)) return NaN;
    if (catKey === "temp"){
      let c = v;
      if (fromU === "F") c = (v - 32) * 5 / 9;
      else if (fromU === "K") c = v - 273.15;
      if (toU === "F") return c * 9 / 5 + 32;
      if (toU === "K") return c + 273.15;
      return c;
    }
    const u = CATS[catKey].units;
    return v * u[fromU][1] / u[toU][1];
  }

  function fmt(n){
    if (!Number.isFinite(n)) return "";
    return String(Math.round(n * 1e6) / 1e6);
  }

  function refreshRate(){
    const one = conv(1, unitA.value, unitB.value, activeCat);
    const note = activeCat === "currency" ? " (indicative)" : "";
    rateTxt.textContent = "1 " + unitA.value + " = " + fmt(one) + " " + unitB.value + note;
  }

  function updateFromA(){
    valB.value = fmt(conv(parseFloat(valA.value), unitA.value, unitB.value, activeCat));
    refreshRate();
  }
  function updateFromB(){
    valA.value = fmt(conv(parseFloat(valB.value), unitB.value, unitA.value, activeCat));
    refreshRate();
  }

  function populateUnits(pickFrom, pickTo){
    const c = CATS[activeCat];
    const opts = Object.entries(c.units).map(([k, v]) => '<option value="'+k+'">'+v[0]+'</option>').join("");
    unitA.innerHTML = opts; unitB.innerHTML = opts;
    const findKey = raw => {
      if (!raw) return null;
      const low = String(raw).trim().toLowerCase();
      return Object.keys(c.units).find(k => k.toLowerCase() === low) || null;
    };
    unitA.value = findKey(pickFrom) || c.def[0];
    unitB.value = findKey(pickTo) || c.def[1];
    updateFromA();
  }

  function renderCats(){
    catPills.innerHTML = Object.entries(CATS).map(([k, c]) =>
      '<button class="pill' + (k===activeCat?' active':'') + '" data-k="'+k+'">'+c.label+'</button>'
    ).join("");
    catPills.querySelectorAll("button").forEach(b => b.onclick = () => {
      activeCat = b.dataset.k;
      renderCats();
      populateUnits(null, null);
    });
  }

  valA.oninput = updateFromA;
  valB.oninput = updateFromB;
  unitA.onchange = updateFromA;
  unitB.onchange = updateFromA;
  document.getElementById("swapBtn").onclick = () => {
    const tmpU = unitA.value; unitA.value = unitB.value; unitB.value = tmpU;
    updateFromA();
  };
  copyBtn.onclick = () => {
    const txt = valA.value + " " + unitA.value + " = " + valB.value + " " + unitB.value;
    if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(txt).catch(()=>{});
    copyBtn.textContent = "Copied!";
    setTimeout(() => copyBtn.textContent = "Copy", 1200);
  };

  if (cfg.value != null && !isNaN(Number(cfg.value))) valA.value = String(cfg.value);
  renderCats();
  populateUnits(cfg.from, cfg.to);
})();
"""
    return _wrap_preset_document("Unit & Currency Converter", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 9. Musician's BPM Metronome (`metronome`)
# ---------------------------------------------------------------------------
def _build_metronome(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.bpm-card{display:flex;flex-direction:column;align-items:center;gap:6px;padding:14px 12px;}
.bpm-val{font-size:48px;font-weight:800;line-height:1;color:var(--accent);text-shadow:0 0 20px rgba(var(--accent-rgb),0.3);}
.beat-dots{display:flex;gap:10px;justify-content:center;padding:8px 0;min-height:38px;align-items:center;}
.b-dot{width:18px;height:18px;border-radius:50%;border:2px solid rgba(255,255,255,0.22);background:rgba(255,255,255,0.06);
  cursor:pointer;transition:transform .08s,background .08s,box-shadow .08s;}
.b-dot.accented{border-color:var(--accent);}
.b-dot.hit{transform:scale(1.36);background:var(--accent);border-color:#fff;box-shadow:0 0 18px rgba(var(--accent-rgb),0.85);}
.slider{width:100%;accent-color:var(--accent);cursor:pointer;height:6px;}
"""
    body = """
<div class="app">
  <div class="card bpm-card">
    <div class="muted" id="tempoName" style="letter-spacing:0.1em;text-transform:uppercase;font-weight:700;">Moderato</div>
    <div class="bpm-val mono" id="bpmVal">120</div>
    <div class="muted">BPM</div>
    <div class="beat-dots" id="beatDots"></div>
  </div>
  <div class="card" style="display:flex;flex-direction:column;gap:8px;">
    <input class="slider" id="bpmSlider" type="range" min="40" max="240" value="120">
    <div class="row-between">
      <button class="btn btn-sm" data-d="-5">−5</button>
      <button class="btn btn-sm" data-d="-1">−1</button>
      <button class="btn btn-sm" id="tapBtn" style="flex:1;">Tap Tempo</button>
      <button class="btn btn-sm" data-d="1">+1</button>
      <button class="btn btn-sm" data-d="5">+5</button>
    </div>
  </div>
  <div class="row wrap" id="sigRow" style="justify-content:center;">
    <button class="pill" data-b="2">2/4</button>
    <button class="pill" data-b="3">3/4</button>
    <button class="pill active" data-b="4">4/4</button>
    <button class="pill" data-b="5">5/4</button>
    <button class="pill" data-b="6">6/8</button>
  </div>
  <button class="btn btn-primary" id="playBtn" style="padding:11px;">Start Metronome</button>
</div>
"""
    js = """
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  let bpm = Math.max(40, Math.min(240, parseInt(cfg.bpm || 120, 10) || 120));
  let beats = [2,3,4,5,6].includes(parseInt(cfg.beats || 4, 10)) ? parseInt(cfg.beats || 4, 10) : 4;
  let accents = [];
  let running = false, audioCtx = null, nextTime = 0, curBeat = 0, schedTimer = null;
  const taps = [];

  const bpmVal = document.getElementById("bpmVal");
  const bpmSlider = document.getElementById("bpmSlider");
  const tempoName = document.getElementById("tempoName");
  const beatDots = document.getElementById("beatDots");
  const playBtn = document.getElementById("playBtn");

  function tempoLabel(b){
    if (b < 60) return "Largo";
    if (b < 76) return "Adagio";
    if (b < 108) return "Andante";
    if (b < 120) return "Moderato";
    if (b < 156) return "Allegro";
    if (b < 176) return "Vivace";
    return "Presto";
  }

  function initAccents(){
    accents = Array.from({length: beats}, (_, i) => i === 0);
    renderDots(-1);
    document.querySelectorAll("#sigRow .pill").forEach(p => p.classList.toggle("active", Number(p.dataset.b) === beats));
  }

  function renderDots(activeIdx){
    beatDots.innerHTML = accents.map((acc, i) =>
      '<div class="b-dot' + (acc ? ' accented' : '') + (i === activeIdx ? ' hit' : '') + '" data-i="'+i+'" title="Toggle accent"></div>'
    ).join("");
    beatDots.querySelectorAll(".b-dot").forEach(d => d.onclick = () => {
      const idx = Number(d.dataset.i);
      accents[idx] = !accents[idx];
      renderDots(activeIdx);
    });
  }

  function setBpm(v){
    bpm = Math.max(40, Math.min(240, Math.round(v)));
    bpmVal.textContent = String(bpm);
    bpmSlider.value = String(bpm);
    tempoName.textContent = tempoLabel(bpm);
  }

  function scheduleClick(beatIdx, time){
    try {
      const osc = audioCtx.createOscillator();
      const gain = audioCtx.createGain();
      const isAcc = Boolean(accents[beatIdx]);
      osc.type = "triangle";
      osc.frequency.setValueAtTime(isAcc ? 1280 : 860, time);
      osc.frequency.exponentialRampToValueAtTime(isAcc ? 620 : 420, time + 0.035);
      gain.gain.setValueAtTime(isAcc ? 0.36 : 0.2, time);
      gain.gain.exponentialRampToValueAtTime(0.001, time + 0.055);
      osc.connect(gain); gain.connect(audioCtx.destination);
      osc.start(time); osc.stop(time + 0.06);
    } catch(_e){}
    const delayMs = Math.max(0, (time - audioCtx.currentTime) * 1000);
    setTimeout(() => { if (running) renderDots(beatIdx); }, delayMs);
  }

  function scheduler(){
    if (!running || !audioCtx) return;
    while (nextTime < audioCtx.currentTime + 0.12){
      scheduleClick(curBeat, nextTime);
      nextTime += 60.0 / bpm;
      curBeat = (curBeat + 1) % beats;
    }
    schedTimer = setTimeout(scheduler, 25);
  }

  function toggle(){
    if (!running){
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!audioCtx && AC) audioCtx = new AC();
      if (audioCtx && audioCtx.state === "suspended") audioCtx.resume().catch(()=>{});
      running = true; curBeat = 0;
      nextTime = audioCtx ? audioCtx.currentTime + 0.04 : 0;
      playBtn.textContent = "Stop Metronome";
      if (audioCtx) scheduler();
    } else {
      running = false;
      clearTimeout(schedTimer);
      playBtn.textContent = "Start Metronome";
      renderDots(-1);
    }
  }

  bpmSlider.oninput = e => setBpm(Number(e.target.value));
  document.querySelectorAll("[data-d]").forEach(b => b.onclick = () => setBpm(bpm + Number(b.dataset.d)));
  document.querySelectorAll("#sigRow .pill").forEach(p => p.onclick = () => { beats = Number(p.dataset.b); curBeat = 0; initAccents(); });
  document.getElementById("tapBtn").onclick = () => {
    const now = performance.now();
    if (taps.length && now - taps[taps.length - 1] > 2200) taps.length = 0;
    taps.push(now);
    if (taps.length > 6) taps.shift();
    if (taps.length >= 2){
      let sum = 0;
      for (let i = 1; i < taps.length; i++) sum += taps[i] - taps[i-1];
      setBpm(60000 / (sum / (taps.length - 1)));
    }
  };
  playBtn.onclick = toggle;

  setBpm(bpm);
  initAccents();
  if (cfg.auto_start) toggle();
})();
"""
    return _wrap_preset_document("BPM Metronome", css, body, js, config, accent_hex)


# ---------------------------------------------------------------------------
# 10. Floating Interactive Checklist & Scratchpad (`notepad`)
# ---------------------------------------------------------------------------
def _build_notepad(config: dict[str, Any] | None, accent_hex: str) -> str:
    css = """
.pane{flex:1;min-height:0;display:flex;flex-direction:column;gap:8px;}
.prog-bar{height:6px;border-radius:99px;background:rgba(255,255,255,0.08);overflow:hidden;}
.prog-fill{height:100%;background:linear-gradient(90deg,var(--accent),#34d399);transition:width .2s ease;width:0%;}
.todo-list{flex:1;min-height:0;display:flex;flex-direction:column;gap:5px;}
.todo-item{display:flex;align-items:center;gap:8px;padding:7px 9px;border-radius:9px;
  background:rgba(255,255,255,0.04);border:1px solid var(--border);transition:opacity .15s;}
.todo-item.done{opacity:.58;}
.todo-item.done .todo-txt{text-decoration:line-through;color:var(--muted);}
.chk{width:17px;height:17px;border-radius:5px;border:1.5px solid var(--accent);background:transparent;
  display:inline-flex;align-items:center;justify-content:center;cursor:pointer;color:#090b10;font-weight:900;font-size:11px;flex-shrink:0;}
.todo-item.done .chk{background:var(--accent);}
.todo-txt{flex:1;font-size:12.5px;user-select:text;word-break:break-word;}
.del-x{background:none;border:none;color:var(--muted);cursor:pointer;font-size:14px;padding:0 4px;}
.del-x:hover{color:#f87171;}
.pad{flex:1;width:100%;resize:none;background:rgba(0,0,0,0.3);border:1px solid var(--border);border-radius:10px;
  color:var(--text);padding:10px;font-family:"Segoe UI Variable","Segoe UI",sans-serif;font-size:13px;line-height:1.5;outline:none;user-select:text;}
.pad:focus{border-color:var(--accent);}
"""
    body = """
<div class="app">
  <div class="row-between">
    <div class="tabs" style="flex:1;">
      <button class="tab active" id="tabCheck">Checklist</button>
      <button class="tab" id="tabNotes">Notes</button>
    </div>
    <button class="btn btn-sm" id="copyAllBtn">Copy All</button>
  </div>
  <div class="pane" id="paneCheck">
    <div class="row-between">
      <span class="muted mono" id="progTxt">0 / 0 done</span>
      <button class="btn btn-sm" id="clearDoneBtn" style="padding:3px 8px;font-size:11px;">Clear Done</button>
    </div>
    <div class="prog-bar"><div class="prog-fill" id="progFill"></div></div>
    <div class="row">
      <input class="input" id="todoIn" placeholder="Add task..." style="flex:1;">
      <button class="btn btn-sm btn-primary" id="addTodoBtn">Add</button>
    </div>
    <div class="todo-list scroll" id="todoList"></div>
  </div>
  <div class="pane" id="paneNotes" style="display:none;">
    <textarea class="pad scroll" id="notesArea" placeholder="Jot down quick notes, snippets, or ideas..."></textarea>
    <div class="row-between">
      <span class="muted mono" id="wordCount">0 words · 0 chars</span>
      <button class="btn btn-sm" id="clearNotesBtn">Clear</button>
    </div>
  </div>
</div>
"""
    js = r"""
(function(){
  const cfg = window.__JARVIS_CONFIG__ || {};
  const tabCheck = document.getElementById("tabCheck"), tabNotes = document.getElementById("tabNotes");
  const paneCheck = document.getElementById("paneCheck"), paneNotes = document.getElementById("paneNotes");
  const todoList = document.getElementById("todoList"), todoIn = document.getElementById("todoIn");
  const progTxt = document.getElementById("progTxt"), progFill = document.getElementById("progFill");
  const notesArea = document.getElementById("notesArea"), wordCount = document.getElementById("wordCount");
  const copyAllBtn = document.getElementById("copyAllBtn");

  let mode = String(cfg.mode || "").toLowerCase() === "notes" || (cfg.text && !cfg.items) ? "notes" : "checklist";
  let items = [];
  if (Array.isArray(cfg.items) && cfg.items.length){
    items = cfg.items.slice(0, 60).map((it, i) => {
      if (typeof it === "string") return { id: i+1, text: it, done: false };
      if (it && typeof it === "object") return { id: i+1, text: String(it.text || ""), done: Boolean(it.done) };
      return null;
    }).filter(x => x && x.text);
  }
  let nextId = items.length + 1;
  if (cfg.text) notesArea.value = String(cfg.text);

  function setMode(m){
    mode = m;
    const isN = m === "notes";
    tabCheck.classList.toggle("active", !isN); tabNotes.classList.toggle("active", isN);
    paneCheck.style.display = isN ? "none" : "flex"; paneNotes.style.display = isN ? "flex" : "none";
  }

  function renderTodos(){
    const done = items.filter(x => x.done).length;
    progTxt.textContent = done + " / " + items.length + " done";
    progFill.style.width = (items.length ? Math.round((done / items.length) * 100) : 0) + "%";
    if (!items.length){
      todoList.innerHTML = '<div class="muted" style="text-align:center;padding:24px 0;">Add your first checklist item above</div>';
      return;
    }
    todoList.innerHTML = items.map(it =>
      '<div class="todo-item' + (it.done ? ' done' : '') + '" data-id="'+it.id+'">' +
        '<button class="chk">' + (it.done ? '✓' : '') + '</button>' +
        '<span class="todo-txt">' + it.text.replace(/</g,"&lt;").replace(/>/g,"&gt;") + '</span>' +
        '<button class="del-x">×</button>' +
      '</div>'
    ).join("");
    todoList.querySelectorAll(".todo-item").forEach(row => {
      const id = Number(row.dataset.id);
      row.querySelector(".chk").onclick = () => { const x = items.find(i => i.id === id); if (x){ x.done = !x.done; renderTodos(); } };
      row.querySelector(".del-x").onclick = () => { items = items.filter(i => i.id !== id); renderTodos(); };
    });
  }

  function addTodo(){
    const txt = todoIn.value.trim();
    if (!txt) return;
    items.push({ id: nextId++, text: txt, done: false });
    todoIn.value = "";
    renderTodos();
  }

  function updateWords(){
    const t = notesArea.value;
    const words = t.trim() ? t.trim().split(/\s+/).length : 0;
    wordCount.textContent = words + " words · " + t.length + " chars";
  }

  tabCheck.onclick = () => setMode("checklist");
  tabNotes.onclick = () => setMode("notes");
  document.getElementById("addTodoBtn").onclick = addTodo;
  todoIn.onkeydown = e => { if (e.key === "Enter") addTodo(); };
  document.getElementById("clearDoneBtn").onclick = () => { items = items.filter(x => !x.done); renderTodos(); };
  notesArea.oninput = updateWords;
  document.getElementById("clearNotesBtn").onclick = () => { notesArea.value = ""; updateWords(); };

  copyAllBtn.onclick = () => {
    const text = mode === "notes"
      ? notesArea.value
      : items.map(it => (it.done ? "[x] " : "[ ] ") + it.text).join("\n");
    if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(text).catch(()=>{});
    copyAllBtn.textContent = "Copied!";
    setTimeout(() => copyAllBtn.textContent = "Copy All", 1200);
  };

  setMode(mode);
  renderTodos();
  updateWords();
})();
"""
    return _wrap_preset_document("Checklist & Scratchpad", css, body, js, config, accent_hex)


_PRESET_BUILDERS = {
    "dice": _build_dice,
    "stopwatch": _build_stopwatch,
    "timer": _build_timer,
    "pomodoro": _build_pomodoro,
    "calculator": _build_calculator,
    "counter": _build_counter,
    "coin_flip": _build_coin_flip,
    "unit_converter": _build_unit_converter,
    "metronome": _build_metronome,
    "notepad": _build_notepad,
}


def render_preset_html(
    preset_key: str,
    config: dict[str, Any] | None = None,
    accent_hex: str = "#F0B44C",
) -> str:
    """
    Renders a complete, self-contained, CSP-sandboxed offline HTML5/CSS3/JS mini-app
    for the requested built-in preset key (or alias). Raises ValueError for unknown presets.
    """
    resolved = resolve_preset_key(preset_key)
    if resolved is None or resolved not in _PRESET_BUILDERS:
        raise ValueError(
            f"Unknown web app preset '{preset_key}'. Valid presets: {', '.join(VALID_WEB_APP_PRESETS)}."
        )
    builder = _PRESET_BUILDERS[resolved]
    return builder(config if isinstance(config, dict) else {}, accent_hex)
