import Foundation

/// Descriptor for one of J.A.R.V.I.S.'s 10 built-in offline interactive floating web mini-apps.
struct WebAppPresetInfo: Identifiable, Equatable, Sendable {
    let key: String
    let title: String
    let subtitle: String
    let symbolName: String
    let defaultWidth: Double
    let defaultHeight: Double
    let aliases: [String]
    let configHint: String

    var id: String { key }
}

/// Offline Stark dark-glass interactive web app catalog, alias resolver, HTML sanitizer,
/// strict offline CSP wrapper, and 10 handcrafted mobile/iPad-responsive HTML5/CSS3/JS presets.
enum WebAppPresets {
    static let maxHtmlBytes: Int = 128 * 1024

    static let strictOfflineCsp: String =
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:; media-src data: blob:"

    static let catalog: [WebAppPresetInfo] = [
        WebAppPresetInfo(
            key: "dice",
            title: "Polyhedral Dice",
            subtitle: "D4–D100, Adv/Dis, NdX+M",
            symbolName: "die.face.5.fill",
            defaultWidth: 340.0,
            defaultHeight: 460.0,
            aliases: ["dice_roller", "roll_dice", "dnd", "d20", "d6", "polyhedral", "wuerfel", "würfel", "dice_roll"],
            configHint: "{\"sides\":20,\"count\":1,\"modifier\":0,\"advantage\":\"normal\",\"auto_roll\":false}"
        ),
        WebAppPresetInfo(
            key: "stopwatch",
            title: "Precision Stopwatch",
            subtitle: "Lap splits, fastest/slowest",
            symbolName: "stopwatch.fill",
            defaultWidth: 340.0,
            defaultHeight: 440.0,
            aliases: ["stop_watch", "lap_timer", "chrono", "chronometer", "stoppuhr"],
            configHint: "{\"auto_start\":false}"
        ),
        WebAppPresetInfo(
            key: "timer",
            title: "Countdown Timer",
            subtitle: "SVG ring, presets, Stark chime",
            symbolName: "timer",
            defaultWidth: 340.0,
            defaultHeight: 460.0,
            aliases: ["countdown", "countdown_timer", "kitchen_timer", "egg_timer", "eieruhr", "wecker"],
            configHint: "{\"minutes\":5,\"seconds\":0,\"label\":\"Focus\",\"auto_start\":false}"
        ),
        WebAppPresetInfo(
            key: "pomodoro",
            title: "Pomodoro Focus",
            subtitle: "25/5/15m cycles & dots",
            symbolName: "flame.fill",
            defaultWidth: 340.0,
            defaultHeight: 460.0,
            aliases: ["pomo", "focus_timer", "study_timer", "pomodoro_timer", "fokus"],
            configHint: "{\"focus_min\":25,\"short_min\":5,\"long_min\":15,\"auto_start\":false}"
        ),
        WebAppPresetInfo(
            key: "calculator",
            title: "Stark Calculator",
            subtitle: "Standard, Scientific & Tape",
            symbolName: "plus.forwardslash.minus",
            defaultWidth: 340.0,
            defaultHeight: 490.0,
            aliases: ["calc", "scientific_calculator", "math", "taschenrechner", "rechner"],
            configHint: "{\"expression\":\"\"}"
        ),
        WebAppPresetInfo(
            key: "counter",
            title: "Tally & Scoreboard",
            subtitle: "Multi-player counters",
            symbolName: "number.square.fill",
            defaultWidth: 340.0,
            defaultHeight: 450.0,
            aliases: ["tally", "tally_counter", "scoreboard", "score", "scores", "zaehler", "zähler", "punkte"],
            configHint: "{\"counters\":[{\"name\":\"Player 1\",\"value\":0},{\"name\":\"Player 2\",\"value\":0}]}"
        ),
        WebAppPresetInfo(
            key: "coin_flip",
            title: "Coin & Spin Wheel",
            subtitle: "3D Coin + Decision Wheel",
            symbolName: "circle.dotted.circle",
            defaultWidth: 340.0,
            defaultHeight: 470.0,
            aliases: ["coin", "flip_coin", "heads_tails", "wheel", "spin_wheel", "spinner", "decision_wheel", "roulette", "muenze", "münze", "gluecksrad", "glücksrad"],
            configHint: "{\"mode\":\"coin\",\"options\":[\"Pizza\",\"Sushi\",\"Tacos\",\"Burgers\"],\"auto_spin\":false}"
        ),
        WebAppPresetInfo(
            key: "unit_converter",
            title: "Unit Converter",
            subtitle: "Length, Weight, Temp, FX",
            symbolName: "arrow.left.arrow.right.circle.fill",
            defaultWidth: 350.0,
            defaultHeight: 470.0,
            aliases: ["converter", "units", "convert", "currency", "currency_converter", "umrechner", "einheiten", "waehrung", "währung"],
            configHint: "{\"category\":\"length\",\"value\":1,\"from\":\"km\",\"to\":\"mi\"}"
        ),
        WebAppPresetInfo(
            key: "metronome",
            title: "BPM Metronome",
            subtitle: "40–240 BPM, Tap Tempo",
            symbolName: "metronome.fill",
            defaultWidth: 340.0,
            defaultHeight: 440.0,
            aliases: ["bpm", "tempo", "beat", "click_track", "metronom"],
            configHint: "{\"bpm\":120,\"beats\":4,\"auto_start\":false}"
        ),
        WebAppPresetInfo(
            key: "notepad",
            title: "Checklist & Notes",
            subtitle: "To-Do progress & Scratchpad",
            symbolName: "checklist",
            defaultWidth: 350.0,
            defaultHeight: 470.0,
            aliases: ["notes", "note", "scratchpad", "todo", "to_do", "checklist", "tasks", "notizen", "notizblock", "checkliste"],
            configHint: "{\"mode\":\"checklist\",\"items\":[\"Review mission brief\"],\"text\":\"\"}"
        )
    ]

    static var allPresetKeys: [String] {
        catalog.map { $0.key }
    }

    /// Resolves a preset key or natural EN/DE alias (e.g. `"d20"`, `"stoppuhr"`, `"wheel"`, `"todo"`) to its canonical key.
    static func resolvePresetKey(_ raw: String) -> String? {
        let norm = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
        guard !norm.isEmpty else { return nil }
        if let exact = catalog.first(where: { $0.key == norm }) {
            return exact.key
        }
        for item in catalog {
            if item.aliases.contains(norm) {
                return item.key
            }
        }
        for item in catalog {
            if norm.contains(item.key) {
                return item.key
            }
        }
        return nil
    }

    static func presetInfo(for raw: String) -> WebAppPresetInfo? {
        guard let key = resolvePresetKey(raw) else { return nil }
        return catalog.first(where: { $0.key == key })
    }

    // MARK: - HTML Sanitization, Config Injection & Strict Offline CSP Wrapper

    /// Validates and escapes optional `config_json` for safe inline `window.__JARVIS_CONFIG__` injection.
    static func sanitizeConfigJson(_ raw: String?) -> String {
        guard let raw else { return "{}" }
        let trimmed = VisualOverlayParser.stripCodeFences(raw).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              let data = trimmed.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data),
              (parsed is [String: Any] || parsed is [Any]),
              let canonical = try? JSONSerialization.data(withJSONObject: parsed),
              var str = String(data: canonical, encoding: .utf8) else {
            return "{}"
        }
        str = str
            .replacingOccurrences(of: "</", with: "<\\/")
            .replacingOccurrences(of: "\u{2028}", with: "\\u2028")
            .replacingOccurrences(of: "\u{2029}", with: "\\u2029")
        return str
    }

    /// Strips dangerous/external-embedding tags (`<iframe>`, `<object>`, `<embed>`, `<base>`, `<meta http-equiv="refresh">`,
    /// custom CSP overrides, and external `<script src=...>`) and enforces the 128 KB UTF-8 cap.
    static func sanitizeRawHtml(_ rawHtml: String) -> String {
        var cleaned = VisualOverlayParser.stripCodeFences(rawHtml)
            .trimmingCharacters(in: .whitespacesAndNewlines)

        let patterns: [String] = [
            "(?is)<iframe\\b[^>]*>.*?<\\/iframe>",
            "(?is)<iframe\\b[^>]*\\/?>",
            "(?is)<object\\b[^>]*>.*?<\\/object>",
            "(?is)<object\\b[^>]*\\/?>",
            "(?is)<embed\\b[^>]*\\/?>",
            "(?is)<base\\b[^>]*\\/?>",
            "(?is)<meta\\b[^>]*http-equiv\\s*=\\s*[\"']?refresh[\"']?[^>]*\\/?>",
            "(?is)<meta\\b[^>]*http-equiv\\s*=\\s*[\"']?content-security-policy[\"']?[^>]*\\/?>",
            "(?is)<script\\b[^>]*\\bsrc\\s*=\\s*[^>]*>.*?<\\/script>",
            "(?is)<link\\b[^>]*\\bhref\\s*=\\s*[\"']?https?:[^>]*\\/?>"
        ]

        for pattern in patterns {
            if let regex = try? NSRegularExpression(pattern: pattern, options: []) {
                let nsRange = NSRange(cleaned.startIndex..<cleaned.endIndex, in: cleaned)
                cleaned = regex.stringByReplacingMatches(in: cleaned, options: [], range: nsRange, withTemplate: "")
            }
        }

        return truncateUtf8(cleaned, maxBytes: maxHtmlBytes)
    }

    /// Wraps raw HTML (preset or custom AI mini-app) with the strict offline CSP meta header,
    /// Stark dark-glass CSS tokens, and `window.__JARVIS_CONFIG__`.
    static func wrapDocument(
        rawHtml: String,
        accentHex: String = "#F0B44C",
        configJson: String? = nil
    ) -> String {
        let safeHtml = sanitizeRawHtml(rawHtml)
        let safeAccent = VisualOverlayHtmlBuilder.sanitizeHexColor(accentHex, fallback: "#F0B44C")
        let safeConfig = sanitizeConfigJson(configJson)
        let accentSoft = rgbaSoft(fromHex: safeAccent, alpha: 0.16)
        let accentGlow = rgbaSoft(fromHex: safeAccent, alpha: 0.36)

        let headInjection = """
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
        <meta http-equiv="Content-Security-Policy" content="\(strictOfflineCsp)">
        <script id="jarvis-config">window.__JARVIS_CONFIG__ = \(safeConfig);</script>
        <style id="jarvis-stark-base">
        :root {
            --accent: \(safeAccent);
            --accent-soft: \(accentSoft);
            --accent-glow: \(accentGlow);
            --bg: #080b12;
            --surface: rgba(255, 255, 255, 0.055);
            --surface-hi: rgba(255, 255, 255, 0.10);
            --border: rgba(255, 255, 255, 0.12);
            --text: rgba(255, 255, 255, 0.95);
            --muted: rgba(255, 255, 255, 0.58);
            --emerald: #34D399;
            --red: #F85757;
            --cyan: #52D6FC;
        }
        *, *::before, *::after { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
        html, body {
            margin: 0;
            padding: 0;
            width: 100%;
            min-height: 100%;
            background: transparent;
            color: var(--text);
            font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "SF Pro Text", system-ui, sans-serif;
            -webkit-font-smoothing: antialiased;
            touch-action: manipulation;
        }
        button, input, select, textarea { font-family: inherit; }
        </style>
        """

        let lower = safeHtml.lowercased()
        if lower.contains("<html") || lower.contains("<!doctype") {
            if let headRange = safeHtml.range(of: "<head>", options: .caseInsensitive) {
                var out = safeHtml
                out.insert(contentsOf: "\n\(headInjection)\n", at: headRange.upperBound)
                return out
            }
            if let htmlRange = safeHtml.range(of: "<html[^>]*>", options: [.regularExpression, .caseInsensitive]) {
                var out = safeHtml
                out.insert(contentsOf: "\n<head>\n\(headInjection)\n</head>\n", at: htmlRange.upperBound)
                return out
            }
        }

        return """
        <!DOCTYPE html>
        <html lang="en">
        <head>
        \(headInjection)
        </head>
        <body>
        \(safeHtml)
        </body>
        </html>
        """
    }

    /// Builds a complete sandboxed HTML document for one of the 10 built-in presets (accepting canonical keys or aliases).
    static func buildPresetHtml(
        key rawKey: String,
        accentHex: String = "#F0B44C",
        configJson: String? = nil
    ) -> String? {
        guard let canonical = resolvePresetKey(rawKey),
              let template = rawTemplate(forCanonicalKey: canonical) else {
            return nil
        }
        return wrapDocument(rawHtml: template, accentHex: accentHex, configJson: configJson)
    }

    /// Returns the raw template body for a canonical preset key (useful for storage & inspection).
    static func rawTemplate(forCanonicalKey key: String) -> String? {
        switch key {
        case "dice": return diceTemplate
        case "stopwatch": return stopwatchTemplate
        case "timer": return timerTemplate
        case "pomodoro": return pomodoroTemplate
        case "calculator": return calculatorTemplate
        case "counter": return counterTemplate
        case "coin_flip": return coinFlipTemplate
        case "unit_converter": return unitConverterTemplate
        case "metronome": return metronomeTemplate
        case "notepad": return notepadTemplate
        default: return nil
        }
    }

    private static func truncateUtf8(_ text: String, maxBytes: Int) -> String {
        let data = Data(text.utf8)
        guard data.count > maxBytes else { return text }
        var len = maxBytes
        while len > 0 {
            if let valid = String(data: data.prefix(len), encoding: .utf8) {
                return valid
            }
            len -= 1
        }
        return ""
    }

    private static func rgbaSoft(fromHex hex: String, alpha: Double) -> String {
        let clean = hex.trimmingCharacters(in: .whitespacesAndNewlines)
        guard clean.hasPrefix("#"), clean.count == 7,
              let val = UInt64(clean.dropFirst(), radix: 16) else {
            return String(format: "rgba(240, 180, 76, %.2f)", alpha)
        }
        let r = Int((val >> 16) & 0xFF)
        let g = Int((val >> 8) & 0xFF)
        let b = Int(val & 0xFF)
        return String(format: "rgba(%d, %d, %d, %.2f)", r, g, b, alpha)
    }

    // MARK: - Preset 1: Polyhedral Dice Roller (D4..D100, Adv/Dis, NdX+M, SVG dice, Nat 20/1 glow)

    private static let diceTemplate: String = #"""
<style>
.app { padding: 12px; display: flex; flex-direction: column; gap: 10px; min-height: 100vh; }
.chips { display: flex; flex-wrap: wrap; gap: 6px; }
.chip { flex: 1 0 40px; padding: 7px 6px; border-radius: 10px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 12px; font-weight: 700; cursor: pointer; text-align: center; transition: .15s; }
.chip.active { background: var(--accent); color: #090c14; border-color: var(--accent); box-shadow: 0 0 12px var(--accent-glow); }
.row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.ctrl { flex: 1; min-width: 118px; display: flex; align-items: center; justify-content: space-between; background: var(--surface); border: 1px solid var(--border); border-radius: 11px; padding: 6px 8px; }
.ctrl span.lbl { font-size: 10px; letter-spacing: .8px; text-transform: uppercase; color: var(--muted); font-weight: 700; }
.stepper { display: flex; align-items: center; gap: 6px; }
.step-btn { width: 26px; height: 26px; border-radius: 8px; border: 1px solid var(--border); background: var(--surface-hi); color: var(--text); font-size: 15px; font-weight: 700; cursor: pointer; }
.step-val { min-width: 24px; text-align: center; font-variant-numeric: tabular-nums; font-weight: 700; font-size: 13px; }
.adv-bar { display: flex; gap: 6px; }
.adv-btn { flex: 1; padding: 6px; border-radius: 9px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 11px; font-weight: 700; cursor: pointer; }
.adv-btn.active { background: var(--accent-soft); color: var(--accent); border-color: var(--accent); }
.stage { background: rgba(255,255,255,.035); border: 1px solid var(--border); border-radius: 14px; padding: 12px; display: flex; flex-direction: column; align-items: center; gap: 8px; min-height: 128px; justify-content: center; }
.dice-grid { display: flex; flex-wrap: wrap; gap: 8px; justify-content: center; }
.die-svg { width: 52px; height: 52px; transition: transform .22s; }
.die-svg.rolling { animation: tumble .32s ease-out; }
.die-svg.nat20 { filter: drop-shadow(0 0 10px #34D399); }
.die-svg.nat1 { filter: drop-shadow(0 0 10px #F85757); }
.die-svg.dropped { opacity: .35; }
@keyframes tumble { 0% { transform: scale(.72) rotate(-24deg); } 55% { transform: scale(1.12) rotate(14deg); } 100% { transform: scale(1) rotate(0); } }
.total-num { font-size: 30px; font-weight: 800; font-variant-numeric: tabular-nums; letter-spacing: .5px; }
.total-num.nat20 { color: var(--emerald); text-shadow: 0 0 16px rgba(52,211,153,.55); }
.total-num.nat1 { color: var(--red); text-shadow: 0 0 16px rgba(248,87,87,.55); }
.breakdown { font-size: 11px; color: var(--muted); text-align: center; font-family: ui-monospace, SFMono-Regular, monospace; }
.roll-btn { width: 100%; padding: 11px; border-radius: 12px; border: none; background: var(--accent); color: #090c14; font-size: 14px; font-weight: 800; letter-spacing: .8px; text-transform: uppercase; cursor: pointer; box-shadow: 0 4px 16px var(--accent-glow); }
.roll-btn:active { transform: scale(.98); }
.formula-row { display: flex; gap: 6px; }
.formula-in { flex: 1; background: var(--surface); border: 1px solid var(--border); border-radius: 10px; padding: 7px 10px; color: var(--text); font-size: 12px; font-family: ui-monospace, monospace; outline: none; }
.formula-go { padding: 7px 12px; border-radius: 10px; border: 1px solid var(--accent); background: var(--accent-soft); color: var(--accent); font-size: 11px; font-weight: 700; cursor: pointer; }
.hist { display: flex; flex-direction: column; gap: 4px; max-height: 92px; overflow-y: auto; }
.hist-item { display: flex; justify-content: space-between; font-size: 11px; padding: 4px 8px; border-radius: 8px; background: rgba(255,255,255,.03); color: var(--muted); font-family: ui-monospace, monospace; }
.hist-item strong { color: var(--text); }
</style>
<div class="app">
  <div class="chips" id="dieChips"></div>
  <div class="row">
    <div class="ctrl"><span class="lbl">Qty</span><div class="stepper"><button class="step-btn" id="qtyDec">−</button><span class="step-val" id="qtyVal">1</span><button class="step-btn" id="qtyInc">+</button></div></div>
    <div class="ctrl"><span class="lbl">Mod</span><div class="stepper"><button class="step-btn" id="modDec">−</button><span class="step-val" id="modVal">+0</span><button class="step-btn" id="modInc">+</button></div></div>
  </div>
  <div class="adv-bar" id="advBar">
    <button class="adv-btn" data-adv="dis">Disadv</button>
    <button class="adv-btn active" data-adv="normal">Normal</button>
    <button class="adv-btn" data-adv="adv">Adv</button>
  </div>
  <div class="stage">
    <div class="dice-grid" id="diceGrid"></div>
    <div class="total-num" id="totalNum">—</div>
    <div class="breakdown" id="breakdown">Tap Roll to cast</div>
  </div>
  <button class="roll-btn" id="rollBtn">Roll 1D20</button>
  <div class="formula-row">
    <input class="formula-in" id="formulaIn" placeholder="Custom: 2d6+3, 4d8-1">
    <button class="formula-go" id="formulaGo">Cast</button>
  </div>
  <div class="hist" id="hist"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var SIDES = [4,6,8,10,12,20,100];
  var sides = SIDES.indexOf(Number(cfg.sides)) >= 0 ? Number(cfg.sides) : 20;
  var count = Math.max(1, Math.min(12, Math.round(Number(cfg.count) || 1)));
  var mod = Math.max(-20, Math.min(20, Math.round(Number(cfg.modifier) || 0)));
  var adv = 'normal';
  if (cfg.advantage === true || String(cfg.advantage).toLowerCase().indexOf('adv') === 0) adv = 'adv';
  else if (String(cfg.advantage).toLowerCase().indexOf('dis') === 0) adv = 'dis';
  var history = [];

  var chipsEl = document.getElementById('dieChips');
  var qtyVal = document.getElementById('qtyVal');
  var modVal = document.getElementById('modVal');
  var advBar = document.getElementById('advBar');
  var diceGrid = document.getElementById('diceGrid');
  var totalNum = document.getElementById('totalNum');
  var breakdown = document.getElementById('breakdown');
  var rollBtn = document.getElementById('rollBtn');
  var histEl = document.getElementById('hist');

  function diePolygon(s, val, cls) {
    var shape = '<rect x="8" y="8" width="44" height="44" rx="10" fill="rgba(255,255,255,0.06)" stroke="var(--accent)" stroke-width="2.2"/>';
    if (s === 4) shape = '<polygon points="30,6 54,50 6,50" fill="rgba(255,255,255,0.06)" stroke="var(--accent)" stroke-width="2.2"/>';
    else if (s === 8) shape = '<polygon points="30,4 54,30 30,56 6,30" fill="rgba(255,255,255,0.06)" stroke="var(--accent)" stroke-width="2.2"/>';
    else if (s === 10 || s === 100) shape = '<polygon points="30,5 54,26 44,54 16,54 6,26" fill="rgba(255,255,255,0.06)" stroke="var(--accent)" stroke-width="2.2"/>';
    else if (s === 12) shape = '<polygon points="30,5 48,13 55,31 46,50 14,50 5,31 12,13" fill="rgba(255,255,255,0.06)" stroke="var(--accent)" stroke-width="2.2"/>';
    else if (s === 20) shape = '<polygon points="30,4 53,17 53,43 30,56 7,43 7,17" fill="rgba(255,255,255,0.07)" stroke="var(--accent)" stroke-width="2.2"/>';
    var txtColor = cls.indexOf('nat20') >= 0 ? '#34D399' : (cls.indexOf('nat1') >= 0 ? '#F85757' : '#FFFFFF');
    var fSize = String(val).length >= 3 ? 14 : 18;
    return '<svg class="die-svg rolling ' + cls + '" viewBox="0 0 60 60">' + shape +
      '<text x="30" y="36" text-anchor="middle" fill="' + txtColor + '" font-size="' + fSize + '" font-weight="800" font-family="ui-monospace,monospace">' + val + '</text></svg>';
  }

  function renderControls() {
    chipsEl.innerHTML = SIDES.map(function(s){
      return '<button class="chip ' + (s === sides ? 'active' : '') + '" data-s="' + s + '">D' + s + '</button>';
    }).join('');
    qtyVal.textContent = String(count);
    modVal.textContent = (mod >= 0 ? '+' : '') + mod;
    advBar.style.display = sides === 20 ? 'flex' : 'none';
    Array.prototype.forEach.call(advBar.querySelectorAll('.adv-btn'), function(b){
      b.classList.toggle('active', b.getAttribute('data-adv') === adv);
    });
    var tag = count + 'D' + sides + (mod !== 0 ? ((mod > 0 ? '+' : '') + mod) : '') + (sides === 20 && adv !== 'normal' ? (' · ' + adv.toUpperCase()) : '');
    rollBtn.textContent = 'Roll ' + tag;
  }

  function randDie(s) { return Math.floor(Math.random() * s) + 1; }

  function castRoll(customS, customC, customM, customAdv) {
    var s = customS || sides;
    var c = customC || count;
    var m = (typeof customM === 'number') ? customM : mod;
    var a = customAdv || (s === 20 ? adv : 'normal');
    var rolls = [];
    var droppedIndex = -1;
    if (s === 20 && c === 1 && a !== 'normal') {
      var r1 = randDie(20), r2 = randDie(20);
      rolls = [r1, r2];
      droppedIndex = a === 'adv' ? (r1 < r2 ? 0 : 1) : (r1 > r2 ? 0 : 1);
    } else {
      for (var i = 0; i < c; i++) rolls.push(randDie(s));
    }
    var keptSum = 0;
    var keptVals = [];
    for (var j = 0; j < rolls.length; j++) {
      if (j !== droppedIndex) { keptSum += rolls[j]; keptVals.push(rolls[j]); }
    }
    var total = keptSum + m;
    var isNat20 = (s === 20 && keptVals.length === 1 && keptVals[0] === 20);
    var isNat1 = (s === 20 && keptVals.length === 1 && keptVals[0] === 1);

    diceGrid.innerHTML = rolls.map(function(v, idx){
      var cls = '';
      if (idx === droppedIndex) cls = 'dropped';
      else if (s === 20 && v === 20) cls = 'nat20';
      else if (s === 20 && v === 1) cls = 'nat1';
      return diePolygon(s, v, cls);
    }).join('');

    totalNum.textContent = String(total);
    totalNum.className = 'total-num' + (isNat20 ? ' nat20' : (isNat1 ? ' nat1' : ''));
    var expr = c + 'd' + s + (m !== 0 ? ((m > 0 ? '+' : '') + m) : '');
    var note = isNat20 ? ' · NATURAL 20!' : (isNat1 ? ' · CRITICAL FAIL!' : '');
    breakdown.textContent = expr + ' → [' + rolls.join(', ') + ']' + (m !== 0 ? (' ' + (m > 0 ? '+' : '') + m) : '') + note;

    history.unshift({ expr: expr, total: total, detail: '[' + rolls.join(',') + ']' });
    if (history.length > 14) history.pop();
    histEl.innerHTML = history.map(function(h){
      return '<div class="hist-item"><span>' + h.expr + ' ' + h.detail + '</span><strong>' + h.total + '</strong></div>';
    }).join('');
  }

  chipsEl.addEventListener('click', function(e){
    var btn = e.target.closest('.chip');
    if (!btn) return;
    sides = Number(btn.getAttribute('data-s'));
    renderControls();
  });
  document.getElementById('qtyDec').onclick = function(){ count = Math.max(1, count - 1); renderControls(); };
  document.getElementById('qtyInc').onclick = function(){ count = Math.min(12, count + 1); renderControls(); };
  document.getElementById('modDec').onclick = function(){ mod = Math.max(-20, mod - 1); renderControls(); };
  document.getElementById('modInc').onclick = function(){ mod = Math.min(20, mod + 1); renderControls(); };
  advBar.addEventListener('click', function(e){
    var b = e.target.closest('.adv-btn');
    if (!b) return;
    adv = b.getAttribute('data-adv');
    renderControls();
  });
  rollBtn.onclick = function(){ castRoll(); };
  document.getElementById('formulaGo').onclick = function(){
    var raw = document.getElementById('formulaIn').value.trim().toLowerCase().replace(/\s+/g,'');
    var m = raw.match(/^(\d*)d(\d+)([+-]\d+)?$/);
    if (!m) { breakdown.textContent = 'Format: NdX+M (e.g. 2d6+3)'; return; }
    var c = Math.max(1, Math.min(12, Number(m[1] || 1)));
    var s = Math.max(2, Math.min(100, Number(m[2])));
    var mv = Math.max(-50, Math.min(50, Number(m[3] || 0)));
    castRoll(s, c, mv, 'normal');
  };

  renderControls();
  if (cfg.auto_roll) castRoll();
})();
</script>
"""#

    // MARK: - Preset 2: Precision Stopwatch (performance.now(), MM:SS.cc, Lap splits, fastest/slowest)

    private static let stopwatchTemplate: String = #"""
<style>
.app { padding: 14px; display: flex; flex-direction: column; gap: 12px; min-height: 100vh; }
.face { background: rgba(255,255,255,.04); border: 1px solid var(--border); border-radius: 16px; padding: 20px 12px; text-align: center; }
.digits { font-size: 42px; font-weight: 800; font-variant-numeric: tabular-nums; font-family: ui-monospace, SFMono-Regular, monospace; letter-spacing: 1px; color: var(--text); }
.digits span.cc { color: var(--accent); font-size: 30px; }
.sub { font-size: 11px; color: var(--muted); margin-top: 4px; font-family: ui-monospace, monospace; }
.btns { display: flex; gap: 8px; }
.btn { flex: 1; padding: 11px 8px; border-radius: 12px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 13px; font-weight: 700; cursor: pointer; }
.btn.primary { background: var(--accent); color: #090c14; border-color: var(--accent); box-shadow: 0 4px 14px var(--accent-glow); }
.btn.running { background: rgba(248,87,87,.2); border-color: var(--red); color: #FCA5A5; }
.btn:disabled { opacity: .35; cursor: default; }
.laps { flex: 1; display: flex; flex-direction: column; gap: 6px; overflow-y: auto; max-height: 210px; }
.lap { display: flex; justify-content: space-between; align-items: center; padding: 7px 10px; border-radius: 10px; background: var(--surface); border: 1px solid rgba(255,255,255,.06); font-size: 12px; font-family: ui-monospace, monospace; }
.lap.fast { border-color: rgba(52,211,153,.55); background: rgba(52,211,153,.1); }
.lap.slow { border-color: rgba(248,87,87,.55); background: rgba(248,87,87,.1); }
.badge { font-size: 9px; font-weight: 800; padding: 2px 5px; border-radius: 5px; text-transform: uppercase; margin-left: 6px; }
.badge.fast { background: var(--emerald); color: #06130d; }
.badge.slow { background: var(--red); color: #190707; }
</style>
<div class="app">
  <div class="face">
    <div class="digits" id="readout">00:00<span class="cc">.00</span></div>
    <div class="sub" id="lapLive">CURRENT LAP 00:00.00</div>
  </div>
  <div class="btns">
    <button class="btn primary" id="toggleBtn">Start</button>
    <button class="btn" id="lapBtn" disabled>Lap</button>
    <button class="btn" id="resetBtn">Reset</button>
  </div>
  <div class="laps" id="lapsEl"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var running = false, startTs = 0, elapsed = 0, lastLapTotal = 0, rafId = 0;
  var laps = [];

  var readout = document.getElementById('readout');
  var lapLive = document.getElementById('lapLive');
  var toggleBtn = document.getElementById('toggleBtn');
  var lapBtn = document.getElementById('lapBtn');
  var resetBtn = document.getElementById('resetBtn');
  var lapsEl = document.getElementById('lapsEl');

  function pad(n){ return n < 10 ? '0' + n : String(n); }
  function fmtParts(ms) {
    var totalCs = Math.floor(Math.max(0, ms) / 10);
    var cs = totalCs % 100;
    var totalSec = Math.floor(totalCs / 100);
    var sec = totalSec % 60;
    var min = Math.floor(totalSec / 60);
    return { main: pad(min) + ':' + pad(sec), cc: '.' + pad(cs) };
  }
  function fmt(ms) { var p = fmtParts(ms); return p.main + p.cc; }

  function renderClock(curMs) {
    var p = fmtParts(curMs);
    readout.innerHTML = p.main + '<span class="cc">' + p.cc + '</span>';
    lapLive.textContent = 'CURRENT LAP ' + fmt(curMs - lastLapTotal);
  }

  function tick() {
    if (!running) return;
    renderClock(elapsed + (performance.now() - startTs));
    rafId = requestAnimationFrame(tick);
  }

  function renderLaps() {
    if (!laps.length) { lapsEl.innerHTML = ''; return; }
    var fastIdx = -1, slowIdx = -1;
    if (laps.length >= 2) {
      var minS = Infinity, maxS = -1;
      for (var i = 0; i < laps.length; i++) {
        if (laps[i].split < minS) { minS = laps[i].split; fastIdx = i; }
        if (laps[i].split > maxS) { maxS = laps[i].split; slowIdx = i; }
      }
    }
    var html = '';
    for (var j = laps.length - 1; j >= 0; j--) {
      var isF = j === fastIdx, isS = j === slowIdx;
      var cls = isF ? ' fast' : (isS ? ' slow' : '');
      var badge = isF ? '<span class="badge fast">Fast</span>' : (isS ? '<span class="badge slow">Slow</span>' : '');
      html += '<div class="lap' + cls + '"><span>#' + (j + 1) + badge + '</span><span>+' + fmt(laps[j].split) + '</span><span>' + fmt(laps[j].total) + '</span></div>';
    }
    lapsEl.innerHTML = html;
  }

  function start() {
    if (running) return;
    running = true;
    startTs = performance.now();
    toggleBtn.textContent = 'Pause';
    toggleBtn.className = 'btn running';
    lapBtn.disabled = false;
    rafId = requestAnimationFrame(tick);
  }

  function pause() {
    if (!running) return;
    elapsed += performance.now() - startTs;
    running = false;
    cancelAnimationFrame(rafId);
    toggleBtn.textContent = 'Resume';
    toggleBtn.className = 'btn primary';
    renderClock(elapsed);
  }

  toggleBtn.onclick = function(){ running ? pause() : start(); };
  lapBtn.onclick = function(){
    var total = running ? (elapsed + (performance.now() - startTs)) : elapsed;
    if (total <= 0) return;
    laps.push({ split: total - lastLapTotal, total: total });
    lastLapTotal = total;
    renderLaps();
  };
  resetBtn.onclick = function(){
    running = false; cancelAnimationFrame(rafId);
    elapsed = 0; lastLapTotal = 0; laps = [];
    toggleBtn.textContent = 'Start';
    toggleBtn.className = 'btn primary';
    lapBtn.disabled = true;
    renderClock(0);
    renderLaps();
  };

  renderClock(0);
  if (cfg.auto_start) start();
})();
</script>
"""#

    // MARK: - Preset 3: Countdown Timer (SVG ring, 1/3/5/10/15/25m, custom H/M/S, +1m, Web Audio Stark chime)

    private static let timerTemplate: String = #"""
<style>
.app { padding: 12px; display: flex; flex-direction: column; gap: 10px; align-items: center; min-height: 100vh; }
.ring-wrap { position: relative; width: 176px; height: 176px; display: flex; align-items: center; justify-content: center; }
.ring-wrap svg { transform: rotate(-90deg); width: 176px; height: 176px; }
.ring-center { position: absolute; text-align: center; }
.t-lbl { font-size: 10px; letter-spacing: 1.2px; text-transform: uppercase; color: var(--accent); font-weight: 700; margin-bottom: 2px; max-width: 130px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.t-time { font-size: 31px; font-weight: 800; font-variant-numeric: tabular-nums; font-family: ui-monospace, monospace; }
.done-pulse { animation: pulse .7s infinite alternate; color: var(--emerald); }
@keyframes pulse { from { opacity: .65; } to { opacity: 1; text-shadow: 0 0 18px rgba(52,211,153,.7); } }
.presets { display: flex; flex-wrap: wrap; gap: 6px; width: 100%; }
.p-btn { flex: 1 0 46px; padding: 6px 4px; border-radius: 9px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 11px; font-weight: 700; cursor: pointer; }
.p-btn.active { border-color: var(--accent); background: var(--accent-soft); color: var(--accent); }
.custom { display: flex; gap: 6px; width: 100%; align-items: center; }
.c-box { flex: 1; display: flex; flex-direction: column; align-items: center; background: var(--surface); border: 1px solid var(--border); border-radius: 10px; padding: 4px; }
.c-box label { font-size: 9px; color: var(--muted); font-weight: 700; }
.c-box input { width: 100%; background: transparent; border: none; color: var(--text); text-align: center; font-size: 15px; font-weight: 700; font-family: ui-monospace, monospace; outline: none; }
.btns { display: flex; gap: 8px; width: 100%; }
.btn { flex: 1; padding: 10px 8px; border-radius: 12px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 13px; font-weight: 700; cursor: pointer; }
.btn.primary { background: var(--accent); color: #090c14; border-color: var(--accent); box-shadow: 0 4px 14px var(--accent-glow); }
</style>
<div class="app">
  <div class="ring-wrap">
    <svg viewBox="0 0 180 180">
      <circle cx="90" cy="90" r="78" fill="none" stroke="rgba(255,255,255,0.09)" stroke-width="9"/>
      <circle id="ringArc" cx="90" cy="90" r="78" fill="none" stroke="var(--accent)" stroke-width="9" stroke-linecap="round" stroke-dasharray="490.09" stroke-dashoffset="0"/>
    </svg>
    <div class="ring-center">
      <div class="t-lbl" id="lblEl">COUNTDOWN</div>
      <div class="t-time" id="timeEl">05:00</div>
    </div>
  </div>
  <div class="presets" id="presetsEl">
    <button class="p-btn" data-m="1">1m</button>
    <button class="p-btn" data-m="3">3m</button>
    <button class="p-btn active" data-m="5">5m</button>
    <button class="p-btn" data-m="10">10m</button>
    <button class="p-btn" data-m="15">15m</button>
    <button class="p-btn" data-m="25">25m</button>
  </div>
  <div class="custom">
    <div class="c-box"><label>HR</label><input id="inH" type="number" min="0" max="23" value="0"></div>
    <div class="c-box"><label>MIN</label><input id="inM" type="number" min="0" max="59" value="5"></div>
    <div class="c-box"><label>SEC</label><input id="inS" type="number" min="0" max="59" value="0"></div>
  </div>
  <div class="btns">
    <button class="btn primary" id="toggleBtn">Start</button>
    <button class="btn" id="plusMinBtn">+1m</button>
    <button class="btn" id="resetBtn">Reset</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var CIRC = 2 * Math.PI * 78;
  var initSec = 0;
  if (cfg.minutes) initSec += Math.max(0, Number(cfg.minutes)) * 60;
  if (cfg.seconds) initSec += Math.max(0, Number(cfg.seconds));
  if (initSec <= 0) initSec = 300;
  var totalMs = Math.round(initSec * 1000);
  var remainMs = totalMs;
  var running = false, endTs = 0, rafId = 0, finished = false;

  var ringArc = document.getElementById('ringArc');
  var timeEl = document.getElementById('timeEl');
  var lblEl = document.getElementById('lblEl');
  var toggleBtn = document.getElementById('toggleBtn');
  var inH = document.getElementById('inH'), inM = document.getElementById('inM'), inS = document.getElementById('inS');
  if (cfg.label) lblEl.textContent = String(cfg.label);

  function pad(n){ return n < 10 ? '0' + n : String(n); }
  function syncInputs(secTotal) {
    var s = Math.max(0, Math.round(secTotal));
    inH.value = Math.floor(s / 3600);
    inM.value = Math.floor((s % 3600) / 60);
    inS.value = s % 60;
  }
  function playChime() {
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      var ctx = new AC();
      [523.25, 659.25, 783.99, 1046.5].forEach(function(freq, i){
        var o = ctx.createOscillator(), g = ctx.createGain();
        o.type = 'sine'; o.frequency.value = freq;
        var t = ctx.currentTime + i * 0.14;
        g.gain.setValueAtTime(0.001, t);
        g.gain.exponentialRampToValueAtTime(0.18, t + 0.03);
        g.gain.exponentialRampToValueAtTime(0.0008, t + 0.55);
        o.connect(g); g.connect(ctx.destination);
        o.start(t); o.stop(t + 0.56);
      });
    } catch (e) {}
  }
  function render() {
    var sec = Math.ceil(Math.max(0, remainMs) / 1000);
    var h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
    timeEl.textContent = h > 0 ? (pad(h) + ':' + pad(m) + ':' + pad(s)) : (pad(m) + ':' + pad(s));
    timeEl.className = 't-time' + (finished ? ' done-pulse' : '');
    var frac = totalMs > 0 ? Math.max(0, Math.min(1, remainMs / totalMs)) : 0;
    ringArc.style.strokeDashoffset = String(CIRC * (1 - frac));
    ringArc.style.stroke = finished ? '#34D399' : 'var(--accent)';
  }
  function tick() {
    if (!running) return;
    remainMs = Math.max(0, endTs - performance.now());
    if (remainMs <= 0) {
      running = false; finished = true;
      toggleBtn.textContent = 'Start';
      render(); playChime();
      return;
    }
    render();
    rafId = requestAnimationFrame(tick);
  }
  function setDurationSec(sec) {
    running = false; cancelAnimationFrame(rafId); finished = false;
    totalMs = Math.max(1000, Math.round(sec * 1000));
    remainMs = totalMs;
    syncInputs(totalMs / 1000);
    toggleBtn.textContent = 'Start';
    render();
  }
  function readCustom() {
    var s = (Math.max(0, Number(inH.value) || 0) * 3600) + (Math.max(0, Number(inM.value) || 0) * 60) + Math.max(0, Number(inS.value) || 0);
    if (s > 0) setDurationSec(s);
  }
  function start() {
    if (remainMs <= 0) remainMs = totalMs;
    finished = false; running = true;
    endTs = performance.now() + remainMs;
    toggleBtn.textContent = 'Pause';
    rafId = requestAnimationFrame(tick);
  }
  function pause() {
    if (!running) return;
    remainMs = Math.max(0, endTs - performance.now());
    running = false; cancelAnimationFrame(rafId);
    toggleBtn.textContent = 'Resume';
    render();
  }

  toggleBtn.onclick = function(){ running ? pause() : start(); };
  document.getElementById('plusMinBtn').onclick = function(){
    remainMs += 60000; totalMs = Math.max(totalMs, remainMs);
    if (running) endTs += 60000;
    finished = false; render();
  };
  document.getElementById('resetBtn').onclick = function(){
    running = false; cancelAnimationFrame(rafId); finished = false;
    remainMs = totalMs; toggleBtn.textContent = 'Start'; render();
  };
  document.getElementById('presetsEl').addEventListener('click', function(e){
    var b = e.target.closest('.p-btn'); if (!b) return;
    Array.prototype.forEach.call(document.querySelectorAll('.p-btn'), function(x){ x.classList.remove('active'); });
    b.classList.add('active');
    setDurationSec(Number(b.getAttribute('data-m')) * 60);
  });
  [inH, inM, inS].forEach(function(inp){ inp.addEventListener('change', readCustom); });

  syncInputs(totalMs / 1000);
  render();
  if (cfg.auto_start) start();
})();
</script>
"""#

    // MARK: - Preset 4: Pomodoro Focus Timer (25/5/15m, SVG ring, session dots, Web Audio chime)

    private static let pomodoroTemplate: String = #"""
<style>
.app { padding: 12px; display: flex; flex-direction: column; gap: 11px; align-items: center; min-height: 100vh; }
.tabs { display: flex; gap: 6px; width: 100%; }
.tab { flex: 1; padding: 7px 4px; border-radius: 10px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 11px; font-weight: 700; cursor: pointer; }
.tab.active { background: var(--accent); color: #090c14; border-color: var(--accent); }
.ring-wrap { position: relative; width: 184px; height: 184px; display: flex; align-items: center; justify-content: center; }
.ring-wrap svg { transform: rotate(-90deg); width: 184px; height: 184px; }
.ring-mid { position: absolute; text-align: center; }
.mode-tag { font-size: 10px; font-weight: 800; letter-spacing: 1.4px; text-transform: uppercase; color: var(--accent); }
.clock { font-size: 36px; font-weight: 800; font-family: ui-monospace, monospace; font-variant-numeric: tabular-nums; margin-top: 2px; }
.dots { display: flex; gap: 8px; align-items: center; }
.dot { width: 12px; height: 12px; border-radius: 50%; border: 1.5px solid var(--accent); background: transparent; transition: .2s; }
.dot.done { background: var(--accent); box-shadow: 0 0 10px var(--accent-glow); }
.stat { font-size: 11px; color: var(--muted); }
.btns { display: flex; gap: 8px; width: 100%; }
.btn { flex: 1; padding: 10px; border-radius: 12px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 13px; font-weight: 700; cursor: pointer; }
.btn.primary { background: var(--accent); color: #090c14; border-color: var(--accent); box-shadow: 0 4px 14px var(--accent-glow); }
</style>
<div class="app">
  <div class="tabs" id="tabs">
    <button class="tab active" data-k="focus">Focus</button>
    <button class="tab" data-k="short">Short Break</button>
    <button class="tab" data-k="long">Long Break</button>
  </div>
  <div class="ring-wrap">
    <svg viewBox="0 0 190 190">
      <circle cx="95" cy="95" r="82" fill="none" stroke="rgba(255,255,255,0.09)" stroke-width="10"/>
      <circle id="arc" cx="95" cy="95" r="82" fill="none" stroke="var(--accent)" stroke-width="10" stroke-linecap="round" stroke-dasharray="515.22" stroke-dashoffset="0"/>
    </svg>
    <div class="ring-mid">
      <div class="mode-tag" id="modeTag">FOCUS</div>
      <div class="clock" id="clock">25:00</div>
    </div>
  </div>
  <div class="dots" id="dots"></div>
  <div class="stat" id="stat">Completed sessions: 0</div>
  <div class="btns">
    <button class="btn primary" id="toggleBtn">Start</button>
    <button class="btn" id="skipBtn">Skip</button>
    <button class="btn" id="resetBtn">Reset</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var CIRC = 2 * Math.PI * 82;
  var mins = {
    focus: Math.max(1, Math.min(90, Number(cfg.focus_min) || 25)),
    short: Math.max(1, Math.min(30, Number(cfg.short_min) || 5)),
    long: Math.max(1, Math.min(60, Number(cfg.long_min) || 15))
  };
  var mode = 'focus', completed = 0, running = false, endTs = 0, rafId = 0;
  var totalMs = mins.focus * 60000, remainMs = totalMs;

  var arc = document.getElementById('arc'), clock = document.getElementById('clock');
  var modeTag = document.getElementById('modeTag'), dotsEl = document.getElementById('dots');
  var statEl = document.getElementById('stat'), toggleBtn = document.getElementById('toggleBtn');

  function pad(n){ return n < 10 ? '0' + n : String(n); }
  function chime() {
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      var ctx = new AC();
      [440, 554.37, 659.25].forEach(function(f, i){
        var o = ctx.createOscillator(), g = ctx.createGain();
        o.type = 'triangle'; o.frequency.value = f;
        var t = ctx.currentTime + i * 0.16;
        g.gain.setValueAtTime(0.001, t);
        g.gain.exponentialRampToValueAtTime(0.16, t + 0.03);
        g.gain.exponentialRampToValueAtTime(0.0008, t + 0.48);
        o.connect(g); g.connect(ctx.destination); o.start(t); o.stop(t + 0.5);
      });
    } catch (e) {}
  }
  function switchMode(k) {
    running = false; cancelAnimationFrame(rafId);
    mode = k; totalMs = mins[k] * 60000; remainMs = totalMs;
    toggleBtn.textContent = 'Start';
    Array.prototype.forEach.call(document.querySelectorAll('.tab'), function(t){
      t.classList.toggle('active', t.getAttribute('data-k') === k);
    });
    modeTag.textContent = k === 'focus' ? 'FOCUS' : (k === 'short' ? 'SHORT BREAK' : 'LONG BREAK');
    render();
  }
  function advancePhase() {
    chime();
    if (mode === 'focus') {
      completed += 1;
      switchMode(completed % 4 === 0 ? 'long' : 'short');
    } else {
      switchMode('focus');
    }
  }
  function render() {
    var sec = Math.ceil(Math.max(0, remainMs) / 1000);
    clock.textContent = pad(Math.floor(sec / 60)) + ':' + pad(sec % 60);
    var frac = totalMs > 0 ? Math.max(0, Math.min(1, remainMs / totalMs)) : 0;
    arc.style.strokeDashoffset = String(CIRC * (1 - frac));
    arc.style.stroke = mode === 'focus' ? 'var(--accent)' : (mode === 'short' ? '#34D399' : '#52D6FC');
    var cycleDone = completed % 4;
    if (completed > 0 && cycleDone === 0 && mode === 'long') cycleDone = 4;
    var dHtml = '';
    for (var i = 0; i < 4; i++) dHtml += '<div class="dot ' + (i < cycleDone ? 'done' : '') + '"></div>';
    dotsEl.innerHTML = dHtml;
    statEl.textContent = 'Completed sessions: ' + completed;
  }
  function tick() {
    if (!running) return;
    remainMs = Math.max(0, endTs - performance.now());
    if (remainMs <= 0) { advancePhase(); return; }
    render();
    rafId = requestAnimationFrame(tick);
  }
  function start() {
    running = true; endTs = performance.now() + remainMs;
    toggleBtn.textContent = 'Pause';
    rafId = requestAnimationFrame(tick);
  }
  function pause() {
    remainMs = Math.max(0, endTs - performance.now());
    running = false; cancelAnimationFrame(rafId);
    toggleBtn.textContent = 'Resume'; render();
  }

  toggleBtn.onclick = function(){ running ? pause() : start(); };
  document.getElementById('skipBtn').onclick = function(){ advancePhase(); };
  document.getElementById('resetBtn').onclick = function(){ completed = 0; switchMode('focus'); };
  document.getElementById('tabs').addEventListener('click', function(e){
    var b = e.target.closest('.tab'); if (b) switchMode(b.getAttribute('data-k'));
  });

  render();
  if (cfg.auto_start) start();
})();
</script>
"""#

    // MARK: - Preset 5: Scientific & Standard Stark Calculator

    private static let calculatorTemplate: String = #"""
<style>
.app { padding: 10px; display: flex; flex-direction: column; gap: 8px; min-height: 100vh; }
.top { display: flex; justify-content: space-between; align-items: center; }
.seg { display: flex; gap: 4px; }
.seg button { padding: 4px 9px; border-radius: 8px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 10px; font-weight: 700; cursor: pointer; }
.seg button.active { background: var(--accent-soft); border-color: var(--accent); color: var(--accent); }
.screen { background: rgba(255,255,255,.04); border: 1px solid var(--border); border-radius: 13px; padding: 10px 12px; text-align: right; min-height: 76px; display: flex; flex-direction: column; justify-content: flex-end; gap: 3px; }
.expr { font-size: 13px; color: var(--muted); font-family: ui-monospace, monospace; word-break: break-all; min-height: 16px; }
.res { font-size: 28px; font-weight: 800; font-family: ui-monospace, monospace; font-variant-numeric: tabular-nums; word-break: break-all; }
.sci { display: grid; grid-template-columns: repeat(5, 1fr); gap: 5px; }
.sci.hidden { display: none; }
.pad { display: grid; grid-template-columns: repeat(4, 1fr); gap: 6px; }
.k { padding: 11px 4px; border-radius: 11px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 15px; font-weight: 700; cursor: pointer; }
.k.s { padding: 8px 2px; font-size: 12px; color: var(--cyan); }
.k.op { background: var(--accent-soft); border-color: rgba(255,255,255,.14); color: var(--accent); }
.k.eq { background: var(--accent); color: #090c14; border-color: var(--accent); font-weight: 800; }
.k.fn { color: #FCA5A5; }
.k:active { transform: scale(.96); }
.tape { max-height: 72px; overflow-y: auto; display: flex; flex-direction: column; gap: 4px; }
.tape-row { display: flex; justify-content: space-between; font-size: 11px; font-family: ui-monospace, monospace; color: var(--muted); padding: 4px 8px; border-radius: 7px; background: rgba(255,255,255,.03); cursor: pointer; }
.tape-row strong { color: var(--accent); }
</style>
<div class="app">
  <div class="top">
    <div class="seg"><button id="stdBtn">Standard</button><button id="sciBtn" class="active">Scientific</button></div>
    <button class="k s" id="clearTape" style="padding:4px 8px;color:var(--muted);">Clear Tape</button>
  </div>
  <div class="screen">
    <div class="expr" id="exprEl"></div>
    <div class="res" id="resEl">0</div>
  </div>
  <div class="sci" id="sciRow">
    <button class="k s" data-ins="sin(">sin</button>
    <button class="k s" data-ins="cos(">cos</button>
    <button class="k s" data-ins="tan(">tan</button>
    <button class="k s" data-ins="log(">log</button>
    <button class="k s" data-ins="√(">√</button>
    <button class="k s" data-ins="(">(</button>
    <button class="k s" data-ins=")">)</button>
    <button class="k s" data-ins="^">x^y</button>
    <button class="k s" data-ins="π">π</button>
    <button class="k s" data-ins="%">%</button>
  </div>
  <div class="pad">
    <button class="k fn" data-act="clear">C</button>
    <button class="k fn" data-act="back">⌫</button>
    <button class="k op" data-ins="%">%</button>
    <button class="k op" data-ins="÷">÷</button>
    <button class="k" data-ins="7">7</button>
    <button class="k" data-ins="8">8</button>
    <button class="k" data-ins="9">9</button>
    <button class="k op" data-ins="×">×</button>
    <button class="k" data-ins="4">4</button>
    <button class="k" data-ins="5">5</button>
    <button class="k" data-ins="6">6</button>
    <button class="k op" data-ins="-">−</button>
    <button class="k" data-ins="1">1</button>
    <button class="k" data-ins="2">2</button>
    <button class="k" data-ins="3">3</button>
    <button class="k op" data-ins="+">+</button>
    <button class="k" data-act="sign">±</button>
    <button class="k" data-ins="0">0</button>
    <button class="k" data-ins=".">.</button>
    <button class="k eq" data-act="eval">=</button>
  </div>
  <div class="tape" id="tapeEl"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var expr = typeof cfg.expression === 'string' ? cfg.expression : '';
  var tape = [];
  var exprEl = document.getElementById('exprEl'), resEl = document.getElementById('resEl');
  var tapeEl = document.getElementById('tapeEl'), sciRow = document.getElementById('sciRow');

  function safeEval(raw) {
    if (!raw || !raw.trim()) return 0;
    var s = raw.replace(/×/g, '*').replace(/÷/g, '/').replace(/−/g, '-').replace(/π/g, 'PI').replace(/√/g, 'sqrt').replace(/\s+/g, '');
    var tokens = [], i = 0;
    while (i < s.length) {
      var ch = s[i];
      if (/[0-9.]/.test(ch)) {
        var j = i; while (j < s.length && /[0-9.]/.test(s[j])) j++;
        tokens.push({ t: 'num', v: parseFloat(s.slice(i, j)) }); i = j;
      } else if (/[a-zA-Z]/.test(ch)) {
        var k = i; while (k < s.length && /[a-zA-Z]/.test(s[k])) k++;
        var w = s.slice(i, k);
        if (w === 'PI') tokens.push({ t: 'num', v: Math.PI });
        else tokens.push({ t: 'fn', v: w.toLowerCase() });
        i = k;
      } else if ('+-*/^()%'.indexOf(ch) >= 0) {
        tokens.push({ t: 'op', v: ch }); i++;
      } else { throw new Error('bad'); }
    }
    var pos = 0;
    function peek(){ return tokens[pos]; }
    function next(){ return tokens[pos++]; }
    function parseAdd() {
      var v = parseMul();
      while (peek() && peek().t === 'op' && (peek().v === '+' || peek().v === '-')) {
        var op = next().v; var r = parseMul();
        v = op === '+' ? v + r : v - r;
      }
      return v;
    }
    function parseMul() {
      var v = parsePow();
      while (peek() && peek().t === 'op' && (peek().v === '*' || peek().v === '/')) {
        var op = next().v; var r = parsePow();
        v = op === '*' ? v * r : v / r;
      }
      return v;
    }
    function parsePow() {
      var v = parseUnary();
      if (peek() && peek().t === 'op' && peek().v === '^') { next(); return Math.pow(v, parsePow()); }
      return v;
    }
    function parseUnary() {
      if (peek() && peek().t === 'op' && peek().v === '-') { next(); return -parseUnary(); }
      if (peek() && peek().t === 'op' && peek().v === '+') { next(); return parseUnary(); }
      var v = parsePrimary();
      while (peek() && peek().t === 'op' && peek().v === '%') { next(); v = v / 100; }
      return v;
    }
    function parsePrimary() {
      var tok = next();
      if (!tok) throw new Error('eof');
      if (tok.t === 'num') return tok.v;
      if (tok.t === 'op' && tok.v === '(') {
        var v = parseAdd();
        if (peek() && peek().t === 'op' && peek().v === ')') next();
        return v;
      }
      if (tok.t === 'fn') {
        var arg = parsePrimary();
        var rad = arg * Math.PI / 180;
        if (tok.v === 'sin') return Math.sin(rad);
        if (tok.v === 'cos') return Math.cos(rad);
        if (tok.v === 'tan') return Math.tan(rad);
        if (tok.v === 'sqrt') return Math.sqrt(arg);
        if (tok.v === 'log') return Math.log10 ? Math.log10(arg) : Math.log(arg) / Math.LN10;
        if (tok.v === 'ln') return Math.log(arg);
      }
      throw new Error('syntax');
    }
    var val = parseAdd();
    if (!isFinite(val)) throw new Error('nan');
    return Math.round(val * 1e10) / 1e10;
  }

  function refreshPreview() {
    exprEl.textContent = expr;
    if (!expr) { resEl.textContent = '0'; return; }
    try { resEl.textContent = String(safeEval(expr)); }
    catch (e) { /* incomplete expression */ }
  }
  function renderTape() {
    tapeEl.innerHTML = tape.map(function(row, idx){
      return '<div class="tape-row" data-idx="' + idx + '"><span>' + row.e + '</span><strong>= ' + row.r + '</strong></div>';
    }).join('');
  }
  function evaluateCommit() {
    if (!expr) return;
    try {
      var val = String(safeEval(expr));
      tape.unshift({ e: expr, r: val });
      if (tape.length > 12) tape.pop();
      expr = val;
      resEl.textContent = val;
      exprEl.textContent = '';
      renderTape();
    } catch (e) { resEl.textContent = 'Error'; }
  }

  document.querySelector('.app').addEventListener('click', function(e){
    var b = e.target.closest('button'); if (!b) return;
    var ins = b.getAttribute('data-ins');
    var act = b.getAttribute('data-act');
    if (ins) { expr += ins; refreshPreview(); }
    else if (act === 'clear') { expr = ''; refreshPreview(); }
    else if (act === 'back') { expr = expr.slice(0, -1); refreshPreview(); }
    else if (act === 'sign') { expr = expr.charAt(0) === '-' ? expr.slice(1) : ('-' + expr); refreshPreview(); }
    else if (act === 'eval') { evaluateCommit(); }
  });
  tapeEl.addEventListener('click', function(e){
    var row = e.target.closest('.tape-row'); if (!row) return;
    var idx = Number(row.getAttribute('data-idx'));
    if (tape[idx]) { expr = tape[idx].r; refreshPreview(); }
  });
  document.getElementById('stdBtn').onclick = function(){
    sciRow.classList.add('hidden');
    document.getElementById('stdBtn').classList.add('active');
    document.getElementById('sciBtn').classList.remove('active');
  };
  document.getElementById('sciBtn').onclick = function(){
    sciRow.classList.remove('hidden');
    document.getElementById('sciBtn').classList.add('active');
    document.getElementById('stdBtn').classList.remove('active');
  };
  document.getElementById('clearTape').onclick = function(){ tape = []; renderTape(); };
  refreshPreview();
})();
</script>
"""#

    // MARK: - Preset 6: Multi-Tally Counter & Scoreboard

    private static let counterTemplate: String = #"""
<style>
.app { padding: 12px; display: flex; flex-direction: column; gap: 10px; min-height: 100vh; }
.summary { display: flex; justify-content: space-between; align-items: center; background: var(--surface); border: 1px solid var(--border); border-radius: 11px; padding: 7px 11px; font-size: 12px; }
.summary strong { color: var(--accent); font-family: ui-monospace, monospace; font-size: 14px; }
.reset-all { background: transparent; border: 1px solid var(--border); border-radius: 8px; color: var(--muted); font-size: 10px; font-weight: 700; padding: 4px 8px; cursor: pointer; }
.list { display: flex; flex-direction: column; gap: 8px; flex: 1; overflow-y: auto; }
.card { background: rgba(255,255,255,.045); border: 1px solid var(--border); border-radius: 13px; padding: 10px; display: flex; flex-direction: column; gap: 8px; }
.card-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.name { font-size: 13px; font-weight: 700; color: var(--text); flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.score { font-size: 24px; font-weight: 800; font-family: ui-monospace, monospace; font-variant-numeric: tabular-nums; color: var(--accent); }
.del { width: 22px; height: 22px; border-radius: 50%; border: none; background: rgba(255,255,255,.08); color: var(--muted); font-size: 12px; cursor: pointer; }
.acts { display: flex; gap: 6px; }
.act { flex: 1; padding: 7px 4px; border-radius: 9px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 12px; font-weight: 700; cursor: pointer; }
.act.hi { background: var(--accent); color: #090c14; border-color: var(--accent); }
.add-row { display: flex; gap: 6px; }
.add-in { flex: 1; background: var(--surface); border: 1px solid var(--border); border-radius: 10px; padding: 8px 10px; color: var(--text); font-size: 12px; outline: none; }
.add-btn { padding: 8px 13px; border-radius: 10px; border: none; background: var(--accent); color: #090c14; font-size: 12px; font-weight: 800; cursor: pointer; }
</style>
<div class="app">
  <div class="summary"><span>Total: <strong id="sumVal">0</strong></span><button class="reset-all" id="resetAll">Reset All</button></div>
  <div class="list" id="list"></div>
  <div class="add-row">
    <input class="add-in" id="newName" placeholder="Add counter / player...">
    <button class="add-btn" id="addBtn">+ Add</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var counters = [];
  if (Array.isArray(cfg.counters) && cfg.counters.length) {
    cfg.counters.forEach(function(item, i){
      if (typeof item === 'string') counters.push({ name: item, value: 0 });
      else if (item && typeof item === 'object') counters.push({ name: String(item.name || ('Counter ' + (i + 1))), value: Number(item.value) || 0 });
    });
  }
  if (!counters.length) counters = [{ name: 'Player 1', value: 0 }, { name: 'Player 2', value: 0 }];

  var listEl = document.getElementById('list'), sumVal = document.getElementById('sumVal'), newName = document.getElementById('newName');

  function esc(s) { return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }
  function render() {
    var sum = 0;
    listEl.innerHTML = counters.map(function(c, i){
      sum += c.value;
      return '<div class="card" data-i="' + i + '">' +
        '<div class="card-top"><span class="name">' + esc(c.name) + '</span><span class="score">' + c.value + '</span>' +
        (counters.length > 1 ? '<button class="del" data-op="del">×</button>' : '') + '</div>' +
        '<div class="acts"><button class="act" data-op="dec">−1</button><button class="act hi" data-op="inc">+1</button><button class="act" data-op="p5">+5</button><button class="act" data-op="zero">Reset</button></div></div>';
    }).join('');
    sumVal.textContent = String(sum);
  }
  listEl.addEventListener('click', function(e){
    var btn = e.target.closest('button'); if (!btn) return;
    var card = btn.closest('.card'); if (!card) return;
    var i = Number(card.getAttribute('data-i')), op = btn.getAttribute('data-op');
    if (op === 'dec') counters[i].value -= 1;
    else if (op === 'inc') counters[i].value += 1;
    else if (op === 'p5') counters[i].value += 5;
    else if (op === 'zero') counters[i].value = 0;
    else if (op === 'del' && counters.length > 1) counters.splice(i, 1);
    render();
  });
  function addCounter() {
    var name = newName.value.trim() || ('Counter ' + (counters.length + 1));
    counters.push({ name: name, value: 0 });
    newName.value = ''; render();
  }
  document.getElementById('addBtn').onclick = addCounter;
  newName.addEventListener('keydown', function(e){ if (e.key === 'Enter') addCounter(); });
  document.getElementById('resetAll').onclick = function(){ counters.forEach(function(c){ c.value = 0; }); render(); };
  render();
})();
</script>
"""#

    // MARK: - Preset 7: Coin Flip (3D coin + stats) & Animated SVG Decision Spin Wheel

    private static let coinFlipTemplate: String = #"""
<style>
.app { padding: 12px; display: flex; flex-direction: column; gap: 10px; align-items: center; min-height: 100vh; }
.tabs { display: flex; gap: 6px; width: 100%; }
.tab { flex: 1; padding: 7px; border-radius: 10px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 12px; font-weight: 700; cursor: pointer; }
.tab.active { background: var(--accent); color: #090c14; border-color: var(--accent); }
.pane { width: 100%; display: flex; flex-direction: column; align-items: center; gap: 10px; }
.pane.hidden { display: none; }
.coin-scene { width: 132px; height: 132px; perspective: 700px; margin: 10px 0; }
.coin { width: 100%; height: 100%; position: relative; transform-style: preserve-3d; transition: transform 1.05s cubic-bezier(.22,.85,.32,1); }
.face { position: absolute; inset: 0; border-radius: 50%; backface-visibility: hidden; display: flex; flex-direction: column; align-items: center; justify-content: center; border: 3px solid var(--accent); font-weight: 800; letter-spacing: 1px; box-shadow: inset 0 0 24px rgba(0,0,0,.45), 0 0 20px var(--accent-glow); }
.face.heads { background: radial-gradient(circle at 32% 28%, rgba(255,255,255,.22), var(--accent-soft) 45%, #111827 100%); color: var(--accent); }
.face.tails { transform: rotateY(180deg); background: radial-gradient(circle at 32% 28%, rgba(82,214,252,.22), rgba(82,214,252,.12) 45%, #0f172a 100%); border-color: var(--cyan); color: var(--cyan); }
.face .big { font-size: 32px; }
.face .sm { font-size: 11px; margin-top: 2px; }
.result-banner { font-size: 16px; font-weight: 800; color: var(--text); min-height: 22px; text-align: center; }
.stats { width: 100%; display: flex; justify-content: space-around; background: var(--surface); border: 1px solid var(--border); border-radius: 11px; padding: 8px; font-size: 11px; font-family: ui-monospace, monospace; color: var(--muted); }
.stats strong { color: var(--text); }
.act-btn { width: 100%; padding: 11px; border-radius: 12px; border: none; background: var(--accent); color: #090c14; font-size: 14px; font-weight: 800; letter-spacing: .7px; text-transform: uppercase; cursor: pointer; box-shadow: 0 4px 16px var(--accent-glow); }
.wheel-wrap { position: relative; width: 210px; height: 210px; }
.pointer { position: absolute; top: -6px; left: 50%; transform: translateX(-50%); width: 0; height: 0; border-left: 9px solid transparent; border-right: 9px solid transparent; border-top: 16px solid var(--accent); z-index: 3; filter: drop-shadow(0 2px 6px rgba(0,0,0,.8)); }
#wheelSvg { width: 210px; height: 210px; transition: transform 3.1s cubic-bezier(.12,.82,.18,1); }
.opt-in { width: 100%; background: var(--surface); border: 1px solid var(--border); border-radius: 10px; padding: 7px 9px; color: var(--text); font-size: 11px; outline: none; }
</style>
<div class="app">
  <div class="tabs">
    <button class="tab active" id="tabCoin">Coin Flip</button>
    <button class="tab" id="tabWheel">Spin Wheel</button>
  </div>
  <div class="pane" id="paneCoin">
    <div class="coin-scene"><div class="coin" id="coinEl">
      <div class="face heads"><div class="big">H</div><div class="sm">HEADS</div></div>
      <div class="face tails"><div class="big">T</div><div class="sm">TAILS</div></div>
    </div></div>
    <div class="result-banner" id="coinRes">Tap Flip Coin</div>
    <button class="act-btn" id="flipBtn">Flip Coin</button>
    <div class="stats" id="coinStats"><span>Heads: <strong>0</strong></span><span>Tails: <strong>0</strong></span><span>Total: <strong>0</strong></span></div>
  </div>
  <div class="pane hidden" id="paneWheel">
    <div class="wheel-wrap">
      <div class="pointer"></div>
      <svg id="wheelSvg" viewBox="0 0 220 220"></svg>
    </div>
    <div class="result-banner" id="wheelRes">Ready to spin</div>
    <button class="act-btn" id="spinBtn">Spin Wheel</button>
    <input class="opt-in" id="optIn" placeholder="Options separated by commas...">
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var coinRot = 0, heads = 0, tails = 0;
  var wheelRot = 0, spinning = false;
  var COLORS = ['#F0B44C','#52D6FC','#34D399','#F472B6','#A78BFA','#FB923C','#F85757','#38BDF8'];
  var options = (Array.isArray(cfg.options) && cfg.options.length >= 2) ? cfg.options.map(String) : ['Option A', 'Option B', 'Option C', 'Option D'];

  var tabCoin = document.getElementById('tabCoin'), tabWheel = document.getElementById('tabWheel');
  var paneCoin = document.getElementById('paneCoin'), paneWheel = document.getElementById('paneWheel');
  var coinEl = document.getElementById('coinEl'), coinRes = document.getElementById('coinRes'), coinStats = document.getElementById('coinStats');
  var wheelSvg = document.getElementById('wheelSvg'), wheelRes = document.getElementById('wheelRes'), optIn = document.getElementById('optIn');
  optIn.value = options.join(', ');

  function setMode(m) {
    var isW = m === 'wheel';
    tabCoin.classList.toggle('active', !isW); tabWheel.classList.toggle('active', isW);
    paneCoin.classList.toggle('hidden', isW); paneWheel.classList.toggle('hidden', !isW);
  }
  function flipCoin() {
    var isHeads = Math.random() < 0.5;
    coinRot += 1080 + (isHeads ? (360 - (coinRot % 360)) % 360 : (540 - (coinRot % 360)) % 360);
    coinEl.style.transform = 'rotateY(' + coinRot + 'deg)';
    coinRes.textContent = 'Flipping...';
    setTimeout(function(){
      if (isHeads) heads++; else tails++;
      var tot = heads + tails;
      coinRes.textContent = isHeads ? 'HEADS' : 'TAILS';
      coinStats.innerHTML = '<span>Heads: <strong>' + heads + '</strong> (' + Math.round(heads * 100 / tot) + '%)</span><span>Tails: <strong>' + tails + '</strong> (' + Math.round(tails * 100 / tot) + '%)</span>';
    }, 980);
  }
  function drawWheel() {
    var n = Math.max(2, options.length), cx = 110, cy = 110, r = 102;
    var step = (Math.PI * 2) / n, html = '';
    for (var i = 0; i < n; i++) {
      var a1 = -Math.PI / 2 + i * step, a2 = a1 + step, mid = (a1 + a2) / 2;
      var x1 = cx + r * Math.cos(a1), y1 = cy + r * Math.sin(a1);
      var x2 = cx + r * Math.cos(a2), y2 = cy + r * Math.sin(a2);
      var large = step > Math.PI ? 1 : 0;
      var fill = COLORS[i % COLORS.length];
      html += '<path d="M ' + cx + ' ' + cy + ' L ' + x1.toFixed(1) + ' ' + y1.toFixed(1) + ' A ' + r + ' ' + r + ' 0 ' + large + ' 1 ' + x2.toFixed(1) + ' ' + y2.toFixed(1) + ' Z" fill="' + fill + '" fill-opacity="0.82" stroke="#080b12" stroke-width="2"/>';
      var tx = cx + (r * 0.62) * Math.cos(mid), ty = cy + (r * 0.62) * Math.sin(mid);
      var deg = (mid * 180 / Math.PI);
      var lbl = options[i].length > 11 ? options[i].slice(0, 10) + '…' : options[i];
      html += '<text x="' + tx.toFixed(1) + '" y="' + ty.toFixed(1) + '" fill="#080b12" font-size="11" font-weight="800" text-anchor="middle" dominant-baseline="middle" transform="rotate(' + deg.toFixed(1) + ' ' + tx.toFixed(1) + ' ' + ty.toFixed(1) + ')">' + lbl.replace(/</g,'') + '</text>';
    }
    html += '<circle cx="110" cy="110" r="14" fill="#080b12" stroke="var(--accent)" stroke-width="2.5"/>';
    wheelSvg.innerHTML = html;
  }
  function spinWheel() {
    if (spinning) return;
    spinning = true;
    var n = options.length;
    var winIdx = Math.floor(Math.random() * n);
    var sliceDeg = 360 / n;
    var targetAngle = 360 - (winIdx * sliceDeg + sliceDeg / 2);
    var delta = 1440 + ((targetAngle - (wheelRot % 360) + 360) % 360);
    wheelRot += delta;
    wheelSvg.style.transform = 'rotate(' + wheelRot + 'deg)';
    wheelRes.textContent = 'Spinning...';
    setTimeout(function(){
      spinning = false;
      wheelRes.textContent = 'Winner: ' + options[winIdx];
    }, 3150);
  }

  tabCoin.onclick = function(){ setMode('coin'); };
  tabWheel.onclick = function(){ setMode('wheel'); };
  document.getElementById('flipBtn').onclick = flipCoin;
  document.getElementById('spinBtn').onclick = spinWheel;
  optIn.addEventListener('change', function(){
    var parsed = optIn.value.split(',').map(function(s){ return s.trim(); }).filter(Boolean);
    if (parsed.length >= 2) { options = parsed.slice(0, 12); drawWheel(); }
  });

  drawWheel();
  var initMode = String(cfg.mode || '').toLowerCase().indexOf('wheel') >= 0 ? 'wheel' : 'coin';
  setMode(initMode);
  if (cfg.auto_spin) { initMode === 'wheel' ? spinWheel() : flipCoin(); }
})();
</script>
"""#

    // MARK: - Preset 8: Two-Way Unit & Currency Converter

    private static let unitConverterTemplate: String = #"""
<style>
.app { padding: 12px; display: flex; flex-direction: column; gap: 10px; min-height: 100vh; }
.cats { display: flex; flex-wrap: wrap; gap: 5px; }
.cat { padding: 5px 9px; border-radius: 9px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 11px; font-weight: 700; cursor: pointer; }
.cat.active { background: var(--accent); color: #090c14; border-color: var(--accent); }
.box { background: rgba(255,255,255,.045); border: 1px solid var(--border); border-radius: 13px; padding: 10px; display: flex; flex-direction: column; gap: 7px; }
.box-top { display: flex; justify-content: space-between; align-items: center; }
.box-top span { font-size: 10px; text-transform: uppercase; letter-spacing: .9px; color: var(--muted); font-weight: 700; }
.box-top select { background: #111827; color: var(--accent); border: 1px solid var(--border); border-radius: 8px; padding: 4px 8px; font-size: 12px; font-weight: 700; outline: none; }
.val-in { width: 100%; background: transparent; border: none; color: var(--text); font-size: 26px; font-weight: 800; font-family: ui-monospace, monospace; outline: none; }
.swap-wrap { display: flex; justify-content: center; margin: -4px 0; }
.swap-btn { width: 36px; height: 36px; border-radius: 50%; border: 1px solid var(--accent); background: var(--accent-soft); color: var(--accent); font-size: 16px; font-weight: 800; cursor: pointer; }
.note { font-size: 11px; color: var(--muted); text-align: center; font-family: ui-monospace, monospace; }
</style>
<div class="app">
  <div class="cats" id="catsEl"></div>
  <div class="box">
    <div class="box-top"><span>From</span><select id="fromSel"></select></div>
    <input class="val-in" id="fromVal" type="number" step="any" value="1">
  </div>
  <div class="swap-wrap"><button class="swap-btn" id="swapBtn">⇅</button></div>
  <div class="box">
    <div class="box-top"><span>To</span><select id="toSel"></select></div>
    <input class="val-in" id="toVal" type="number" step="any" value="0">
  </div>
  <div class="note" id="noteEl"></div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var DATA = {
    length: { label: 'Length', units: { m: 1, km: 1000, cm: 0.01, mm: 0.001, mi: 1609.344, yd: 0.9144, ft: 0.3048, in: 0.0254 } },
    weight: { label: 'Weight', units: { kg: 1, g: 0.001, mg: 0.000001, lb: 0.45359237, oz: 0.028349523, t: 1000 } },
    temp: { label: 'Temp', units: { C: 1, F: 1, K: 1 } },
    speed: { label: 'Speed', units: { 'km/h': 1/3.6, 'm/s': 1, mph: 0.44704, kn: 0.514444 } },
    volume: { label: 'Volume', units: { L: 1, mL: 0.001, gal: 3.7854118, qt: 0.946353, cup: 0.236588, floz: 0.0295735 } },
    data: { label: 'Data', units: { B: 1, KB: 1024, MB: 1048576, GB: 1073741824, TB: 1099511627776 } },
    currency: { label: 'FX', units: { EUR: 1.0, USD: 0.92, GBP: 1.17, JPY: 0.0061, CHF: 1.05 } }
  };
  var cat = DATA[String(cfg.category || '').toLowerCase()] ? String(cfg.category).toLowerCase() : 'length';
  var catsEl = document.getElementById('catsEl'), fromSel = document.getElementById('fromSel'), toSel = document.getElementById('toSel');
  var fromVal = document.getElementById('fromVal'), toVal = document.getElementById('toVal'), noteEl = document.getElementById('noteEl');

  function convertVal(v, uFrom, uTo, cKey) {
    if (!isFinite(v)) return 0;
    if (cKey === 'temp') {
      var c = uFrom === 'C' ? v : (uFrom === 'F' ? (v - 32) * 5 / 9 : v - 273.15);
      return uTo === 'C' ? c : (uTo === 'F' ? c * 9 / 5 + 32 : c + 273.15);
    }
    var u = DATA[cKey].units;
    return (v * u[uFrom]) / u[uTo];
  }
  function fmt(n) { return String(Math.round(n * 1e6) / 1e6); }
  function updateNote() {
    var one = convertVal(1, fromSel.value, toSel.value, cat);
    noteEl.textContent = '1 ' + fromSel.value + ' = ' + fmt(one) + ' ' + toSel.value + (cat === 'currency' ? ' (offline ref FX)' : '');
  }
  function calcForward() {
    var v = parseFloat(fromVal.value);
    toVal.value = isFinite(v) ? fmt(convertVal(v, fromSel.value, toSel.value, cat)) : '';
    updateNote();
  }
  function calcBackward() {
    var v = parseFloat(toVal.value);
    fromVal.value = isFinite(v) ? fmt(convertVal(v, toSel.value, fromSel.value, cat)) : '';
    updateNote();
  }
  function loadCat(k, initFrom, initTo) {
    cat = k;
    catsEl.innerHTML = Object.keys(DATA).map(function(key){
      return '<button class="cat ' + (key === cat ? 'active' : '') + '" data-k="' + key + '">' + DATA[key].label + '</button>';
    }).join('');
    var keys = Object.keys(DATA[cat].units);
    var opts = keys.map(function(u){ return '<option value="' + u + '">' + u + '</option>'; }).join('');
    fromSel.innerHTML = opts; toSel.innerHTML = opts;
    fromSel.value = (initFrom && keys.indexOf(initFrom) >= 0) ? initFrom : keys[0];
    toSel.value = (initTo && keys.indexOf(initTo) >= 0) ? initTo : (keys[1] || keys[0]);
    calcForward();
  }

  catsEl.addEventListener('click', function(e){
    var b = e.target.closest('.cat'); if (b) loadCat(b.getAttribute('data-k'));
  });
  fromVal.addEventListener('input', calcForward);
  toVal.addEventListener('input', calcBackward);
  fromSel.addEventListener('change', calcForward);
  toSel.addEventListener('change', calcForward);
  document.getElementById('swapBtn').onclick = function(){
    var tmp = fromSel.value; fromSel.value = toSel.value; toSel.value = tmp; calcForward();
  };
  if (typeof cfg.value === 'number' || (typeof cfg.value === 'string' && cfg.value !== '')) fromVal.value = String(cfg.value);
  loadCat(cat, cfg.from, cfg.to);
})();
</script>
"""#

    // MARK: - Preset 9: BPM Metronome (40..240 BPM, Tap Tempo, 2/4..6/8, pulsing beat dots, Web Audio clicks)

    private static let metronomeTemplate: String = #"""
<style>
.app { padding: 14px; display: flex; flex-direction: column; gap: 12px; align-items: center; min-height: 100vh; }
.bpm-box { text-align: center; }
.bpm-num { font-size: 52px; font-weight: 800; font-family: ui-monospace, monospace; font-variant-numeric: tabular-nums; line-height: 1; }
.bpm-tag { font-size: 11px; letter-spacing: 1.5px; color: var(--accent); font-weight: 700; margin-top: 4px; }
.dots { display: flex; gap: 10px; justify-content: center; padding: 6px 0; }
.b-dot { width: 16px; height: 16px; border-radius: 50%; background: rgba(255,255,255,.12); border: 1.5px solid var(--border); transition: transform .08s, background .08s; }
.b-dot.on { background: var(--cyan); border-color: var(--cyan); transform: scale(1.25); box-shadow: 0 0 12px rgba(82,214,252,.7); }
.b-dot.accent { background: var(--accent); border-color: var(--accent); transform: scale(1.38); box-shadow: 0 0 14px var(--accent-glow); }
.slider-row { display: flex; align-items: center; gap: 8px; width: 100%; }
.adj { width: 34px; height: 32px; border-radius: 9px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 12px; font-weight: 700; cursor: pointer; }
input[type=range] { flex: 1; accent-color: var(--accent); }
.sigs { display: flex; gap: 6px; width: 100%; }
.sig { flex: 1; padding: 6px; border-radius: 9px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 11px; font-weight: 700; cursor: pointer; }
.sig.active { background: var(--accent-soft); border-color: var(--accent); color: var(--accent); }
.btns { display: flex; gap: 8px; width: 100%; }
.btn { flex: 1; padding: 11px; border-radius: 12px; border: 1px solid var(--border); background: var(--surface); color: var(--text); font-size: 13px; font-weight: 800; cursor: pointer; }
.btn.primary { background: var(--accent); color: #090c14; border-color: var(--accent); box-shadow: 0 4px 14px var(--accent-glow); }
</style>
<div class="app">
  <div class="bpm-box">
    <div class="bpm-num" id="bpmNum">120</div>
    <div class="bpm-tag" id="tempoTag">ALLEGRO · BPM</div>
  </div>
  <div class="dots" id="dotsEl"></div>
  <div class="slider-row">
    <button class="adj" data-d="-5">−5</button>
    <button class="adj" data-d="-1">−1</button>
    <input id="bpmRange" type="range" min="40" max="240" value="120">
    <button class="adj" data-d="1">+1</button>
    <button class="adj" data-d="5">+5</button>
  </div>
  <div class="sigs" id="sigsEl">
    <button class="sig" data-b="2">2/4</button>
    <button class="sig" data-b="3">3/4</button>
    <button class="sig active" data-b="4">4/4</button>
    <button class="sig" data-b="5">5/4</button>
    <button class="sig" data-b="6">6/8</button>
  </div>
  <div class="btns">
    <button class="btn primary" id="playBtn">Start</button>
    <button class="btn" id="tapBtn">Tap Tempo</button>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var bpm = Math.max(40, Math.min(240, Math.round(Number(cfg.bpm) || 120)));
  var beats = [2,3,4,5,6].indexOf(Number(cfg.beats)) >= 0 ? Number(cfg.beats) : 4;
  var playing = false, beatIdx = 0, timerId = 0, audioCtx = null, taps = [];

  var bpmNum = document.getElementById('bpmNum'), tempoTag = document.getElementById('tempoTag');
  var bpmRange = document.getElementById('bpmRange'), dotsEl = document.getElementById('dotsEl');
  var playBtn = document.getElementById('playBtn');

  function tempoName(b) {
    if (b < 60) return 'LARGO'; if (b < 76) return 'ADAGIO'; if (b < 108) return 'ANDANTE';
    if (b < 120) return 'MODERATO'; if (b < 156) return 'ALLEGRO'; if (b < 176) return 'VIVACE'; return 'PRESTO';
  }
  function renderDots(activeIdx) {
    var html = '';
    for (var i = 0; i < beats; i++) {
      var cls = (i === activeIdx) ? (i === 0 ? ' accent' : ' on') : '';
      html += '<div class="b-dot' + cls + '"></div>';
    }
    dotsEl.innerHTML = html;
  }
  function syncUI() {
    bpmNum.textContent = String(bpm);
    bpmRange.value = String(bpm);
    tempoTag.textContent = tempoName(bpm) + ' · BPM';
    Array.prototype.forEach.call(document.querySelectorAll('.sig'), function(s){
      s.classList.toggle('active', Number(s.getAttribute('data-b')) === beats);
    });
    renderDots(-1);
  }
  function playClick(isAccent) {
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      if (!audioCtx) audioCtx = new AC();
      if (audioCtx.state === 'suspended') audioCtx.resume();
      var o = audioCtx.createOscillator(), g = audioCtx.createGain();
      o.type = 'triangle';
      o.frequency.value = isAccent ? 1280 : 880;
      var t = audioCtx.currentTime;
      g.gain.setValueAtTime(0.001, t);
      g.gain.exponentialRampToValueAtTime(isAccent ? 0.28 : 0.16, t + 0.005);
      g.gain.exponentialRampToValueAtTime(0.0008, t + 0.06);
      o.connect(g); g.connect(audioCtx.destination);
      o.start(t); o.stop(t + 0.065);
    } catch (e) {}
  }
  function step() {
    if (!playing) return;
    var idx = beatIdx % beats;
    renderDots(idx);
    playClick(idx === 0);
    beatIdx = (idx + 1) % beats;
    timerId = setTimeout(step, 60000 / bpm);
  }
  function start() {
    if (playing) return;
    playing = true; beatIdx = 0; playBtn.textContent = 'Stop'; step();
  }
  function stop() {
    playing = false; clearTimeout(timerId); playBtn.textContent = 'Start'; renderDots(-1);
  }

  playBtn.onclick = function(){ playing ? stop() : start(); };
  bpmRange.addEventListener('input', function(){ bpm = Number(bpmRange.value); syncUI(); });
  document.querySelectorAll('.adj').forEach(function(b){
    b.onclick = function(){ bpm = Math.max(40, Math.min(240, bpm + Number(b.getAttribute('data-d')))); syncUI(); };
  });
  document.getElementById('sigsEl').addEventListener('click', function(e){
    var b = e.target.closest('.sig'); if (!b) return;
    beats = Number(b.getAttribute('data-b')); beatIdx = 0; syncUI();
  });
  document.getElementById('tapBtn').onclick = function(){
    var now = performance.now();
    if (taps.length && now - taps[taps.length - 1] > 2200) taps = [];
    taps.push(now);
    if (taps.length > 6) taps.shift();
    if (taps.length >= 2) {
      var sum = 0;
      for (var i = 1; i < taps.length; i++) sum += (taps[i] - taps[i - 1]);
      bpm = Math.max(40, Math.min(240, Math.round(60000 / (sum / (taps.length - 1)))));
      syncUI();
    }
  };

  syncUI();
  if (cfg.auto_start) start();
})();
</script>
"""#

    // MARK: - Preset 10: Interactive To-Do Checklist & Scratchpad Notes

    private static let notepadTemplate: String = #"""
<style>
.app { padding: 12px; display: flex; flex-direction: column; gap: 10px; height: 100vh; }
.tabs { display: flex; gap: 6px; }
.tab { flex: 1; padding: 7px; border-radius: 10px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 12px; font-weight: 700; cursor: pointer; }
.tab.active { background: var(--accent); color: #090c14; border-color: var(--accent); }
.pane { flex: 1; display: flex; flex-direction: column; gap: 8px; min-height: 0; }
.pane.hidden { display: none; }
.prog-wrap { display: flex; flex-direction: column; gap: 4px; }
.prog-meta { display: flex; justify-content: space-between; font-size: 11px; color: var(--muted); font-family: ui-monospace, monospace; }
.prog-track { height: 7px; border-radius: 99px; background: rgba(255,255,255,.09); overflow: hidden; }
.prog-fill { height: 100%; background: var(--accent); border-radius: 99px; transition: width .2s; }
.add-row { display: flex; gap: 6px; }
.add-in { flex: 1; background: var(--surface); border: 1px solid var(--border); border-radius: 10px; padding: 8px 10px; color: var(--text); font-size: 12px; outline: none; }
.add-btn { padding: 8px 13px; border-radius: 10px; border: none; background: var(--accent); color: #090c14; font-size: 13px; font-weight: 800; cursor: pointer; }
.items { flex: 1; overflow-y: auto; display: flex; flex-direction: column; gap: 6px; }
.item { display: flex; align-items: center; gap: 8px; background: var(--surface); border: 1px solid var(--border); border-radius: 10px; padding: 8px 10px; }
.chk { width: 19px; height: 19px; border-radius: 6px; border: 1.5px solid var(--accent); background: transparent; color: #090c14; font-size: 12px; font-weight: 900; display: flex; align-items: center; justify-content: center; cursor: pointer; flex-shrink: 0; }
.item.done .chk { background: var(--accent); }
.itxt { flex: 1; font-size: 13px; color: var(--text); word-break: break-word; }
.item.done .itxt { text-decoration: line-through; color: var(--muted); }
.del { background: transparent; border: none; color: var(--muted); font-size: 15px; cursor: pointer; }
.foot { display: flex; justify-content: space-between; align-items: center; font-size: 11px; color: var(--muted); }
.sm-btn { padding: 5px 9px; border-radius: 8px; border: 1px solid var(--border); background: var(--surface); color: var(--muted); font-size: 11px; font-weight: 700; cursor: pointer; }
.pad { flex: 1; width: 100%; resize: none; background: rgba(255,255,255,.04); border: 1px solid var(--border); border-radius: 12px; padding: 10px; color: var(--text); font-size: 13px; line-height: 1.45; outline: none; user-select: text; }
</style>
<div class="app">
  <div class="tabs">
    <button class="tab active" id="tabTodo">Checklist</button>
    <button class="tab" id="tabNotes">Scratchpad</button>
  </div>
  <div class="pane" id="paneTodo">
    <div class="prog-wrap">
      <div class="prog-meta"><span id="progTxt">0 / 0 done</span><span id="progPct">0%</span></div>
      <div class="prog-track"><div class="prog-fill" id="progFill" style="width:0%"></div></div>
    </div>
    <div class="add-row">
      <input class="add-in" id="taskIn" placeholder="Add to-do item...">
      <button class="add-btn" id="taskAdd">+</button>
    </div>
    <div class="items" id="itemsEl"></div>
    <div class="foot"><span>Tap checkbox to complete</span><button class="sm-btn" id="clearDone">Clear Done</button></div>
  </div>
  <div class="pane hidden" id="paneNotes">
    <textarea class="pad" id="padEl" placeholder="Type quick notes, ideas, or snippets..."></textarea>
    <div class="foot"><span id="wcEl">0 words · 0 chars</span><button class="sm-btn" id="clearPad">Clear</button></div>
  </div>
</div>
<script>
(function(){
  var cfg = window.__JARVIS_CONFIG__ || {};
  var items = [];
  if (Array.isArray(cfg.items)) {
    cfg.items.forEach(function(it){
      if (typeof it === 'string' && it.trim()) items.push({ text: it.trim(), done: false });
      else if (it && typeof it === 'object' && it.text) items.push({ text: String(it.text), done: Boolean(it.done) });
    });
  }
  var tabTodo = document.getElementById('tabTodo'), tabNotes = document.getElementById('tabNotes');
  var paneTodo = document.getElementById('paneTodo'), paneNotes = document.getElementById('paneNotes');
  var itemsEl = document.getElementById('itemsEl'), taskIn = document.getElementById('taskIn');
  var progTxt = document.getElementById('progTxt'), progPct = document.getElementById('progPct'), progFill = document.getElementById('progFill');
  var padEl = document.getElementById('padEl'), wcEl = document.getElementById('wcEl');

  function esc(s){ return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }
  function setMode(m) {
    var isNotes = (m === 'notes' || m === 'scratchpad');
    tabTodo.classList.toggle('active', !isNotes); tabNotes.classList.toggle('active', isNotes);
    paneTodo.classList.toggle('hidden', isNotes); paneNotes.classList.toggle('hidden', !isNotes);
  }
  function renderItems() {
    var done = items.filter(function(x){ return x.done; }).length;
    var pct = items.length ? Math.round((done / items.length) * 100) : 0;
    progTxt.textContent = done + ' / ' + items.length + ' done';
    progPct.textContent = pct + '%';
    progFill.style.width = pct + '%';
    itemsEl.innerHTML = items.map(function(it, i){
      return '<div class="item ' + (it.done ? 'done' : '') + '" data-i="' + i + '">' +
        '<button class="chk" data-op="tog">' + (it.done ? '✓' : '') + '</button>' +
        '<span class="itxt">' + esc(it.text) + '</span>' +
        '<button class="del" data-op="del">×</button></div>';
    }).join('');
  }
  function updateCount() {
    var t = padEl.value;
    var words = t.trim() ? t.trim().split(/\s+/).length : 0;
    wcEl.textContent = words + ' words · ' + t.length + ' chars';
  }
  function addTask() {
    var t = taskIn.value.trim(); if (!t) return;
    items.push({ text: t, done: false }); taskIn.value = ''; renderItems();
  }

  tabTodo.onclick = function(){ setMode('checklist'); };
  tabNotes.onclick = function(){ setMode('notes'); };
  document.getElementById('taskAdd').onclick = addTask;
  taskIn.addEventListener('keydown', function(e){ if (e.key === 'Enter') addTask(); });
  itemsEl.addEventListener('click', function(e){
    var b = e.target.closest('button'); if (!b) return;
    var row = b.closest('.item'); if (!row) return;
    var i = Number(row.getAttribute('data-i')), op = b.getAttribute('data-op');
    if (op === 'tog') items[i].done = !items[i].done;
    else if (op === 'del') items.splice(i, 1);
    renderItems();
  });
  document.getElementById('clearDone').onclick = function(){ items = items.filter(function(x){ return !x.done; }); renderItems(); };
  padEl.addEventListener('input', updateCount);
  document.getElementById('clearPad').onclick = function(){ padEl.value = ''; updateCount(); };

  if (typeof cfg.text === 'string') padEl.value = cfg.text;
  renderItems(); updateCount();
  var initM = String(cfg.mode || '').toLowerCase();
  setMode((initM === 'notes' || initM === 'scratchpad') || (!items.length && padEl.value.length > 0) ? 'notes' : 'checklist');
})();
</script>
"""#
}
