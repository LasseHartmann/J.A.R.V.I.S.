package com.jarvis.assistant.assist

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Metadata for a built-in J.A.R.V.I.S. Floating Interactive Web App preset (v6.1.0).
 */
data class WebAppPresetSpec(
    val id: String,
    val title: String,
    val icon: String,
    val defaultWidthDp: Int,
    val defaultHeightDp: Int,
    val summary: String,
    val aliases: List<String> = emptyList()
)

/**
 * Pure-JVM offline HTML sanitizer and strict CSP wrapper for Floating Interactive Web App Windows.
 *
 * Security guarantees:
 * - Strict offline Content-Security-Policy (zero remote fetches, zero XHR/fetch/WebSocket/CDN)
 * - Strips `<iframe|object|embed|base>` and `<meta http-equiv="refresh">` (plus existing CSP meta tags)
 * - Safely injects `window.__JARVIS_CONFIG__` with script-breakout escaping
 * - Enforces a hard 128 KB UTF-8 cap on the wrapped document
 */
object WebAppHtmlSanitizer {

    const val STRICT_WEB_APP_CSP =
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:; media-src data: blob:"

    const val MAX_HTML_BYTES = 128 * 1024 // 128 KB UTF-8 hard cap

    private val IFRAME_BLOCK_REGEX = Regex("""<iframe\b[^>]*>[\s\S]*?</iframe\s*>""", RegexOption.IGNORE_CASE)
    private val IFRAME_OPEN_REGEX = Regex("""</?iframe\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val OBJECT_BLOCK_REGEX = Regex("""<object\b[^>]*>[\s\S]*?</object\s*>""", RegexOption.IGNORE_CASE)
    private val OBJECT_OPEN_REGEX = Regex("""</?object\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val EMBED_REGEX = Regex("""</?embed\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val BASE_REGEX = Regex("""<base\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val META_REFRESH_REGEX =
        Regex("""<meta\b[^>]*http-equiv\s*=\s*["']?\s*refresh\s*["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val EXISTING_CSP_REGEX =
        Regex("""<meta\b[^>]*http-equiv\s*=\s*["']?\s*Content-Security-Policy\s*["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val HEAD_OPEN_REGEX = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_REGEX = Regex("""<html\b[^>]*>""", RegexOption.IGNORE_CASE)

    fun sanitizeRawHtml(rawHtml: String): String {
        var cleaned = VisualOverlayHtmlBuilder.stripMarkdownFences(rawHtml).trim()
        cleaned = IFRAME_BLOCK_REGEX.replace(cleaned, "")
        cleaned = IFRAME_OPEN_REGEX.replace(cleaned, "")
        cleaned = OBJECT_BLOCK_REGEX.replace(cleaned, "")
        cleaned = OBJECT_OPEN_REGEX.replace(cleaned, "")
        cleaned = EMBED_REGEX.replace(cleaned, "")
        cleaned = BASE_REGEX.replace(cleaned, "")
        cleaned = META_REFRESH_REGEX.replace(cleaned, "")
        cleaned = EXISTING_CSP_REGEX.replace(cleaned, "")
        return cleaned.trim()
    }

    fun normalizeConfigJson(rawConfigJson: String?): String {
        val trimmed = VisualOverlayHtmlBuilder.stripMarkdownFences(rawConfigJson.orEmpty()).trim()
        if (trimmed.isEmpty()) return "{}"
        val parsedObj = runCatching { JSONObject(trimmed) }.getOrNull()
        if (parsedObj != null) return parsedObj.toString()
        val parsedArr = runCatching { JSONArray(trimmed) }.getOrNull()
        if (parsedArr != null) return JSONObject().put("items", parsedArr).toString()
        return "{}"
    }

    fun escapeJsonForInlineScript(json: String): String =
        json.replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    fun truncateUtf8Bytes(input: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val bytes = input.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return input
        var cut = maxBytes
        // Back up past any UTF-8 continuation bytes (10xxxxxx)
        while (cut > 0 && (bytes[cut].toInt() and 0xC0) == 0x80) {
            cut--
        }
        return String(bytes, 0, cut, Charsets.UTF_8)
    }

    /**
     * Sanitizes [rawHtml], injects strict offline CSP, theme CSS custom properties, and
     * `window.__JARVIS_CONFIG__`, and enforces the 128 KB UTF-8 hard size cap.
     */
    fun wrapWebAppHtml(
        rawHtml: String,
        accentHex: String = "#F0B44C",
        configJson: String? = null
    ): String {
        val sanitized = sanitizeRawHtml(rawHtml)
        val safeConfig = escapeJsonForInlineScript(normalizeConfigJson(configJson))
        val parsedArgb = VisualOverlayColors.parseHexColorArgb(accentHex) ?: 0xFFF0B44C.toInt()
        val safeAccent = VisualOverlayColors.toHexRgb(parsedArgb)
        val r = (parsedArgb shr 16) and 0xFF
        val g = (parsedArgb shr 8) and 0xFF
        val b = parsedArgb and 0xFF

        val headInjection = """
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
            <meta http-equiv="Content-Security-Policy" content="$STRICT_WEB_APP_CSP">
            <style>
            :root {
              --accent: $safeAccent;
              --accent-rgb: $r, $g, $b;
              --accent-soft: rgba($r, $g, $b, 0.16);
              --accent-glow: rgba($r, $g, $b, 0.36);
              --bg: #080B12;
              --surface: rgba(15, 21, 32, 0.84);
              --surface-2: rgba(24, 32, 48, 0.78);
              --text: #F4F7FB;
              --muted: #94A3B8;
              --border: rgba($r, $g, $b, 0.30);
              --danger: #F87171;
              --ok: #34D399;
            }
            * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
            html, body {
              margin: 0;
              padding: 0;
              width: 100%;
              min-height: 100%;
              background: transparent;
              color: var(--text);
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
              font-size: 13px;
              line-height: 1.4;
              -webkit-font-smoothing: antialiased;
              overflow-x: hidden;
            }
            button, input, select, textarea { font-family: inherit; color: inherit; }
            </style>
            <script>window.__JARVIS_CONFIG__ = $safeConfig;</script>
        """.trimIndent()

        val overheadReserve = headInjection.toByteArray(Charsets.UTF_8).size + 256
        val bodyBudget = (MAX_HTML_BYTES - overheadReserve).coerceAtLeast(1024)
        val cappedBody = truncateUtf8Bytes(sanitized, bodyBudget)

        val headMatch = HEAD_OPEN_REGEX.find(cappedBody)
        val wrapped = if (headMatch != null) {
            val idx = headMatch.range.last + 1
            cappedBody.substring(0, idx) + "\n" + headInjection + "\n" + cappedBody.substring(idx)
        } else {
            val htmlMatch = HTML_OPEN_REGEX.find(cappedBody)
            if (htmlMatch != null) {
                val idx = htmlMatch.range.last + 1
                cappedBody.substring(0, idx) + "\n<head>\n$headInjection\n</head>\n" + cappedBody.substring(idx)
            } else {
                "<!DOCTYPE html>\n<html>\n<head>\n$headInjection\n</head>\n<body>\n$cappedBody\n</body>\n</html>"
            }
        }

        return if (wrapped.toByteArray(Charsets.UTF_8).size <= MAX_HTML_BYTES) {
            wrapped
        } else {
            truncateUtf8Bytes(wrapped, MAX_HTML_BYTES)
        }
    }
}

/**
 * Pure-JVM catalog of 10 handcrafted, tactile, Stark dark-glass interactive HTML5/CSS3/JS mini-apps
 * for J.A.R.V.I.S. v6.1.0 Floating Web App Windows.
 */
object WebAppPresets {

    val ALL_PRESETS: List<WebAppPresetSpec> = listOf(
        WebAppPresetSpec(
            id = "dice",
            title = "Polyhedral Dice",
            icon = "🎲",
            defaultWidthDp = 310,
            defaultHeightDp = 420,
            summary = "D4-D100 polyhedral dice roller with qty 1..12, modifier, D20 Adv/Dis, animated SVG dice, Nat 20/1 glow & NdX+M",
            aliases = listOf("dice", "dice_roller", "d20", "d6", "roll", "rpg_dice", "rpg", "wuerfel", "würfel", "würfeln")
        ),
        WebAppPresetSpec(
            id = "stopwatch",
            title = "Stopwatch",
            icon = "⏱",
            defaultWidthDp = 290,
            defaultHeightDp = 360,
            summary = "High-precision performance.now() stopwatch (MM:SS.cc) with Start/Pause/Lap/Reset, split deltas & fastest/slowest highlights",
            aliases = listOf("stopwatch", "chrono", "chronograph", "lap_timer", "stoppuhr")
        ),
        WebAppPresetSpec(
            id = "timer",
            title = "Countdown Timer",
            icon = "⏳",
            defaultWidthDp = 300,
            defaultHeightDp = 390,
            summary = "SVG progress-ring countdown timer with 1/3/5/10/15/25m presets, custom H/M/S, +1m & Stark Web Audio chime",
            aliases = listOf("timer", "countdown", "kitchen_timer", "egg_timer", "eieruhr")
        ),
        WebAppPresetSpec(
            id = "pomodoro",
            title = "Pomodoro Focus",
            icon = "🍅",
            defaultWidthDp = 300,
            defaultHeightDp = 380,
            summary = "Focus (25m) / Short Break (5m) / Long Break (15m) Pomodoro timer with SVG ring, session dots & Web Audio chime",
            aliases = listOf("pomodoro", "focus", "focus_timer", "study_timer", "pomo", "fokus")
        ),
        WebAppPresetSpec(
            id = "calculator",
            title = "Stark Calculator",
            icon = "🧮",
            defaultWidthDp = 300,
            defaultHeightDp = 430,
            summary = "Scientific & standard Stark calculator (+ - × ÷ % ^ √ π sin cos tan log) with expression preview & history tape",
            aliases = listOf("calculator", "calc", "scientific_calculator", "math", "rechner", "taschenrechner")
        ),
        WebAppPresetSpec(
            id = "counter",
            title = "Tally & Scoreboard",
            icon = "🔢",
            defaultWidthDp = 300,
            defaultHeightDp = 390,
            summary = "Multi-tally counter & player scoreboard with +1/-1/+5/Reset, add & remove counters",
            aliases = listOf("counter", "tally", "scoreboard", "score", "points", "zaehler", "zähler", "punktestand")
        ),
        WebAppPresetSpec(
            id = "coin_flip",
            title = "Coin & Spin Wheel",
            icon = "🪙",
            defaultWidthDp = 310,
            defaultHeightDp = 420,
            summary = "3D spinning Heads/Tails coin flip with stats AND animated SVG decision spin wheel with editable options",
            aliases = listOf("coin_flip", "coin", "flip", "wheel", "spin_wheel", "spinner", "decision", "roulette", "muenze", "münze", "gluecksrad", "glücksrad")
        ),
        WebAppPresetSpec(
            id = "unit_converter",
            title = "Unit Converter",
            icon = "⇄",
            defaultWidthDp = 310,
            defaultHeightDp = 390,
            summary = "Two-way Length, Weight, Temp, Speed, Volume, Data & Currency (EUR/USD/GBP/JPY/CHF) converter with Swap",
            aliases = listOf("unit_converter", "converter", "units", "currency", "convert", "umrechner", "einheiten", "waehrung", "währung")
        ),
        WebAppPresetSpec(
            id = "metronome",
            title = "BPM Metronome",
            icon = "🎵",
            defaultWidthDp = 290,
            defaultHeightDp = 380,
            summary = "40-240 BPM metronome with Tap Tempo, 2/4-6/8 time signatures, pulsing beat dots & Web Audio accent clicks",
            aliases = listOf("metronome", "bpm", "tempo", "tap_tempo", "beat", "metronom")
        ),
        WebAppPresetSpec(
            id = "notepad",
            title = "Checklist & Notes",
            icon = "📝",
            defaultWidthDp = 310,
            defaultHeightDp = 410,
            summary = "Interactive To-Do checklist with progress bar & Scratchpad notes toggle",
            aliases = listOf("notepad", "notes", "todo", "checklist", "scratchpad", "list", "notizen", "notizblock", "aufgaben", "checkliste")
        )
    )

    val PRESET_IDS: List<String> = ALL_PRESETS.map { it.id }

    private val PRESET_BY_ID: Map<String, WebAppPresetSpec> = ALL_PRESETS.associateBy { it.id }

    private val ALIAS_TO_SPEC: Map<String, WebAppPresetSpec> = buildMap {
        for (spec in ALL_PRESETS) {
            put(spec.id, spec)
            for (alias in spec.aliases) {
                put(normalizeKey(alias), spec)
            }
        }
    }

    private fun normalizeKey(raw: String): String =
        raw.trim().lowercase(Locale.US)
            .replace('-', '_')
            .replace(' ', '_')

    fun resolvePreset(raw: String?): WebAppPresetSpec? {
        val key = normalizeKey(raw.orEmpty())
        if (key.isEmpty()) return null
        ALIAS_TO_SPEC[key]?.let { return it }
        // Token-boundary fallback (e.g. "pomodoro timer" or "my spin wheel") without false substring hits like "totally" -> "tally"
        val tokens = key.split('_').filter { it.isNotEmpty() }.toSet()
        return ALL_PRESETS.firstOrNull { spec ->
            spec.id in tokens || spec.aliases.any { alias ->
                val normAlias = normalizeKey(alias)
                normAlias in tokens || (normAlias.contains('_') && key.contains(normAlias))
            }
        }
    }

    fun nextPresetId(currentId: String?): String {
        val idx = PRESET_IDS.indexOf(currentId?.trim()?.lowercase(Locale.US))
        return if (idx < 0) PRESET_IDS.first() else PRESET_IDS[(idx + 1) % PRESET_IDS.size]
    }

    fun getRawPresetHtml(presetId: String): String? {
        val spec = resolvePreset(presetId) ?: return null
        return when (spec.id) {
            "dice" -> DICE_HTML
            "stopwatch" -> STOPWATCH_HTML
            "timer" -> TIMER_HTML
            "pomodoro" -> POMODORO_HTML
            "calculator" -> CALCULATOR_HTML
            "counter" -> COUNTER_HTML
            "coin_flip" -> COIN_FLIP_HTML
            "unit_converter" -> UNIT_CONVERTER_HTML
            "metronome" -> METRONOME_HTML
            "notepad" -> NOTEPAD_HTML
            else -> null
        }
    }

    fun renderPresetHtml(
        presetId: String,
        accentHex: String = "#F0B44C",
        configJson: String? = null
    ): Pair<WebAppPresetSpec, String>? {
        val spec = resolvePreset(presetId) ?: return null
        val raw = getRawPresetHtml(spec.id) ?: return null
        return spec to WebAppHtmlSanitizer.wrapWebAppHtml(raw, accentHex = accentHex, configJson = configJson)
    }

    // =========================================================================
    // 1. DICE — Polyhedral Dice Roller (D4..D100, qty, modifier, Adv/Dis, NdX+M)
    // =========================================================================
    private val DICE_HTML = """
<style>
.wrap{padding:10px;display:flex;flex-direction:column;gap:8px;min-height:100vh}
.row{display:flex;gap:6px;flex-wrap:wrap;align-items:center}
.chip{background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:5px 8px;font-size:11px;font-weight:700;cursor:pointer;transition:.14s}
.chip.on{background:var(--accent);color:#080B12;border-color:var(--accent)}
.stage{background:var(--surface);border:1px solid var(--border);border-radius:12px;padding:10px;text-align:center;min-height:104px;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:6px;transition:.2s}
.stage.nat20{border-color:#FACC15;box-shadow:0 0 18px rgba(250,204,21,.45)}
.stage.nat1{border-color:#F87171;box-shadow:0 0 18px rgba(248,113,113,.45)}
.dice-grid{display:flex;flex-wrap:wrap;gap:6px;justify-content:center}
.die{width:42px;height:42px;position:relative;display:flex;align-items:center;justify-content:center;font-weight:800;font-size:14px}
.die svg{position:absolute;inset:0;width:100%;height:100%}
.die span{position:relative;z-index:1}
.die.roll{animation:spin .32s ease-out}
@keyframes spin{0%{transform:scale(.7) rotate(-140deg);opacity:.4}100%{transform:scale(1) rotate(0);opacity:1}}
.total{font-size:26px;font-weight:800;letter-spacing:.02em;color:var(--accent)}
.sub{font-size:11px;color:var(--muted)}
.ctrl{display:flex;align-items:center;justify-content:space-between;background:var(--surface);border:1px solid rgba(255,255,255,.08);border-radius:9px;padding:5px 8px;gap:6px}
.step{width:26px;height:26px;border-radius:7px;border:1px solid var(--border);background:var(--surface-2);font-weight:800;cursor:pointer}
.btn-roll{width:100%;padding:10px;border:none;border-radius:10px;background:var(--accent);color:#080B12;font-weight:800;font-size:14px;letter-spacing:.04em;cursor:pointer}
.btn-roll:active{transform:scale(.98)}
.ndx{flex:1;min-width:90px;background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:6px 8px;font-size:12px}
.hist{max-height:76px;overflow-y:auto;display:flex;flex-direction:column;gap:4px;font-size:11px;color:var(--muted)}
.hist-item{background:rgba(255,255,255,.04);border-radius:6px;padding:4px 7px;display:flex;justify-content:space-between}
</style>
<div class="wrap">
  <div class="row" id="dieBar"></div>
  <div class="stage" id="stage">
    <div class="dice-grid" id="diceGrid"></div>
    <div class="total" id="total">—</div>
    <div class="sub" id="breakdown">Tap ROLL or enter NdX+M</div>
  </div>
  <div class="row">
    <div class="ctrl" style="flex:1">
      <span class="sub">Qty</span>
      <div class="row"><button class="step" id="qDec">-</button><b id="qVal">1</b><button class="step" id="qInc">+</button></div>
    </div>
    <div class="ctrl" style="flex:1">
      <span class="sub">Mod</span>
      <div class="row"><button class="step" id="mDec">-</button><b id="mVal">+0</b><button class="step" id="mInc">+</button></div>
    </div>
  </div>
  <div class="row" id="advRow">
    <button class="chip on" data-adv="normal">Normal</button>
    <button class="chip" data-adv="adv">Advantage</button>
    <button class="chip" data-adv="dis">Disadvantage</button>
  </div>
  <div class="row">
    <input class="ndx" id="ndxIn" placeholder="Custom e.g. 4d6+3" />
    <button class="chip" id="ndxGo">Roll Expr</button>
  </div>
  <button class="btn-roll" id="rollBtn">ROLL D20</button>
  <div class="hist" id="hist"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var DIE_TYPES = [4,6,8,10,12,20,100];
  var sides = DIE_TYPES.indexOf(Number(cfg.sides)) >= 0 ? Number(cfg.sides) : 20;
  var qty = Math.max(1, Math.min(12, Number(cfg.count) || 1));
  var mod = Math.max(-20, Math.min(20, Number(cfg.modifier) || 0));
  var adv = (cfg.advantage === true || cfg.advantage === 'adv' || cfg.advantage === 'advantage') ? 'adv' : (cfg.advantage === 'dis' || cfg.advantage === 'disadvantage' ? 'dis' : 'normal');
  var history = [];
  var dieBar = document.getElementById('dieBar');
  var stage = document.getElementById('stage');
  var diceGrid = document.getElementById('diceGrid');
  var totalEl = document.getElementById('total');
  var breakEl = document.getElementById('breakdown');
  var qVal = document.getElementById('qVal');
  var mVal = document.getElementById('mVal');
  var rollBtn = document.getElementById('rollBtn');
  var advRow = document.getElementById('advRow');
  var histEl = document.getElementById('hist');

  function svgShape(s, highlight){
    var stroke = highlight === 'nat20' ? '#FACC15' : (highlight === 'nat1' ? '#F87171' : 'var(--accent)');
    var fill = highlight === 'nat20' ? 'rgba(250,204,21,0.18)' : (highlight === 'nat1' ? 'rgba(248,113,113,0.18)' : 'var(--accent-soft)');
    var poly = s === 4 ? '<polygon points="21,3 39,36 3,36"'
      : s === 6 ? '<rect x="5" y="5" width="32" height="32" rx="6"'
      : s === 8 ? '<polygon points="21,2 39,21 21,40 3,21"'
      : s === 10 || s === 100 ? '<polygon points="21,2 38,16 32,38 10,38 4,16"'
      : '<polygon points="21,2 37,11 37,31 21,40 5,31 5,11"';
    return '<svg viewBox="0 0 42 42">' + poly + ' fill="' + fill + '" stroke="' + stroke + '" stroke-width="2.2"/></svg>';
  }

  function renderBar(){
    dieBar.innerHTML = '';
    DIE_TYPES.forEach(function(d){
      var b = document.createElement('button');
      b.className = 'chip' + (d === sides ? ' on' : '');
      b.textContent = 'D' + d;
      b.onclick = function(){ sides = d; syncUi(); };
      dieBar.appendChild(b);
    });
  }
  function syncUi(){
    renderBar();
    qVal.textContent = String(qty);
    mVal.textContent = (mod >= 0 ? '+' : '') + mod;
    advRow.style.display = sides === 20 ? 'flex' : 'none';
    var btns = advRow.querySelectorAll('button');
    for(var i=0;i<btns.length;i++){ btns[i].className = 'chip' + (btns[i].getAttribute('data-adv') === adv ? ' on' : ''); }
    var mStr = mod === 0 ? '' : (mod > 0 ? '+' + mod : String(mod));
    var aStr = (sides === 20 && adv !== 'normal') ? (' [' + adv.toUpperCase() + ']') : '';
    rollBtn.textContent = 'ROLL ' + qty + 'D' + sides + mStr + aStr;
  }
  function playClick(){
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if(!AC) return;
      var ctx = new AC(), o = ctx.createOscillator(), g = ctx.createGain();
      o.type = 'triangle'; o.frequency.setValueAtTime(520, ctx.currentTime);
      o.frequency.exponentialRampToValueAtTime(180, ctx.currentTime + 0.06);
      g.gain.setValueAtTime(0.08, ctx.currentTime); g.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + 0.065);
      o.connect(g); g.connect(ctx.destination); o.start(); o.stop(ctx.currentTime + 0.07);
    } catch(e){}
  }
  function executeRoll(n, s, m, mode){
    playClick();
    var rolls = [];
    var kept = [];
    if(s === 20 && mode !== 'normal' && n === 1){
      var a = Math.floor(Math.random()*20)+1, b = Math.floor(Math.random()*20)+1;
      rolls = [a, b];
      kept = [mode === 'adv' ? Math.max(a,b) : Math.min(a,b)];
    } else {
      for(var i=0;i<n;i++){ var v = Math.floor(Math.random()*s)+1; rolls.push(v); kept.push(v); }
    }
    var sum = kept.reduce(function(acc,x){return acc+x;}, 0) + m;
    var isNat20 = (s === 20 && kept.indexOf(20) >= 0);
    var isNat1 = (s === 20 && kept.length === 1 && kept[0] === 1);
    stage.className = 'stage' + (isNat20 ? ' nat20' : (isNat1 ? ' nat1' : ''));
    diceGrid.innerHTML = '';
    rolls.forEach(function(r, idx){
      var d = document.createElement('div');
      d.className = 'die roll';
      var dropped = (s === 20 && mode !== 'normal' && n === 1 && r !== kept[0] && (idx === 1 || rolls[0] !== rolls[1]));
      if(dropped) d.style.opacity = '0.35';
      var hi = (s === 20 && r === 20) ? 'nat20' : ((s === 20 && r === 1) ? 'nat1' : '');
      d.innerHTML = svgShape(s, hi) + '<span>' + r + '</span>';
      diceGrid.appendChild(d);
    });
    totalEl.textContent = String(sum);
    var tag = isNat20 ? ' · NAT 20!' : (isNat1 ? ' · NAT 1!' : '');
    var expr = n + 'd' + s + (m === 0 ? '' : (m > 0 ? '+' + m : String(m))) + (s === 20 && mode !== 'normal' && n === 1 ? ' (' + mode + ')' : '');
    breakEl.textContent = expr + ' → [' + rolls.join(', ') + ']' + (m !== 0 ? (' ' + (m>0?'+':'') + m) : '') + tag;
    history.unshift({expr: expr, sum: sum, tag: tag});
    if(history.length > 8) history.pop();
    histEl.innerHTML = history.map(function(h){
      return '<div class="hist-item"><span>' + h.expr + h.tag + '</span><b style="color:var(--accent)">' + h.sum + '</b></div>';
    }).join('');
  }
  document.getElementById('qDec').onclick = function(){ qty = Math.max(1, qty - 1); syncUi(); };
  document.getElementById('qInc').onclick = function(){ qty = Math.min(12, qty + 1); syncUi(); };
  document.getElementById('mDec').onclick = function(){ mod = Math.max(-20, mod - 1); syncUi(); };
  document.getElementById('mInc').onclick = function(){ mod = Math.min(20, mod + 1); syncUi(); };
  advRow.onclick = function(ev){
    var v = ev.target && ev.target.getAttribute('data-adv');
    if(v){ adv = v; syncUi(); }
  };
  rollBtn.onclick = function(){ executeRoll(qty, sides, mod, adv); };
  document.getElementById('ndxGo').onclick = function(){
    var raw = document.getElementById('ndxIn').value.trim().toLowerCase().replace(/\s+/g,'');
    var m = raw.match(/^(\d*)d(\d+)([+-]\d+)?$/);
    if(!m){ breakEl.textContent = 'Use format NdX+M (e.g. 3d8+4)'; return; }
    var n = Math.max(1, Math.min(12, Number(m[1] || 1)));
    var s = Math.max(2, Math.min(1000, Number(m[2])));
    var mv = Math.max(-99, Math.min(99, Number(m[3] || 0)));
    executeRoll(n, s, mv, 'normal');
  };
  syncUi();
  if(cfg.auto_roll) executeRoll(qty, sides, mod, adv);
})();
</script>
""".trimIndent()

    // =========================================================================
    // 2. STOPWATCH — Precision performance.now() MM:SS.cc with Lap Splits
    // =========================================================================
    private val STOPWATCH_HTML = """
<style>
.wrap{padding:12px;display:flex;flex-direction:column;gap:10px;height:100vh}
.face{background:var(--surface);border:1px solid var(--border);border-radius:14px;padding:18px 10px;text-align:center}
.time{font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:36px;font-weight:800;letter-spacing:.03em;color:var(--text)}
.ms{color:var(--accent);font-size:26px}
.row{display:flex;gap:8px}
.btn{flex:1;padding:10px;border-radius:10px;border:1px solid var(--border);background:var(--surface-2);font-weight:800;font-size:13px;cursor:pointer}
.btn.pri{background:var(--accent);color:#080B12;border-color:var(--accent)}
.btn:disabled{opacity:.38;cursor:default}
.laps{flex:1;overflow-y:auto;display:flex;flex-direction:column;gap:5px}
.lap{display:flex;justify-content:space-between;background:var(--surface);border:1px solid rgba(255,255,255,.07);border-radius:8px;padding:6px 10px;font-family:ui-monospace,monospace;font-size:12px}
.lap.fast{border-color:rgba(52,211,153,.65);color:#34D399}
.lap.slow{border-color:rgba(248,113,113,.65);color:#F87171}
.muted{color:var(--muted);font-size:11px;text-align:center}
</style>
<div class="wrap">
  <div class="face">
    <div class="time" id="disp">00:00<span class="ms">.00</span></div>
    <div class="muted" id="lapMeta">Ready</div>
  </div>
  <div class="row">
    <button class="btn pri" id="startBtn">Start</button>
    <button class="btn" id="lapBtn" disabled>Lap</button>
    <button class="btn" id="resetBtn">Reset</button>
  </div>
  <div class="laps" id="laps"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var running = false, startTs = 0, elapsed = 0, lastLapTotal = 0, rafId = 0, laps = [];
  var disp = document.getElementById('disp');
  var lapMeta = document.getElementById('lapMeta');
  var startBtn = document.getElementById('startBtn');
  var lapBtn = document.getElementById('lapBtn');
  var resetBtn = document.getElementById('resetBtn');
  var lapsEl = document.getElementById('laps');

  function fmt(ms){
    var cs = Math.floor(ms / 10) % 100;
    var s = Math.floor(ms / 1000) % 60;
    var m = Math.floor(ms / 60000);
    return (m<10?'0':'')+m+':'+(s<10?'0':'')+s+'.'+(cs<10?'0':'')+cs;
  }
  function renderTime(ms){
    var f = fmt(ms).split('.');
    disp.innerHTML = f[0] + '<span class="ms">.' + f[1] + '</span>';
  }
  function tick(){
    if(!running) return;
    var cur = elapsed + (performance.now() - startTs);
    renderTime(cur);
    rafId = requestAnimationFrame(tick);
  }
  function renderLaps(){
    if(laps.length === 0){ lapsEl.innerHTML = ''; lapMeta.textContent = running ? 'Running' : 'Ready'; return; }
    var minS = Infinity, maxS = -1;
    if(laps.length >= 2){
      laps.forEach(function(l){ if(l.split < minS) minS = l.split; if(l.split > maxS) maxS = l.split; });
    }
    lapMeta.textContent = laps.length + (laps.length === 1 ? ' lap recorded' : ' laps recorded');
    lapsEl.innerHTML = laps.slice().reverse().map(function(l){
      var cls = 'lap' + (laps.length >= 2 && l.split === minS ? ' fast' : (laps.length >= 2 && l.split === maxS ? ' slow' : ''));
      return '<div class="' + cls + '"><span>#' + l.idx + '</span><span>+' + fmt(l.split) + '</span><span>' + fmt(l.total) + '</span></div>';
    }).join('');
  }
  function toggle(){
    if(!running){
      running = true; startTs = performance.now();
      startBtn.textContent = 'Pause'; lapBtn.disabled = false;
      lapMeta.textContent = laps.length ? (laps.length + ' laps') : 'Running';
      tick();
    } else {
      running = false; elapsed += performance.now() - startTs;
      cancelAnimationFrame(rafId); startBtn.textContent = 'Resume';
      renderTime(elapsed);
    }
  }
  startBtn.onclick = toggle;
  lapBtn.onclick = function(){
    if(!running) return;
    var total = elapsed + (performance.now() - startTs);
    var split = total - lastLapTotal;
    lastLapTotal = total;
    laps.push({idx: laps.length + 1, split: split, total: total});
    renderLaps();
  };
  resetBtn.onclick = function(){
    running = false; cancelAnimationFrame(rafId);
    elapsed = 0; lastLapTotal = 0; laps = [];
    startBtn.textContent = 'Start'; lapBtn.disabled = true;
    renderTime(0); renderLaps();
  };
  if(cfg.auto_start) toggle();
})();
</script>
""".trimIndent()

    // =========================================================================
    // 3. TIMER — Countdown Timer with SVG Progress Ring + Web Audio Stark Chime
    // =========================================================================
    private val TIMER_HTML = """
<style>
.wrap{padding:10px;display:flex;flex-direction:column;align-items:center;gap:8px;min-height:100vh}
.lbl{font-size:11px;font-weight:700;color:var(--accent);letter-spacing:.06em;text-transform:uppercase}
.ring-box{position:relative;width:154px;height:154px;display:flex;align-items:center;justify-content:center}
.ring-box svg{position:absolute;inset:0;transform:rotate(-90deg)}
.t-txt{font-family:ui-monospace,monospace;font-size:28px;font-weight:800;z-index:1}
.ring-box.done .t-txt{color:#34D399;animation:pulse 1s infinite}
@keyframes pulse{0%,100%{opacity:1}50%{opacity:.45}}
.row{display:flex;gap:5px;flex-wrap:wrap;justify-content:center;width:100%}
.chip{background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:4px 8px;font-size:11px;font-weight:700;cursor:pointer}
.hms{display:flex;gap:5px;align-items:center}
.hms input{width:46px;text-align:center;background:var(--surface);border:1px solid var(--border);border-radius:7px;padding:5px 2px;font-weight:700;font-size:13px}
.btn{flex:1;padding:9px;border-radius:10px;border:1px solid var(--border);background:var(--surface-2);font-weight:800;font-size:12.5px;cursor:pointer}
.btn.pri{background:var(--accent);color:#080B12;border-color:var(--accent)}
</style>
<div class="wrap">
  <div class="lbl" id="lbl">COUNTDOWN</div>
  <div class="ring-box" id="ringBox">
    <svg width="154" height="154" viewBox="0 0 154 154">
      <circle cx="77" cy="77" r="68" fill="none" stroke="rgba(255,255,255,0.1)" stroke-width="8"/>
      <circle id="arc" cx="77" cy="77" r="68" fill="none" stroke="var(--accent)" stroke-width="8" stroke-linecap="round" stroke-dasharray="427.25" stroke-dashoffset="0"/>
    </svg>
    <div class="t-txt" id="disp">05:00</div>
  </div>
  <div class="row" id="presets"></div>
  <div class="hms">
    <input id="inH" type="number" min="0" max="23" value="0" placeholder="H"/><span>:</span>
    <input id="inM" type="number" min="0" max="59" value="5" placeholder="M"/><span>:</span>
    <input id="inS" type="number" min="0" max="59" value="0" placeholder="S"/>
    <button class="chip" id="setBtn">Set</button>
  </div>
  <div class="row">
    <button class="btn pri" id="startBtn">Start</button>
    <button class="btn" id="plusBtn">+1m</button>
    <button class="btn" id="resetBtn">Reset</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var CIRC = 2 * Math.PI * 68;
  var initSec = Number(cfg.seconds) > 0 ? Math.round(Number(cfg.seconds))
    : (Number(cfg.minutes) > 0 ? Math.round(Number(cfg.minutes) * 60) : 300);
  var totalMs = initSec * 1000, remMs = totalMs, running = false, endTs = 0, iv = 0;
  var arc = document.getElementById('arc'), disp = document.getElementById('disp'), ringBox = document.getElementById('ringBox');
  var startBtn = document.getElementById('startBtn'), lbl = document.getElementById('lbl');
  if(cfg.label) lbl.textContent = String(cfg.label);

  function chime(){
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if(!AC) return;
      var ctx = new AC();
      [587.3, 880, 1174.6].forEach(function(freq, i){
        var o = ctx.createOscillator(), g = ctx.createGain();
        o.type = 'sine'; o.frequency.value = freq;
        var t = ctx.currentTime + i * 0.14;
        g.gain.setValueAtTime(0.14, t); g.gain.exponentialRampToValueAtTime(0.001, t + 0.45);
        o.connect(g); g.connect(ctx.destination); o.start(t); o.stop(t + 0.46);
      });
    } catch(e){}
  }
  function render(){
    var s = Math.ceil(Math.max(0, remMs) / 1000);
    var h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sc = s % 60;
    disp.textContent = (h > 0 ? ((h<10?'0':'')+h+':') : '') + (m<10?'0':'')+m + ':' + (sc<10?'0':'')+sc;
    var frac = totalMs > 0 ? Math.max(0, Math.min(1, remMs / totalMs)) : 0;
    arc.setAttribute('stroke-dashoffset', String(CIRC * (1 - frac)));
  }
  function setDuration(sec){
    running = false; clearInterval(iv); ringBox.className = 'ring-box';
    totalMs = Math.max(1, sec) * 1000; remMs = totalMs;
    startBtn.textContent = 'Start';
    document.getElementById('inH').value = Math.floor(sec / 3600);
    document.getElementById('inM').value = Math.floor((sec % 3600) / 60);
    document.getElementById('inS').value = sec % 60;
    render();
  }
  function toggle(){
    if(!running){
      if(remMs <= 0) remMs = totalMs;
      running = true; ringBox.className = 'ring-box';
      endTs = Date.now() + remMs; startBtn.textContent = 'Pause';
      iv = setInterval(function(){
        remMs = endTs - Date.now();
        if(remMs <= 0){
          remMs = 0; running = false; clearInterval(iv);
          startBtn.textContent = 'Restart'; ringBox.className = 'ring-box done';
          render(); chime(); return;
        }
        render();
      }, 100);
    } else {
      running = false; clearInterval(iv);
      remMs = Math.max(0, endTs - Date.now()); startBtn.textContent = 'Resume';
      render();
    }
  }
  var pEl = document.getElementById('presets');
  [1,3,5,10,15,25].forEach(function(m){
    var b = document.createElement('button');
    b.className = 'chip'; b.textContent = m + 'm';
    b.onclick = function(){ setDuration(m * 60); };
    pEl.appendChild(b);
  });
  document.getElementById('setBtn').onclick = function(){
    var h = Math.max(0, Number(document.getElementById('inH').value)||0);
    var m = Math.max(0, Number(document.getElementById('inM').value)||0);
    var s = Math.max(0, Number(document.getElementById('inS').value)||0);
    setDuration(Math.max(1, h*3600 + m*60 + s));
  };
  document.getElementById('plusBtn').onclick = function(){
    totalMs += 60000; remMs += 60000;
    if(running) endTs += 60000;
    ringBox.className = 'ring-box'; render();
  };
  document.getElementById('resetBtn').onclick = function(){ setDuration(Math.round(totalMs / 1000)); };
  startBtn.onclick = toggle;
  setDuration(initSec);
  if(cfg.auto_start) toggle();
})();
</script>
""".trimIndent()

    // =========================================================================
    // 4. POMODORO — Focus / Short Break / Long Break with SVG Ring & Session Dots
    // =========================================================================
    private val POMODORO_HTML = """
<style>
.wrap{padding:10px;display:flex;flex-direction:column;align-items:center;gap:9px;min-height:100vh}
.tabs{display:flex;gap:5px;width:100%}
.tab{flex:1;padding:6px 4px;border-radius:8px;border:1px solid var(--border);background:var(--surface);font-size:11px;font-weight:700;cursor:pointer}
.tab.on{background:var(--accent);color:#080B12;border-color:var(--accent)}
.ring{position:relative;width:160px;height:160px;display:flex;flex-direction:column;align-items:center;justify-content:center}
.ring svg{position:absolute;inset:0;transform:rotate(-90deg)}
.time{font-family:ui-monospace,monospace;font-size:32px;font-weight:800;z-index:1}
.phase{font-size:10.5px;color:var(--muted);letter-spacing:.08em;text-transform:uppercase;z-index:1}
.dots{display:flex;gap:8px;align-items:center}
.dot{width:11px;height:11px;border-radius:50%;border:1.5px solid var(--accent);background:transparent}
.dot.done{background:var(--accent);box-shadow:0 0 8px var(--accent-glow)}
.row{display:flex;gap:8px;width:100%}
.btn{flex:1;padding:9px;border-radius:10px;border:1px solid var(--border);background:var(--surface-2);font-weight:800;font-size:12.5px;cursor:pointer}
.btn.pri{background:var(--accent);color:#080B12;border-color:var(--accent)}
</style>
<div class="wrap">
  <div class="tabs">
    <button class="tab on" data-m="focus">Focus</button>
    <button class="tab" data-m="short">Short</button>
    <button class="tab" data-m="long">Long</button>
  </div>
  <div class="ring">
    <svg width="160" height="160" viewBox="0 0 160 160">
      <circle cx="80" cy="80" r="70" fill="none" stroke="rgba(255,255,255,0.1)" stroke-width="8"/>
      <circle id="arc" cx="80" cy="80" r="70" fill="none" stroke="var(--accent)" stroke-width="8" stroke-linecap="round" stroke-dasharray="439.82" stroke-dashoffset="0"/>
    </svg>
    <div class="time" id="disp">25:00</div>
    <div class="phase" id="phase">FOCUS</div>
  </div>
  <div class="dots" id="dots"></div>
  <div class="row">
    <button class="btn pri" id="goBtn">Start</button>
    <button class="btn" id="skipBtn">Next</button>
    <button class="btn" id="rstBtn">Reset</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var CIRC = 2 * Math.PI * 70;
  var mins = {
    focus: Math.max(1, Number(cfg.focus_min) || 25),
    short: Math.max(1, Number(cfg.short_min) || 5),
    long: Math.max(1, Number(cfg.long_min) || 15)
  };
  var mode = 'focus', sessions = 0, running = false, totalMs = mins.focus*60000, remMs = totalMs, endTs = 0, iv = 0;
  var arc = document.getElementById('arc'), disp = document.getElementById('disp'), phase = document.getElementById('phase');
  var goBtn = document.getElementById('goBtn'), dotsEl = document.getElementById('dots');
  var tabs = document.querySelectorAll('.tab');

  function chime(){
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if(!AC) return;
      var ctx = new AC();
      [523.25, 659.25, 783.99].forEach(function(f,i){
        var o = ctx.createOscillator(), g = ctx.createGain();
        o.frequency.value = f; var t = ctx.currentTime + i*0.13;
        g.gain.setValueAtTime(0.12, t); g.gain.exponentialRampToValueAtTime(0.001, t+0.4);
        o.connect(g); g.connect(ctx.destination); o.start(t); o.stop(t+0.42);
      });
    } catch(e){}
  }
  function render(){
    var s = Math.ceil(Math.max(0, remMs)/1000), m = Math.floor(s/60), sc = s%60;
    disp.textContent = (m<10?'0':'')+m+':'+(sc<10?'0':'')+sc;
    var frac = totalMs > 0 ? Math.max(0, Math.min(1, remMs/totalMs)) : 0;
    arc.setAttribute('stroke-dashoffset', String(CIRC * (1 - frac)));
    arc.setAttribute('stroke', mode === 'focus' ? 'var(--accent)' : '#34D399');
    phase.textContent = mode === 'focus' ? 'FOCUS' : (mode === 'short' ? 'SHORT BREAK' : 'LONG BREAK');
    for(var i=0;i<tabs.length;i++){ tabs[i].className = 'tab' + (tabs[i].getAttribute('data-m') === mode ? ' on' : ''); }
    var dHtml = '';
    for(var j=0;j<4;j++){ dHtml += '<div class="dot' + (j < (sessions % 4) || (sessions > 0 && sessions % 4 === 0) ? ' done' : '') + '"></div>'; }
    dHtml += '<span style="font-size:11px;color:var(--muted);margin-left:4px">Cycle ' + sessions + '</span>';
    dotsEl.innerHTML = dHtml;
  }
  function switchMode(m){
    running = false; clearInterval(iv); mode = m;
    totalMs = mins[m] * 60000; remMs = totalMs; goBtn.textContent = 'Start'; render();
  }
  function advance(){
    if(mode === 'focus'){ sessions++; switchMode(sessions % 4 === 0 ? 'long' : 'short'); }
    else { switchMode('focus'); }
  }
  function toggle(){
    if(!running){
      running = true; endTs = Date.now() + remMs; goBtn.textContent = 'Pause';
      iv = setInterval(function(){
        remMs = endTs - Date.now();
        if(remMs <= 0){ remMs = 0; render(); chime(); advance(); return; }
        render();
      }, 150);
    } else {
      running = false; clearInterval(iv); remMs = Math.max(0, endTs - Date.now()); goBtn.textContent = 'Resume'; render();
    }
  }
  for(var i=0;i<tabs.length;i++){ (function(t){ t.onclick = function(){ switchMode(t.getAttribute('data-m')); }; })(tabs[i]); }
  goBtn.onclick = toggle;
  document.getElementById('skipBtn').onclick = advance;
  document.getElementById('rstBtn').onclick = function(){ switchMode(mode); };
  render();
  if(cfg.auto_start) toggle();
})();
</script>
""".trimIndent()

    // =========================================================================
    // 5. CALCULATOR — Scientific & Standard Stark Calculator with History Tape
    // =========================================================================
    private val CALCULATOR_HTML = """
<style>
.wrap{padding:8px;display:flex;flex-direction:column;gap:6px;height:100vh}
.scr{background:var(--surface);border:1px solid var(--border);border-radius:11px;padding:8px 10px;text-align:right;min-height:66px;display:flex;flex-direction:column;justify-content:flex-end}
.expr{font-family:ui-monospace,monospace;font-size:12px;color:var(--muted);overflow-x:auto;white-space:nowrap}
.res{font-family:ui-monospace,monospace;font-size:24px;font-weight:800;color:var(--text);overflow-x:auto;white-space:nowrap}
.tape{max-height:46px;overflow-y:auto;display:flex;gap:5px;flex-wrap:nowrap;overflow-x:auto}
.t-chip{background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.1);border-radius:7px;padding:3px 7px;font-size:10.5px;white-space:nowrap;cursor:pointer;color:var(--muted)}
.sci{display:grid;grid-template-columns:repeat(5,1fr);gap:4px}
.pad{display:grid;grid-template-columns:repeat(4,1fr);gap:5px;flex:1}
.k{border:1px solid rgba(255,255,255,.1);background:var(--surface-2);border-radius:9px;font-weight:700;font-size:14px;cursor:pointer;min-height:34px}
.k.s{font-size:11px;min-height:28px;color:var(--accent);background:var(--surface)}
.k.op{color:var(--accent);border-color:var(--border)}
.k.eq{background:var(--accent);color:#080B12;border-color:var(--accent);font-weight:800}
.k:active{transform:scale(.95)}
</style>
<div class="wrap">
  <div class="scr">
    <div class="expr" id="expr">0</div>
    <div class="res" id="res">0</div>
  </div>
  <div class="tape" id="tape"></div>
  <div class="sci" id="sci"></div>
  <div class="pad" id="pad"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var expr = cfg.expression ? String(cfg.expression) : '';
  var tape = [];
  var exprEl = document.getElementById('expr'), resEl = document.getElementById('res'), tapeEl = document.getElementById('tape');

  function safeEval(raw){
    var s = raw.replace(/×/g,'*').replace(/÷/g,'/').replace(/π/g,'Math.PI')
      .replace(/√\(/g,'Math.sqrt(').replace(/sin\(/g,'Math.sin(').replace(/cos\(/g,'Math.cos(')
      .replace(/tan\(/g,'Math.tan(').replace(/log\(/g,'Math.log10(').replace(/\^/g,'**');
    if(!/^[0-9+\-*/().,%\s*A-Za-z]+$/.test(s)) throw new Error('Invalid');
    var cleanCheck = s.replace(/Math\.(PI|sqrt|sin|cos|tan|log10)/g,'');
    if(/[A-Za-z_]/.test(cleanCheck)) throw new Error('Blocked');
    var fn = new Function('return (' + s + ')');
    var val = fn();
    if(typeof val !== 'number' || !isFinite(val)) throw new Error('NaN');
    return Math.round(val * 1e10) / 1e10;
  }
  function updatePreview(){
    exprEl.textContent = expr || '0';
    if(!expr){ resEl.textContent = '0'; return; }
    try { resEl.textContent = String(safeEval(expr)); } catch(e){ /* keep last */ }
  }
  function commit(){
    if(!expr) return;
    try {
      var val = safeEval(expr);
      tape.unshift({e: expr, v: String(val)});
      if(tape.length > 8) tape.pop();
      expr = String(val);
      resEl.textContent = expr;
      exprEl.textContent = tape[0].e + ' =';
      renderTape();
    } catch(e){ resEl.textContent = 'Error'; }
  }
  function renderTape(){
    tapeEl.innerHTML = '';
    tape.forEach(function(item){
      var b = document.createElement('button');
      b.className = 't-chip'; b.textContent = item.e + ' = ' + item.v;
      b.onclick = function(){ expr = item.v; updatePreview(); };
      tapeEl.appendChild(b);
    });
  }
  function press(tok){
    if(tok === 'C'){ expr = ''; resEl.textContent = '0'; exprEl.textContent = '0'; return; }
    if(tok === '⌫'){ expr = expr.slice(0,-1); updatePreview(); return; }
    if(tok === '='){ commit(); return; }
    expr += tok; updatePreview();
  }
  var sciKeys = ['sin(','cos(','tan(','log(','√(','π','^','(',')','%'];
  var sciEl = document.getElementById('sci');
  sciKeys.forEach(function(k){
    var b = document.createElement('button'); b.className = 'k s'; b.textContent = k.replace('(','');
    b.onclick = function(){ press(k); }; sciEl.appendChild(b);
  });
  var padKeys = ['C','⌫','÷','×','7','8','9','-','4','5','6','+','1','2','3','=','0','.','00'];
  var padEl = document.getElementById('pad');
  padKeys.forEach(function(k){
    var b = document.createElement('button');
    var isOp = ['÷','×','-','+','C','⌫'].indexOf(k) >= 0;
    b.className = 'k' + (k === '=' ? ' eq' : (isOp ? ' op' : ''));
    if(k === '=') b.style.gridRow = 'span 2';
    b.textContent = k; b.onclick = function(){ press(k); };
    padEl.appendChild(b);
  });
  updatePreview();
})();
</script>
""".trimIndent()

    // =========================================================================
    // 6. COUNTER — Multi-Tally Counter & Scoreboard
    // =========================================================================
    private val COUNTER_HTML = """
<style>
.wrap{padding:10px;display:flex;flex-direction:column;gap:8px;height:100vh}
.top{display:flex;justify-content:space-between;align-items:center;font-size:11.5px;color:var(--muted)}
.list{flex:1;overflow-y:auto;display:flex;flex-direction:column;gap:7px}
.card{background:var(--surface);border:1px solid var(--border);border-radius:11px;padding:8px 10px;display:flex;flex-direction:column;gap:6px}
.ch{display:flex;justify-content:space-between;align-items:center}
.name{font-weight:700;font-size:13px}
.val{font-family:ui-monospace,monospace;font-size:24px;font-weight:800;color:var(--accent)}
.btns{display:flex;gap:5px}
.b{flex:1;padding:6px;border-radius:8px;border:1px solid var(--border);background:var(--surface-2);font-weight:800;font-size:12px;cursor:pointer}
.b.pri{background:var(--accent);color:#080B12;border-color:var(--accent)}
.del{border:none;background:transparent;color:var(--muted);font-size:14px;cursor:pointer;padding:2px 5px}
.add-row{display:flex;gap:6px}
.add-in{flex:1;background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:6px 8px;font-size:12px}
</style>
<div class="wrap">
  <div class="top"><span id="totalLbl">Total: 0</span><button class="del" id="rstAll" style="color:var(--accent);font-size:11px">Reset All</button></div>
  <div class="list" id="list"></div>
  <div class="add-row">
    <input class="add-in" id="newName" placeholder="Add player or counter..." />
    <button class="b pri" id="addBtn" style="flex:0 0 64px">+ Add</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var counters = [];
  if(Array.isArray(cfg.counters) && cfg.counters.length){
    cfg.counters.forEach(function(c, i){
      if(typeof c === 'string') counters.push({name: c, val: 0});
      else if(c && typeof c === 'object') counters.push({name: String(c.name || ('Counter ' + (i+1))), val: Number(c.value || c.val || 0)});
    });
  } else {
    counters = [{name:'Player 1', val:0}, {name:'Player 2', val:0}];
  }
  var listEl = document.getElementById('list'), totalLbl = document.getElementById('totalLbl');

  function render(){
    var sum = counters.reduce(function(a,c){return a+c.val;}, 0);
    totalLbl.textContent = counters.length + ' trackers · Total: ' + sum;
    listEl.innerHTML = '';
    counters.forEach(function(c, idx){
      var card = document.createElement('div'); card.className = 'card';
      card.innerHTML = '<div class="ch"><span class="name"></span><div style="display:flex;align-items:center;gap:6px"><span class="val">' + c.val + '</span><button class="del" title="Remove">×</button></div></div>'
        + '<div class="btns"><button class="b" data-d="-1">-1</button><button class="b pri" data-d="1">+1</button><button class="b" data-d="5">+5</button><button class="b" data-d="0">Reset</button></div>';
      card.querySelector('.name').textContent = c.name;
      card.querySelector('.del').onclick = function(){ if(counters.length > 1){ counters.splice(idx, 1); render(); } };
      var bs = card.querySelectorAll('.b');
      for(var i=0;i<bs.length;i++){
        (function(btn){
          btn.onclick = function(){
            var d = Number(btn.getAttribute('data-d'));
            if(d === 0) c.val = 0; else c.val += d;
            render();
          };
        })(bs[i]);
      }
      listEl.appendChild(card);
    });
  }
  document.getElementById('addBtn').onclick = function(){
    var inp = document.getElementById('newName');
    var n = inp.value.trim() || ('Counter ' + (counters.length + 1));
    counters.push({name: n, val: 0}); inp.value = ''; render();
  };
  document.getElementById('rstAll').onclick = function(){ counters.forEach(function(c){ c.val = 0; }); render(); };
  render();
})();
</script>
""".trimIndent()

    // =========================================================================
    // 7. COIN_FLIP — 3D Spinning Heads/Tails Coin + Animated SVG Decision Spin Wheel
    // =========================================================================
    private val COIN_FLIP_HTML = """
<style>
.wrap{padding:10px;display:flex;flex-direction:column;align-items:center;gap:8px;min-height:100vh}
.tabs{display:flex;gap:6px;width:100%}
.tab{flex:1;padding:6px;border-radius:8px;border:1px solid var(--border);background:var(--surface);font-size:11.5px;font-weight:700;cursor:pointer}
.tab.on{background:var(--accent);color:#080B12;border-color:var(--accent)}
.pane{width:100%;display:flex;flex-direction:column;align-items:center;gap:8px}
.coin-stage{perspective:600px;width:116px;height:116px;margin:6px 0}
.coin{width:100%;height:100%;position:relative;transform-style:preserve-3d;transition:transform 0.85s cubic-bezier(.22,1,.36,1)}
.face{position:absolute;inset:0;border-radius:50%;display:flex;flex-direction:column;align-items:center;justify-content:center;font-weight:800;font-size:18px;backface-visibility:hidden;border:3px solid var(--accent);background:radial-gradient(circle at 35% 30%, var(--accent-glow), #111827 72%)}
.back{transform:rotateY(180deg);border-color:#38BDF8;background:radial-gradient(circle at 35% 30%, rgba(56,189,248,.35), #0F172A 72%)}
.wheel-wrap{position:relative;width:190px;height:190px;display:flex;align-items:center;justify-content:center}
.ptr{position:absolute;top:-4px;left:50%;transform:translateX(-50%);width:0;height:0;border-left:8px solid transparent;border-right:8px solid transparent;border-top:14px solid var(--accent);z-index:2}
#wheelSvg{width:184px;height:184px;transition:transform 2.6s cubic-bezier(.16,1,.3,1)}
.res{font-size:16px;font-weight:800;color:var(--accent);min-height:22px;text-align:center}
.stats{font-size:11px;color:var(--muted)}
.btn{width:100%;padding:9px;border-radius:10px;border:none;background:var(--accent);color:#080B12;font-weight:800;font-size:13px;cursor:pointer}
textarea{width:100%;height:50px;background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:6px 8px;font-size:11.5px;resize:none}
</style>
<div class="wrap">
  <div class="tabs">
    <button class="tab on" id="tCoin">Coin Flip</button>
    <button class="tab" id="tWheel">Spin Wheel</button>
  </div>
  <div class="pane" id="pCoin">
    <div class="coin-stage">
      <div class="coin" id="coin">
        <div class="face"><span>HEADS</span><small style="font-size:10px;color:var(--muted)">STARK</small></div>
        <div class="face back"><span>TAILS</span><small style="font-size:10px;color:#7DD3FC">ARC</small></div>
      </div>
    </div>
    <div class="res" id="coinRes">Tap to flip</div>
    <div class="stats" id="coinStats">Heads: 0 · Tails: 0</div>
    <button class="btn" id="flipBtn">FLIP COIN</button>
  </div>
  <div class="pane" id="pWheel" style="display:none">
    <div class="wheel-wrap">
      <div class="ptr"></div>
      <svg id="wheelSvg" viewBox="-100 -100 200 200"></svg>
    </div>
    <div class="res" id="wheelRes">Ready to spin</div>
    <button class="btn" id="spinBtn">SPIN WHEEL</button>
    <textarea id="optIn" placeholder="Comma or newline separated options"></textarea>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var mode = (cfg.mode === 'wheel' || (Array.isArray(cfg.options) && cfg.options.length >= 2)) ? 'wheel' : 'coin';
  var heads = 0, tails = 0, coinDeg = 0, wheelDeg = 0;
  var opts = (Array.isArray(cfg.options) && cfg.options.length >= 2) ? cfg.options.map(String) : ['Pizza','Sushi','Burgers','Tacos','Pasta','Salad'];
  var COLORS = ['#F0B44C','#38BDF8','#34D399','#F472B6','#A855F7','#FB923C','#60A5FA','#F87171'];
  var tCoin = document.getElementById('tCoin'), tWheel = document.getElementById('tWheel');
  var pCoin = document.getElementById('pCoin'), pWheel = document.getElementById('pWheel');
  var optIn = document.getElementById('optIn'), wheelSvg = document.getElementById('wheelSvg');
  optIn.value = opts.join(', ');

  function setMode(m){
    mode = m;
    tCoin.className = 'tab' + (m === 'coin' ? ' on' : '');
    tWheel.className = 'tab' + (m === 'wheel' ? ' on' : '');
    pCoin.style.display = m === 'coin' ? 'flex' : 'none';
    pWheel.style.display = m === 'wheel' ? 'flex' : 'none';
    if(m === 'wheel') drawWheel();
  }
  function flip(){
    var isHeads = Math.random() < 0.5;
    coinDeg += 1080 + (isHeads ? (coinDeg % 360 === 0 ? 0 : 180) : (coinDeg % 360 === 0 ? 180 : 0));
    document.getElementById('coin').style.transform = 'rotateY(' + coinDeg + 'deg)';
    setTimeout(function(){
      if(isHeads) heads++; else tails++;
      document.getElementById('coinRes').textContent = isHeads ? 'HEADS!' : 'TAILS!';
      var tot = heads + tails;
      document.getElementById('coinStats').textContent = 'Heads: ' + heads + ' (' + Math.round(heads*100/tot) + '%) · Tails: ' + tails + ' (' + Math.round(tails*100/tot) + '%)';
    }, 820);
  }
  function parseOpts(){
    var arr = optIn.value.split(/[\n,]+/).map(function(s){return s.trim();}).filter(Boolean);
    return arr.length >= 2 ? arr.slice(0, 12) : ['Yes', 'No'];
  }
  function drawWheel(){
    opts = parseOpts();
    var n = opts.length, step = 360 / n, html = '';
    for(var i=0;i<n;i++){
      var a1 = (i*step - 90) * Math.PI / 180, a2 = ((i+1)*step - 90) * Math.PI / 180;
      var x1 = Math.cos(a1)*94, y1 = Math.sin(a1)*94, x2 = Math.cos(a2)*94, y2 = Math.sin(a2)*94;
      var large = step > 180 ? 1 : 0;
      var mid = (i + 0.5) * step - 90;
      var col = COLORS[i % COLORS.length];
      html += '<path d="M0,0 L' + x1.toFixed(1) + ',' + y1.toFixed(1) + ' A94,94 0 ' + large + ',1 ' + x2.toFixed(1) + ',' + y2.toFixed(1) + ' Z" fill="' + col + '" fill-opacity="0.78" stroke="#080B12" stroke-width="2"/>';
      var label = opts[i].slice(0, 11).replace(/&/g,'&amp;').replace(/</g,'&lt;');
      html += '<text x="54" y="4" fill="#080B12" font-size="10.5" font-weight="800" text-anchor="middle" transform="rotate(' + mid.toFixed(1) + ')">' + label + '</text>';
    }
    html += '<circle cx="0" cy="0" r="14" fill="#080B12" stroke="var(--accent)" stroke-width="2.5"/>';
    wheelSvg.innerHTML = html;
  }
  function spin(){
    drawWheel();
    var extra = 1440 + Math.floor(Math.random() * 360);
    wheelDeg += extra;
    wheelSvg.style.transform = 'rotate(' + wheelDeg + 'deg)';
    document.getElementById('wheelRes').textContent = 'Spinning…';
    setTimeout(function(){
      var norm = (360 - (wheelDeg % 360)) % 360;
      var idx = Math.floor(norm / (360 / opts.length)) % opts.length;
      document.getElementById('wheelRes').textContent = 'Winner: ' + opts[idx];
    }, 2650);
  }
  tCoin.onclick = function(){ setMode('coin'); };
  tWheel.onclick = function(){ setMode('wheel'); };
  document.getElementById('flipBtn').onclick = flip;
  document.getElementById('spinBtn').onclick = spin;
  optIn.oninput = drawWheel;
  setMode(mode);
  if(cfg.auto_spin){ if(mode === 'wheel') spin(); else flip(); }
})();
</script>
""".trimIndent()

    // =========================================================================
    // 8. UNIT_CONVERTER — Two-Way Length, Weight, Temp, Speed, Volume, Data, Currency
    // =========================================================================
    private val UNIT_CONVERTER_HTML = """
<style>
.wrap{padding:10px;display:flex;flex-direction:column;gap:8px;min-height:100vh}
.cats{display:flex;gap:5px;flex-wrap:wrap}
.c{background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:4px 7px;font-size:10.5px;font-weight:700;cursor:pointer}
.c.on{background:var(--accent);color:#080B12;border-color:var(--accent)}
.box{background:var(--surface);border:1px solid var(--border);border-radius:11px;padding:9px;display:flex;flex-direction:column;gap:6px}
.row{display:flex;gap:6px;align-items:center}
input,select{background:var(--surface-2);border:1px solid rgba(255,255,255,.12);border-radius:8px;padding:7px 8px;font-size:14px;font-weight:700}
input{flex:1;min-width:0;font-family:ui-monospace,monospace}
select{max-width:105px;font-size:12px}
.swap{align-self:center;padding:5px 14px;border-radius:20px;border:1px solid var(--border);background:var(--accent-soft);color:var(--accent);font-weight:800;cursor:pointer}
.note{font-size:10.5px;color:var(--muted);text-align:center}
</style>
<div class="wrap">
  <div class="cats" id="cats"></div>
  <div class="box">
    <div class="row"><input id="vA" type="number" step="any" value="1"/><select id="uA"></select></div>
  </div>
  <button class="swap" id="swapBtn">⇅ Swap</button>
  <div class="box">
    <div class="row"><input id="vB" type="number" step="any" value="1"/><select id="uB"></select></div>
  </div>
  <div class="note" id="note"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var CATS = {
    length: {label:'Length', units:{m:1, km:1000, cm:0.01, mm:0.001, mi:1609.344, yd:0.9144, ft:0.3048, in:0.0254}},
    weight: {label:'Weight', units:{kg:1, g:0.001, mg:1e-6, lb:0.45359237, oz:0.02834952}},
    temp:   {label:'Temp', units:{C:1, F:1, K:1}},
    speed:  {label:'Speed', units:{'km/h':1/3.6, 'm/s':1, mph:0.44704, kn:0.514444}},
    volume: {label:'Volume', units:{L:1, mL:0.001, gal:3.78541, qt:0.946353, cup:0.236588, floz:0.0295735}},
    data:   {label:'Data', units:{B:1, KB:1024, MB:1048576, GB:1073741824, TB:1099511627776}},
    currency:{label:'Currency', units:{EUR:1, USD:1.08, GBP:0.85, JPY:165.0, CHF:0.95}}
  };
  var catKey = (cfg.category && CATS[String(cfg.category).toLowerCase()]) ? String(cfg.category).toLowerCase() : 'length';
  var catsEl = document.getElementById('cats'), uA = document.getElementById('uA'), uB = document.getElementById('uB');
  var vA = document.getElementById('vA'), vB = document.getElementById('vB'), note = document.getElementById('note');

  function conv(val, from, to, cat){
    if(isNaN(val)) return '';
    if(cat === 'temp'){
      var c = from === 'C' ? val : (from === 'F' ? (val - 32) * 5/9 : val - 273.15);
      return to === 'C' ? c : (to === 'F' ? c * 9/5 + 32 : c + 273.15);
    }
    var u = CATS[cat].units;
    if(cat === 'currency') return val / u[from] * u[to];
    return val * u[from] / u[to];
  }
  function fmt(n){
    if(n === '' || !isFinite(n)) return '';
    return String(Math.round(n * 1e6) / 1e6);
  }
  function updateNote(){
    var one = fmt(conv(1, uA.value, uB.value, catKey));
    note.textContent = '1 ' + uA.value + ' = ' + one + ' ' + uB.value + (catKey === 'currency' ? ' (offline ref. rates)' : '');
  }
  function syncFromA(){ vB.value = fmt(conv(parseFloat(vA.value), uA.value, uB.value, catKey)); updateNote(); }
  function syncFromB(){ vA.value = fmt(conv(parseFloat(vB.value), uB.value, uA.value, catKey)); updateNote(); }
  function loadCat(k, initFrom, initTo){
    catKey = k;
    var keys = Object.keys(CATS[k].units);
    uA.innerHTML = keys.map(function(u){ return '<option value="' + u + '">' + u + '</option>'; }).join('');
    uB.innerHTML = uA.innerHTML;
    uA.value = (initFrom && keys.indexOf(initFrom) >= 0) ? initFrom : keys[0];
    uB.value = (initTo && keys.indexOf(initTo) >= 0) ? initTo : (keys[1] || keys[0]);
    renderCats(); syncFromA();
  }
  function renderCats(){
    catsEl.innerHTML = '';
    Object.keys(CATS).forEach(function(k){
      var b = document.createElement('button');
      b.className = 'c' + (k === catKey ? ' on' : ''); b.textContent = CATS[k].label;
      b.onclick = function(){ loadCat(k); };
      catsEl.appendChild(b);
    });
  }
  vA.oninput = syncFromA; vB.oninput = syncFromB;
  uA.onchange = syncFromA; uB.onchange = syncFromA;
  document.getElementById('swapBtn').onclick = function(){
    var t = uA.value; uA.value = uB.value; uB.value = t; syncFromA();
  };
  if(cfg.value !== undefined) vA.value = String(cfg.value);
  loadCat(catKey, cfg.from ? String(cfg.from) : null, cfg.to ? String(cfg.to) : null);
})();
</script>
""".trimIndent()

    // =========================================================================
    // 9. METRONOME — 40..240 BPM, Tap Tempo, 2/4-6/8, Pulsing Beat Dots, Web Audio
    // =========================================================================
    private val METRONOME_HTML = """
<style>
.wrap{padding:11px;display:flex;flex-direction:column;align-items:center;gap:10px;min-height:100vh}
.bpm-num{font-family:ui-monospace,monospace;font-size:40px;font-weight:800;color:var(--accent);line-height:1}
.bpm-lbl{font-size:10.5px;letter-spacing:.12em;color:var(--muted)}
.dots{display:flex;gap:10px;min-height:24px;align-items:center;justify-content:center}
.dot{width:14px;height:14px;border-radius:50%;background:rgba(255,255,255,.15);border:1.5px solid var(--border);transition:.08s}
.dot.on{background:var(--accent);transform:scale(1.32);box-shadow:0 0 12px var(--accent-glow)}
.dot.acc.on{background:#38BDF8;border-color:#38BDF8;box-shadow:0 0 14px rgba(56,189,248,.7)}
input[type=range]{width:100%;accent-color:var(--accent)}
.row{display:flex;gap:6px;width:100%;justify-content:center;flex-wrap:wrap}
.chip{background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:5px 9px;font-size:11.5px;font-weight:700;cursor:pointer}
.chip.on{background:var(--accent);color:#080B12;border-color:var(--accent)}
.btn{flex:1;padding:10px;border-radius:10px;border:1px solid var(--border);background:var(--surface-2);font-weight:800;font-size:13px;cursor:pointer}
.btn.pri{background:var(--accent);color:#080B12;border-color:var(--accent)}
</style>
<div class="wrap">
  <div style="text-align:center"><div class="bpm-num" id="bpmVal">120</div><div class="bpm-lbl">BPM</div></div>
  <div class="dots" id="dots"></div>
  <input id="slider" type="range" min="40" max="240" value="120"/>
  <div class="row">
    <button class="chip" data-d="-5">-5</button>
    <button class="chip" data-d="-1">-1</button>
    <button class="chip" data-d="1">+1</button>
    <button class="chip" data-d="5">+5</button>
  </div>
  <div class="row" id="sigRow"></div>
  <div class="row">
    <button class="btn pri" id="goBtn">Start</button>
    <button class="btn" id="tapBtn">Tap Tempo</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var bpm = Math.max(40, Math.min(240, Math.round(Number(cfg.bpm) || 120)));
  var beats = Math.max(2, Math.min(6, Math.round(Number(cfg.beats) || 4)));
  var SIGS = [{b:2,t:'2/4'},{b:3,t:'3/4'},{b:4,t:'4/4'},{b:5,t:'5/4'},{b:6,t:'6/8'}];
  var running = false, curBeat = 0, timerId = 0, audioCtx = null, taps = [];
  var bpmVal = document.getElementById('bpmVal'), slider = document.getElementById('slider');
  var dotsEl = document.getElementById('dots'), sigRow = document.getElementById('sigRow'), goBtn = document.getElementById('goBtn');

  function clickSound(accent){
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if(!AC) return;
      if(!audioCtx) audioCtx = new AC();
      if(audioCtx.state === 'suspended') audioCtx.resume();
      var o = audioCtx.createOscillator(), g = audioCtx.createGain();
      o.type = accent ? 'triangle' : 'sine';
      o.frequency.value = accent ? 1120 : 760;
      var t = audioCtx.currentTime;
      g.gain.setValueAtTime(accent ? 0.22 : 0.12, t);
      g.gain.exponentialRampToValueAtTime(0.001, t + 0.045);
      o.connect(g); g.connect(audioCtx.destination); o.start(t); o.stop(t + 0.05);
    } catch(e){}
  }
  function renderDots(activeIdx){
    var h = '';
    for(var i=0;i<beats;i++){
      h += '<div class="dot' + (i===0?' acc':'') + (i===activeIdx?' on':'') + '"></div>';
    }
    dotsEl.innerHTML = h;
  }
  function renderSigs(){
    sigRow.innerHTML = '';
    SIGS.forEach(function(s){
      var b = document.createElement('button');
      b.className = 'chip' + (s.b === beats ? ' on' : ''); b.textContent = s.t;
      b.onclick = function(){ beats = s.b; curBeat = 0; renderSigs(); renderDots(-1); };
      sigRow.appendChild(b);
    });
  }
  function setBpm(v){
    bpm = Math.max(40, Math.min(240, Math.round(v)));
    bpmVal.textContent = String(bpm); slider.value = String(bpm);
  }
  function step(){
    if(!running) return;
    clickSound(curBeat === 0);
    renderDots(curBeat);
    curBeat = (curBeat + 1) % beats;
    timerId = setTimeout(step, Math.round(60000 / bpm));
  }
  function toggle(){
    if(!running){ running = true; curBeat = 0; goBtn.textContent = 'Stop'; step(); }
    else { running = false; clearTimeout(timerId); goBtn.textContent = 'Start'; renderDots(-1); }
  }
  slider.oninput = function(){ setBpm(slider.value); };
  document.querySelectorAll('[data-d]').forEach(function(b){
    b.onclick = function(){ setBpm(bpm + Number(b.getAttribute('data-d'))); };
  });
  document.getElementById('tapBtn').onclick = function(){
    var now = performance.now();
    if(taps.length && now - taps[taps.length-1] > 2200) taps = [];
    taps.push(now); if(taps.length > 5) taps.shift();
    if(taps.length >= 2){
      var span = (taps[taps.length-1] - taps[0]) / (taps.length - 1);
      if(span > 180) setBpm(60000 / span);
    }
  };
  goBtn.onclick = toggle;
  setBpm(bpm); renderSigs(); renderDots(-1);
  if(cfg.auto_start) toggle();
})();
</script>
""".trimIndent()

    // =========================================================================
    // 10. NOTEPAD — Interactive To-Do Checklist (with Progress Bar) + Scratchpad Notes
    // =========================================================================
    private val NOTEPAD_HTML = """
<style>
.wrap{padding:10px;display:flex;flex-direction:column;gap:8px;height:100vh}
.tabs{display:flex;gap:6px}
.tab{flex:1;padding:6px;border-radius:8px;border:1px solid var(--border);background:var(--surface);font-size:11.5px;font-weight:700;cursor:pointer}
.tab.on{background:var(--accent);color:#080B12;border-color:var(--accent)}
.prog-bar{height:6px;border-radius:4px;background:rgba(255,255,255,.1);overflow:hidden}
.prog-fill{height:100%;background:var(--accent);width:0%;transition:width .2s}
.meta{display:flex;justify-content:space-between;font-size:11px;color:var(--muted)}
.pane{flex:1;display:flex;flex-direction:column;gap:7px;min-height:0}
.list{flex:1;overflow-y:auto;display:flex;flex-direction:column;gap:5px}
.item{display:flex;align-items:center;gap:8px;background:var(--surface);border:1px solid rgba(255,255,255,.08);border-radius:9px;padding:7px 9px}
.item.done span{text-decoration:line-through;color:var(--muted)}
.item input[type=checkbox]{width:16px;height:16px;accent-color:var(--accent)}
.item span{flex:1;word-break:break-word;font-size:12.5px}
.del{border:none;background:transparent;color:var(--muted);cursor:pointer;font-size:14px}
.add-row{display:flex;gap:6px}
.add-in{flex:1;background:var(--surface);border:1px solid var(--border);border-radius:8px;padding:7px 8px;font-size:12.5px}
.btn{padding:7px 12px;border-radius:8px;border:none;background:var(--accent);color:#080B12;font-weight:800;font-size:12px;cursor:pointer}
.pad{flex:1;width:100%;background:var(--surface);border:1px solid var(--border);border-radius:10px;padding:9px;font-size:13px;line-height:1.48;resize:none}
</style>
<div class="wrap">
  <div class="tabs">
    <button class="tab on" id="tList">Checklist</button>
    <button class="tab" id="tNotes">Notes</button>
  </div>
  <div class="pane" id="pList">
    <div class="meta"><span id="progTxt">0 / 0 completed</span><button class="del" id="clrDone" style="color:var(--accent);font-size:11px">Clear done</button></div>
    <div class="prog-bar"><div class="prog-fill" id="progFill"></div></div>
    <div class="list" id="list"></div>
    <div class="add-row">
      <input class="add-in" id="itemIn" placeholder="Add task... (tap ⌨ to type)" />
      <button class="btn" id="addBtn">+ Add</button>
    </div>
  </div>
  <div class="pane" id="pNotes" style="display:none">
    <textarea class="pad" id="notesPad" placeholder="Scratchpad notes... (tap ⌨ in header for keyboard)"></textarea>
    <div class="meta"><span id="wordCount">0 words · 0 chars</span><button class="del" id="clrNotes" style="color:var(--accent);font-size:11px">Clear</button></div>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var mode = (cfg.mode === 'notes' || (cfg.text && !cfg.items)) ? 'notes' : 'checklist';
  var items = [];
  if(Array.isArray(cfg.items) && cfg.items.length){
    cfg.items.forEach(function(x){
      if(typeof x === 'string') items.push({text:x, done:false});
      else if(x && typeof x === 'object') items.push({text:String(x.text || x.label || ''), done:Boolean(x.done)});
    });
  } else {
    items = [{text:'Review agenda', done:false}, {text:'Follow up on priorities', done:false}];
  }
  var tList = document.getElementById('tList'), tNotes = document.getElementById('tNotes');
  var pList = document.getElementById('pList'), pNotes = document.getElementById('pNotes');
  var listEl = document.getElementById('list'), progTxt = document.getElementById('progTxt'), progFill = document.getElementById('progFill');
  var notesPad = document.getElementById('notesPad'), wordCount = document.getElementById('wordCount');
  if(cfg.text) notesPad.value = String(cfg.text);

  function setMode(m){
    mode = m;
    tList.className = 'tab' + (m === 'checklist' ? ' on' : '');
    tNotes.className = 'tab' + (m === 'notes' ? ' on' : '');
    pList.style.display = m === 'checklist' ? 'flex' : 'none';
    pNotes.style.display = m === 'notes' ? 'flex' : 'none';
  }
  function renderList(){
    var doneCnt = items.filter(function(i){return i.done;}).length;
    var pct = items.length ? Math.round(doneCnt * 100 / items.length) : 0;
    progTxt.textContent = doneCnt + ' / ' + items.length + ' completed (' + pct + '%)';
    progFill.style.width = pct + '%';
    listEl.innerHTML = '';
    items.forEach(function(it, idx){
      var row = document.createElement('div'); row.className = 'item' + (it.done ? ' done' : '');
      var cb = document.createElement('input'); cb.type = 'checkbox'; cb.checked = it.done;
      cb.onchange = function(){ it.done = cb.checked; renderList(); };
      var sp = document.createElement('span'); sp.textContent = it.text;
      sp.onclick = function(){ it.done = !it.done; renderList(); };
      var del = document.createElement('button'); del.className = 'del'; del.textContent = '×';
      del.onclick = function(){ items.splice(idx, 1); renderList(); };
      row.appendChild(cb); row.appendChild(sp); row.appendChild(del);
      listEl.appendChild(row);
    });
  }
  function updateCounts(){
    var v = notesPad.value, words = v.trim() ? v.trim().split(/\s+/).length : 0;
    wordCount.textContent = words + ' words · ' + v.length + ' chars';
  }
  function addItem(){
    var inp = document.getElementById('itemIn'), v = inp.value.trim();
    if(!v) return;
    items.push({text:v, done:false}); inp.value = ''; renderList();
  }
  document.getElementById('addBtn').onclick = addItem;
  document.getElementById('itemIn').onkeydown = function(e){ if(e.key === 'Enter') addItem(); };
  document.getElementById('clrDone').onclick = function(){ items = items.filter(function(i){return !i.done;}); renderList(); };
  document.getElementById('clrNotes').onclick = function(){ notesPad.value = ''; updateCounts(); };
  notesPad.oninput = updateCounts;
  tList.onclick = function(){ setMode('checklist'); };
  tNotes.onclick = function(){ setMode('notes'); };
  renderList(); updateCounts(); setMode(mode);
})();
</script>
""".trimIndent()
}
