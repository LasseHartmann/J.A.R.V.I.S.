package com.jarvis.assistant.assist

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.agent.HudColorTheme
import com.jarvis.assistant.data.SecureSettingsStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class VisualPreset(
    val wireName: String,
    val isScreenAnnotation: Boolean,
    val defaultDurationSec: Float
) {
    CUSTOM("custom", isScreenAnnotation = false, defaultDurationSec = 25f),
    DRAW("draw", isScreenAnnotation = true, defaultDurationSec = 25f),
    TIMELINE("timeline", isScreenAnnotation = false, defaultDurationSec = 18f),
    BULLET_POINTS("bullet_points", isScreenAnnotation = false, defaultDurationSec = 18f),
    HIGHLIGHT("highlight", isScreenAnnotation = true, defaultDurationSec = 10f),
    CIRCLE("circle", isScreenAnnotation = true, defaultDurationSec = 10f),
    CALLOUT("callout", isScreenAnnotation = true, defaultDurationSec = 10f),
    STEPS("steps", isScreenAnnotation = false, defaultDurationSec = 18f),
    STATS("stats", isScreenAnnotation = false, defaultDurationSec = 18f);

    companion object {
        fun fromWire(raw: String?): VisualPreset? {
            val clean = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
            if (clean.isEmpty()) return null
            return entries.firstOrNull { it.wireName == clean || it.name.lowercase() == clean }
                ?: when (clean) {
                    "custom", "html", "svg", "diagram", "chart", "widget" -> CUSTOM
                    "draw", "sketch", "annotate", "doodle", "freehand" -> DRAW
                    "bullets", "bullet", "list", "points", "summary", "briefing" -> BULLET_POINTS
                    "step", "walkthrough", "guide", "checklist" -> STEPS
                    "stat", "stats_grid", "metrics", "metric", "kpi", "comparison", "table" -> STATS
                    "schedule", "agenda", "history" -> TIMELINE
                    "box", "spotlight", "focus", "rect" -> HIGHLIGHT
                    "ring", "oval", "ellipse" -> CIRCLE
                    "arrow", "pointer", "label", "annotation" -> CALLOUT
                    else -> null
                }
        }
    }
}

data class DrawShape(
    val type: String,
    val points: List<Pair<Float, Float>> = emptyList(),
    val x1: Float = 0f,
    val y1: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val rx: Float = 0.08f,
    val ry: Float = 0.08f,
    val cornerRadius: Float = 12f,
    val curve: Float = 0f,
    val text: String = "",
    val label: String = "",
    val color: String = "theme",
    val strokeWidth: Float = 4f,
    val smooth: Boolean = true,
    val closed: Boolean = false,
    val fill: Boolean = false,
    val dashed: Boolean = false,
    val badge: Boolean = true,
    val textSizeSp: Float = 16f,
    val svgPath: String = "",
    val target: String = "",
    val fromTarget: String = "",
    val toTarget: String = ""
)

data class SvgPathCommand(
    val cmd: Char,
    val args: List<Float>
)

/**
 * Lightweight pure-Kotlin SVG path tokenizer & Android Path builder supporting
 * M/m, L/l, H/h, V/v, Q/q, C/c, Z/z commands scaled from 0..1000 (or 0..1) to screen (w, h).
 */
object SvgPathHelper {

    private const val MAX_COMMANDS = 512
    private val TOKEN_REGEX = Regex("[MmLlHhVvQqCcZz]|[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")

    fun tokenizeSvgPath(d: String): List<SvgPathCommand> {
        val raw = d.trim()
        if (raw.isEmpty()) return emptyList()
        val tokens = TOKEN_REGEX.findAll(raw).map { it.value }.toList()
        if (tokens.isEmpty()) return emptyList()

        val out = mutableListOf<SvgPathCommand>()
        var idx = 0
        var activeCmd: Char? = null

        fun argCountFor(c: Char): Int = when (c) {
            'Z', 'z' -> 0
            'H', 'h', 'V', 'v' -> 1
            'M', 'm', 'L', 'l' -> 2
            'Q', 'q' -> 4
            'C', 'c' -> 6
            else -> -1
        }

        while (idx < tokens.size && out.size < MAX_COMMANDS) {
            val tok = tokens[idx]
            if (tok.length == 1 && tok[0].isLetter()) {
                val cmd = tok[0]
                idx++
                val needed = argCountFor(cmd)
                if (needed < 0) {
                    activeCmd = null
                    continue
                }
                if (needed == 0) {
                    out.add(SvgPathCommand(cmd, emptyList()))
                    activeCmd = null
                    continue
                }
                activeCmd = cmd
                // Consume first command group + any implicit repeated groups
                var curCmd = cmd
                while (idx + needed <= tokens.size && out.size < MAX_COMMANDS) {
                    val peek = tokens[idx]
                    if (peek.length == 1 && peek[0].isLetter()) break
                    val nums = ArrayList<Float>(needed)
                    var valid = true
                    for (k in 0 until needed) {
                        val f = tokens[idx + k].toFloatOrNull()
                        if (f == null || f.isNaN() || f.isInfinite()) {
                            valid = false
                            break
                        }
                        nums.add(f)
                    }
                    if (!valid) {
                        idx++
                        break
                    }
                    out.add(SvgPathCommand(curCmd, nums))
                    idx += needed
                    // Per SVG spec, extra coordinate pairs after M/m become implicit L/l
                    curCmd = when (curCmd) {
                        'M' -> 'L'
                        'm' -> 'l'
                        else -> curCmd
                    }
                }
            } else {
                // Stray number without a leading command
                idx++
            }
        }
        return out
    }

    fun buildAndroidPath(
        d: String,
        widthPx: Float,
        heightPx: Float,
        outPath: Path = Path()
    ): Path {
        val commands = tokenizeSvgPath(d)
        if (commands.isEmpty() || widthPx <= 0f || heightPx <= 0f) return outPath

        var maxAbs = 0f
        for (c in commands) {
            for (v in c.args) {
                val a = abs(v)
                if (a > maxAbs) maxAbs = a
            }
        }
        val scale = if (maxAbs > 1.0f) 1000f else 1f
        fun sx(v: Float): Float = (v / scale) * widthPx
        fun sy(v: Float): Float = (v / scale) * heightPx

        var curX = 0f
        var curY = 0f
        var startX = 0f
        var startY = 0f

        for (c in commands) {
            val a = c.args
            when (c.cmd) {
                'M' -> {
                    curX = sx(a[0]); curY = sy(a[1])
                    startX = curX; startY = curY
                    outPath.moveTo(curX, curY)
                }
                'm' -> {
                    curX += sx(a[0]); curY += sy(a[1])
                    startX = curX; startY = curY
                    outPath.moveTo(curX, curY)
                }
                'L' -> {
                    curX = sx(a[0]); curY = sy(a[1])
                    outPath.lineTo(curX, curY)
                }
                'l' -> {
                    curX += sx(a[0]); curY += sy(a[1])
                    outPath.lineTo(curX, curY)
                }
                'H' -> {
                    curX = sx(a[0])
                    outPath.lineTo(curX, curY)
                }
                'h' -> {
                    curX += sx(a[0])
                    outPath.lineTo(curX, curY)
                }
                'V' -> {
                    curY = sy(a[0])
                    outPath.lineTo(curX, curY)
                }
                'v' -> {
                    curY += sy(a[0])
                    outPath.lineTo(curX, curY)
                }
                'Q' -> {
                    val x1 = sx(a[0]); val y1 = sy(a[1])
                    val x = sx(a[2]); val y = sy(a[3])
                    outPath.quadTo(x1, y1, x, y)
                    curX = x; curY = y
                }
                'q' -> {
                    val x1 = curX + sx(a[0]); val y1 = curY + sy(a[1])
                    val x = curX + sx(a[2]); val y = curY + sy(a[3])
                    outPath.quadTo(x1, y1, x, y)
                    curX = x; curY = y
                }
                'C' -> {
                    val x1 = sx(a[0]); val y1 = sy(a[1])
                    val x2 = sx(a[2]); val y2 = sy(a[3])
                    val x = sx(a[4]); val y = sy(a[5])
                    outPath.cubicTo(x1, y1, x2, y2, x, y)
                    curX = x; curY = y
                }
                'c' -> {
                    val x1 = curX + sx(a[0]); val y1 = curY + sy(a[1])
                    val x2 = curX + sx(a[2]); val y2 = curY + sy(a[3])
                    val x = curX + sx(a[4]); val y = curY + sy(a[5])
                    outPath.cubicTo(x1, y1, x2, y2, x, y)
                    curX = x; curY = y
                }
                'Z', 'z' -> {
                    outPath.close()
                    curX = startX
                    curY = startY
                }
            }
        }
        return outPath
    }
}

/**
 * Wraps self-made bespoke HTML/CSS/SVG/Canvas markup inside a strict offline-sandboxed
 * Stark dark-transparent HUD document with zero external network access.
 */
object VisualOverlayHtmlBuilder {

    const val STRICT_OFFLINE_CSP =
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:"

    private const val MAX_HTML_CHARS = 256_000
    private val EXISTING_CSP_META_REGEX =
        Regex("""<meta\b[^>]*http-equiv\s*=\s*["']?Content-Security-Policy["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val HEAD_OPEN_REGEX = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_REGEX = Regex("""<html\b[^>]*>""", RegexOption.IGNORE_CASE)

    fun wrapCustomHtml(rawHtml: String, accentHex: String): String {
        val cleaned = stripMarkdownFences(rawHtml).take(MAX_HTML_CHARS).trim()
        val parsedArgb = VisualOverlayColors.parseHexColorArgb(accentHex) ?: 0xFFF0B44C.toInt()
        val safeAccent = VisualOverlayColors.toHexRgb(parsedArgb)
        val r = (parsedArgb shr 16) and 0xFF
        val g = (parsedArgb shr 8) and 0xFF
        val b = parsedArgb and 0xFF

        val headInjection = """
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
            <meta http-equiv="Content-Security-Policy" content="$STRICT_OFFLINE_CSP">
            <style>
            :root {
              --accent: $safeAccent;
              --accent-soft: rgba($r, $g, $b, 0.16);
              --text: #F4F7FB;
              --muted: #A6B3C6;
              --border: rgba($r, $g, $b, 0.34);
              --surface: rgba(14, 18, 26, 0.72);
            }
            * { box-sizing: border-box; }
            html, body {
              margin: 0;
              padding: 0;
              width: 100%;
              min-height: 100%;
              background: transparent;
              color: var(--text);
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
              font-size: 13px;
              line-height: 1.45;
              -webkit-font-smoothing: antialiased;
              overflow-x: hidden;
            }
            #jarvis-custom-root {
              width: 100%;
              padding: 10px 12px 12px 12px;
            }
            svg, canvas, img {
              max-width: 100%;
              height: auto;
              display: block;
            }
            table {
              width: 100%;
              border-collapse: collapse;
              font-size: 12px;
            }
            th, td {
              padding: 6px 8px;
              text-align: left;
              border-bottom: 1px solid var(--border);
            }
            th {
              color: var(--accent);
              font-weight: 600;
              letter-spacing: 0.04em;
              text-transform: uppercase;
              font-size: 10.5px;
            }
            code, pre {
              font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
              background: rgba(255, 255, 255, 0.06);
              border: 1px solid rgba(255, 255, 255, 0.08);
              border-radius: 6px;
            }
            code { padding: 1px 5px; font-size: 11.5px; }
            pre { padding: 8px 10px; overflow-x: auto; font-size: 11.5px; }
            </style>
        """.trimIndent()

        val strippedCsp = EXISTING_CSP_META_REGEX.replace(cleaned, "")
        val headMatch = HEAD_OPEN_REGEX.find(strippedCsp)
        if (headMatch != null) {
            val insertAt = headMatch.range.last + 1
            return strippedCsp.substring(0, insertAt) + "\n" + headInjection + "\n" + strippedCsp.substring(insertAt)
        }
        val htmlMatch = HTML_OPEN_REGEX.find(strippedCsp)
        if (htmlMatch != null) {
            val insertAt = htmlMatch.range.last + 1
            return strippedCsp.substring(0, insertAt) + "\n<head>\n$headInjection\n</head>\n" + strippedCsp.substring(insertAt)
        }
        return """
            <!DOCTYPE html>
            <html>
            <head>
            $headInjection
            </head>
            <body>
            <div id="jarvis-custom-root">
            $strippedCsp
            </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun stripMarkdownFences(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```")) return t
        val afterOpen = t.substringAfter('\n', t.removePrefix("```"))
        return afterOpen.substringBeforeLast("```").trim()
    }
}

data class VisualEntryItem(
    val title: String,
    val detail: String = "",
    val time: String = "",
    val status: String = "",
    val value: String = "",
    val done: Boolean = false
)

data class VisualOverlayItem(
    val id: String,
    val preset: VisualPreset,
    val title: String,
    val subtitle: String,
    val items: List<VisualEntryItem>,
    val left01: Float,
    val top01: Float,
    val right01: Float,
    val bottom01: Float,
    val position: String,
    val accentColor: String,
    val durationSec: Float,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val html: String = "",
    val shapes: List<DrawShape> = emptyList(),
    val cardWidthDp: Int = 340,
    val cardHeightDp: Int = 360
) {
    val centerX01: Float get() = ((left01 + right01) * 0.5f).coerceIn(0f, 1f)
    val centerY01: Float get() = ((top01 + bottom01) * 0.5f).coerceIn(0f, 1f)
    val width01: Float get() = (right01 - left01).coerceAtLeast(0.02f)
    val height01: Float get() = (bottom01 - top01).coerceAtLeast(0.02f)
}

data class VisualAccentPalette(
    val primaryArgb: Int,
    val secondaryArgb: Int,
    val highlightArgb: Int
)

object VisualOverlayColors {
    fun parseHexColorArgb(raw: String?): Int? {
        val clean = raw?.trim().orEmpty()
        if (!clean.startsWith("#")) return null
        val hex = clean.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                (0xFF shl 24) or ((r * 17) shl 16) or ((g * 17) shl 8) or (b * 17)
            }
            6 -> {
                val rgb = hex.toIntOrNull(16) ?: return null
                (0xFF shl 24) or rgb
            }
            8 -> {
                val argb = hex.toLongOrNull(16) ?: return null
                argb.toInt()
            }
            else -> null
        }
    }

    fun toHexRgb(argb: Int): String =
        String.format("#%06X", argb and 0xFFFFFF)

    private fun mixRgb(argb: Int, targetR: Int, targetG: Int, targetB: Int, factor: Float): Int {
        val a = (argb ushr 24) and 0xFF
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        val nr = (r + (targetR - r) * factor).toInt().coerceIn(0, 255)
        val ng = (g + (targetG - g) * factor).toInt().coerceIn(0, 255)
        val nb = (b + (targetB - b) * factor).toInt().coerceIn(0, 255)
        return (a shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    fun resolvePalette(accentColor: String, theme: HudColorTheme): VisualAccentPalette {
        val hexArgb = parseHexColorArgb(accentColor)
        if (hexArgb != null) {
            val opaque = (0xFF shl 24) or (hexArgb and 0xFFFFFF)
            return VisualAccentPalette(
                primaryArgb = opaque,
                secondaryArgb = mixRgb(opaque, 0, 0, 0, 0.30f),
                highlightArgb = mixRgb(opaque, 255, 255, 255, 0.58f)
            )
        }
        return when (accentColor.trim().lowercase()) {
            "amber", "gold", "orange", "yellow" -> VisualAccentPalette(
                primaryArgb = 0xFFF0B44C.toInt(),
                secondaryArgb = 0xFFC87D20.toInt(),
                highlightArgb = 0xFFFFF3D6.toInt()
            )
            "cyan", "frost", "blue", "arc" -> VisualAccentPalette(
                primaryArgb = 0xFF38BDF8.toInt(),
                secondaryArgb = 0xFF0284C7.toInt(),
                highlightArgb = 0xFFE0F2FE.toInt()
            )
            "emerald", "green", "mint", "success" -> VisualAccentPalette(
                primaryArgb = 0xFF34D399.toInt(),
                secondaryArgb = 0xFF059669.toInt(),
                highlightArgb = 0xFFD1FAE5.toInt()
            )
            "red", "crimson", "alert", "danger" -> VisualAccentPalette(
                primaryArgb = 0xFFF87171.toInt(),
                secondaryArgb = 0xFFDC2626.toInt(),
                highlightArgb = 0xFFFEE2E2.toInt()
            )
            "white", "mono", "silver" -> VisualAccentPalette(
                primaryArgb = 0xFFF4F4F5.toInt(),
                secondaryArgb = 0xFFA1A1AA.toInt(),
                highlightArgb = 0xFFFFFFFF.toInt()
            )
            else -> VisualAccentPalette(
                primaryArgb = theme.primaryArgb,
                secondaryArgb = theme.secondaryArgb,
                highlightArgb = theme.accentArgb
            )
        }
    }
}

/**
 * Tolerant parser accepting structured JSON arrays, wrapper objects, or newline-separated
 * plain text so fast voice / Gemini Live turns never fail on escaping.
 */
object VisualOverlayParser {

    private const val MAX_ITEMS = 16
    const val MAX_DRAW_SHAPES = 48
    const val MAX_DRAW_POINTS = 256

    private val VALID_POSITIONS = setOf(
        "top_right", "top_left", "top_center",
        "bottom_right", "bottom_left", "bottom_center",
        "center"
    )

    private val VALID_ACCENTS = setOf("theme", "amber", "cyan", "emerald", "red", "white")

    private val CHECKED_PREFIX_REGEX = Regex("^\\[(x|X|✓)]\\s*")
    private val UNCHECKED_PREFIX_REGEX = Regex("^\\[\\s?]\\s*")
    private val LIST_MARKER_REGEX = Regex("^(?:[-*•▪▸]+|\\d{1,2}[.)])\\s+")
    private val TIMELINE_LINE_REGEX = Regex(
        "^(\\d{1,2}:\\d{2}(?:\\s?[aApP][mM])?|(?:Q[1-4]|\\d{4}|Step\\s?\\d+))\\s*[-–—|:]\\s*(.+)$"
    )
    private val STAT_LINE_REGEX = Regex("^([^:|]{1,42})\\s*[:|]\\s*(.+)$")

    fun normalizePosition(raw: String?): String {
        val clean = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
        return when {
            clean in VALID_POSITIONS -> clean
            clean == "top" -> "top_center"
            clean == "bottom" -> "bottom_center"
            clean == "left" -> "top_left"
            clean == "right" -> "top_right"
            else -> "top_right"
        }
    }

    fun normalizeAccentColor(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        val hexArgb = VisualOverlayColors.parseHexColorArgb(trimmed)
        if (hexArgb != null) {
            return VisualOverlayColors.toHexRgb(hexArgb)
        }
        val clean = trimmed.lowercase()
        return when {
            clean in VALID_ACCENTS -> clean
            clean in setOf("gold", "orange", "yellow") -> "amber"
            clean in setOf("blue", "frost", "arc") -> "cyan"
            clean in setOf("green", "mint", "success") -> "emerald"
            clean in setOf("crimson", "danger", "alert") -> "red"
            clean in setOf("mono", "silver") -> "white"
            else -> "theme"
        }
    }

    /**
     * Parses a JSON array or wrapper object ({"shapes": [...]}) of over-screen drawing shapes,
     * stripping markdown fences, capping at 48 shapes and 256 points per stroke, and normalizing
     * 0..1000 or 0..1 coordinates cleanly into 0f..1f.
     */
    fun parseDrawShapes(raw: String): List<DrawShape> {
        val trimmed = stripCodeFences(raw).trim()
        if (trimmed.isEmpty()) return emptyList()

        val jsonArr: JSONArray? = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
            trimmed.startsWith("{") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                if (obj != null) {
                    obj.optJSONArray("shapes")
                        ?: obj.optJSONArray("elements")
                        ?: obj.optJSONArray("strokes")
                        ?: obj.optJSONArray("drawings")
                        ?: obj.optJSONArray("items")
                        ?: JSONArray().put(obj)
                } else null
            }
            else -> {
                // Attempt to extract embedded [...] array if model prefixed prose
                val arrMatch = Regex("\\[.*]", RegexOption.DOT_MATCHES_ALL).find(trimmed)
                arrMatch?.let { m -> runCatching { JSONArray(m.value) }.getOrNull() }
            }
        }
        if (jsonArr == null || jsonArr.length() == 0) return emptyList()

        val out = mutableListOf<DrawShape>()
        for (i in 0 until jsonArr.length()) {
            if (out.size >= MAX_DRAW_SHAPES) break
            val obj = jsonArr.optJSONObject(i) ?: continue
            parseSingleDrawShape(obj)?.let { out.add(it) }
        }
        return out
    }

    private fun parseSingleDrawShape(obj: JSONObject): DrawShape? {
        fun firstStr(vararg keys: String): String {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.opt(k)
                    if (v is String || v is Number || v is Boolean) {
                        val s = v.toString().trim()
                        if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) return s
                    }
                }
            }
            return ""
        }

        fun optNum(vararg keys: String): Double? {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.opt(k) ?: continue
                    val d = when (v) {
                        is Number -> v.toDouble()
                        is String -> v.trim().toDoubleOrNull()
                        else -> null
                    } ?: continue
                    if (!d.isNaN() && !d.isInfinite()) return d
                }
            }
            return null
        }

        fun optPointPair(key: String): Pair<Double, Double>? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val raw = obj.opt(key) ?: return null
            return when (raw) {
                is JSONArray -> {
                    if (raw.length() >= 2) {
                        val a = raw.optDouble(0, Double.NaN)
                        val b = raw.optDouble(1, Double.NaN)
                        if (!a.isNaN() && !b.isNaN()) a to b else null
                    } else null
                }
                is JSONObject -> {
                    val px = raw.optDouble("x", Double.NaN)
                    val py = raw.optDouble("y", Double.NaN)
                    if (!px.isNaN() && !py.isNaN()) px to py else null
                }
                else -> null
            }
        }

        fun parseBox2d(): FloatArray? {
            val arr = obj.optJSONArray("box_2d") ?: obj.optJSONArray("box2d") ?: return null
            if (arr.length() != 4) return null
            val ymin = arr.optDouble(0, Double.NaN)
            val xmin = arr.optDouble(1, Double.NaN)
            val ymax = arr.optDouble(2, Double.NaN)
            val xmax = arr.optDouble(3, Double.NaN)
            if (ymin.isNaN() || xmin.isNaN() || ymax.isNaN() || xmax.isNaN()) return null
            val scale = if (maxOf(abs(ymin), abs(xmin), abs(ymax), abs(xmax)) > 1.0) 1000.0 else 1.0
            val l = (minOf(xmin, xmax) / scale).toFloat().coerceIn(0f, 1f)
            val t = (minOf(ymin, ymax) / scale).toFloat().coerceIn(0f, 1f)
            val r = (maxOf(xmin, xmax) / scale).toFloat().coerceIn(0f, 1f)
            val b = (maxOf(ymin, ymax) / scale).toFloat().coerceIn(0f, 1f)
            return floatArrayOf(l, t, r, b)
        }

        fun parsePointsList(): List<Pair<Float, Float>> {
            val arr = obj.optJSONArray("points")
                ?: obj.optJSONArray("pts")
                ?: obj.optJSONArray("coords")
                ?: (obj.opt("path") as? JSONArray)
                ?: return emptyList()
            val rawPts = mutableListOf<Pair<Double, Double>>()
            var maxAbs = 0.0
            for (i in 0 until arr.length()) {
                if (rawPts.size >= MAX_DRAW_POINTS) break
                val el = arr.opt(i) ?: continue
                val pair: Pair<Double, Double>? = when (el) {
                    is JSONArray -> {
                        if (el.length() >= 2) {
                            val px = el.optDouble(0, Double.NaN)
                            val py = el.optDouble(1, Double.NaN)
                            if (!px.isNaN() && !py.isNaN()) px to py else null
                        } else null
                    }
                    is JSONObject -> {
                        val px = el.optDouble("x", Double.NaN)
                        val py = el.optDouble("y", Double.NaN)
                        if (!px.isNaN() && !py.isNaN()) px to py else null
                    }
                    else -> null
                }
                if (pair != null) {
                    maxAbs = maxOf(maxAbs, abs(pair.first), abs(pair.second))
                    rawPts.add(pair)
                }
            }
            if (rawPts.isEmpty()) return emptyList()
            val scale = if (maxAbs > 1.0) 1000.0 else 1.0
            return rawPts.map { (px, py) ->
                (px / scale).toFloat().coerceIn(0f, 1f) to (py / scale).toFloat().coerceIn(0f, 1f)
            }
        }

        val rawType = firstStr("type", "shape", "kind").lowercase().replace('-', '_').replace(' ', '_')
        val explicitSvgPath = firstStr("svg_path", "svgPath", "d").ifBlank {
            (obj.opt("path") as? String)?.trim().orEmpty()
        }
        val pts = parsePointsList()
        val canonicalType = when (rawType) {
            "freehand", "polyline", "stroke", "pen", "scribble", "curve", "polygon" -> "freehand"
            "path" -> if (pts.isNotEmpty() || explicitSvgPath.isBlank()) "freehand" else "svg_path"
            "line", "segment", "underline", "strike", "strikethrough" -> "line"
            "arrow", "pointer", "vector" -> "arrow"
            "rect", "box", "rectangle", "frame", "highlight", "square" -> "rect"
            "circle", "ellipse", "oval", "ring", "dot" -> "circle"
            "text", "label", "note", "caption", "badge", "callout" -> "text"
            "svg_path", "svgpath", "svg", "d" -> "svg_path"
            "" -> when {
                explicitSvgPath.isNotBlank() -> "svg_path"
                pts.size >= 2 -> "freehand"
                firstStr("text").isNotBlank() -> "text"
                else -> return null
            }
            else -> return null
        }

        val target = firstStr("target")
        val fromTarget = firstStr("from_target", "fromTarget")
        val toTarget = firstStr("to_target", "toTarget")
        val label = firstStr("label", "caption", "title")
        val color = normalizeAccentColor(firstStr("color", "stroke", "accent_color", "accentColor").ifBlank { "theme" })
        val strokeWidth = (optNum("stroke_width", "strokeWidth", "width_dp", "thickness") ?: 4.0)
            .toFloat().coerceIn(1f, 24f)
        val smooth = obj.optBoolean("smooth", true)
        val closed = obj.optBoolean("closed", rawType == "polygon")
        val fill = obj.optBoolean("fill", false)
        val dashed = obj.optBoolean("dashed", false)
        val badge = obj.optBoolean("badge", true)
        val textSizeSp = (optNum("text_size_sp", "textSizeSp", "text_size", "font_size", "size") ?: 16.0)
            .toFloat().coerceIn(10f, 44f)
        val cornerRadius = (optNum("corner_radius", "cornerRadius", "radius_dp") ?: 12.0)
            .toFloat().coerceIn(0f, 64f)
        val rawCurve = optNum("curve", "bend") ?: 0.0
        val curve = (if (abs(rawCurve) > 1.5) rawCurve / 1000.0 else rawCurve).toFloat().coerceIn(-0.8f, 0.8f)

        val box = parseBox2d()

        // Collect all present geometric scalars to determine 0..1000 vs 0..1 scale cleanly per shape
        val x1Raw = optNum("x1", "left")
        val y1Raw = optNum("y1", "top")
        val x2Raw = optNum("x2", "right")
        val y2Raw = optNum("y2", "bottom")
        val xRaw = optNum("x", "cx")
        val yRaw = optNum("y", "cy")
        val wRaw = optNum("width", "w")
        val hRaw = optNum("height", "h")
        val rRaw = optNum("r", "radius")
        val rxRaw = optNum("rx")
        val ryRaw = optNum("ry")
        val fromPair = optPointPair("from") ?: optPointPair("start")
        val toPair = optPointPair("to") ?: optPointPair("end")

        val geomCandidates = listOfNotNull(
            x1Raw, y1Raw, x2Raw, y2Raw, xRaw, yRaw, wRaw, hRaw, rRaw, rxRaw, ryRaw,
            fromPair?.first, fromPair?.second, toPair?.first, toPair?.second
        )
        val geomScale = if (geomCandidates.any { abs(it) > 1.0 }) 1000.0 else 1.0
        fun norm(v: Double): Float = (v / geomScale).toFloat().coerceIn(0f, 1f)
        fun normSize(v: Double): Float = (abs(v) / geomScale).toFloat().coerceIn(0.005f, 1f)

        return when (canonicalType) {
            "freehand" -> {
                if (pts.size < 2 && target.isBlank() && fromTarget.isBlank() && toTarget.isBlank()) return null
                DrawShape(
                    type = "freehand",
                    points = pts,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    smooth = smooth,
                    closed = closed,
                    fill = fill,
                    dashed = dashed,
                    target = target,
                    fromTarget = fromTarget,
                    toTarget = toTarget
                )
            }

            "line", "arrow" -> {
                val sx: Float
                val sy: Float
                val ex: Float
                val ey: Float
                when {
                    fromPair != null && toPair != null -> {
                        sx = norm(fromPair.first); sy = norm(fromPair.second)
                        ex = norm(toPair.first); ey = norm(toPair.second)
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null -> {
                        sx = norm(x1Raw); sy = norm(y1Raw)
                        ex = norm(x2Raw); ey = norm(y2Raw)
                    }
                    pts.size >= 2 -> {
                        sx = pts.first().first; sy = pts.first().second
                        ex = pts.last().first; ey = pts.last().second
                    }
                    fromTarget.isNotBlank() || toTarget.isNotBlank() || target.isNotBlank() -> {
                        sx = x1Raw?.let(::norm) ?: fromPair?.first?.let(::norm) ?: 0f
                        sy = y1Raw?.let(::norm) ?: fromPair?.second?.let(::norm) ?: 0f
                        ex = x2Raw?.let(::norm) ?: toPair?.first?.let(::norm) ?: 0f
                        ey = y2Raw?.let(::norm) ?: toPair?.second?.let(::norm) ?: 0f
                    }
                    else -> return null
                }
                DrawShape(
                    type = canonicalType,
                    x1 = sx,
                    y1 = sy,
                    x2 = ex,
                    y2 = ey,
                    curve = if (canonicalType == "arrow") curve else 0f,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    dashed = dashed,
                    target = target,
                    fromTarget = fromTarget,
                    toTarget = toTarget
                )
            }

            "rect" -> {
                val l: Float
                val t: Float
                val r: Float
                val b: Float
                when {
                    box != null -> {
                        l = box[0]; t = box[1]; r = box[2]; b = box[3]
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null -> {
                        val a = norm(x1Raw); val c = norm(x2Raw)
                        val d = norm(y1Raw); val e = norm(y2Raw)
                        l = minOf(a, c); r = maxOf(a, c)
                        t = minOf(d, e); b = maxOf(d, e)
                    }
                    xRaw != null && yRaw != null && wRaw != null && hRaw != null -> {
                        val nw = normSize(wRaw)
                        val nh = normSize(hRaw)
                        val isCenter = obj.has("cx") || obj.has("cy")
                        if (isCenter) {
                            val cx = norm(xRaw); val cy = norm(yRaw)
                            l = (cx - nw * 0.5f).coerceIn(0f, 1f)
                            t = (cy - nh * 0.5f).coerceIn(0f, 1f)
                            r = (cx + nw * 0.5f).coerceIn(0f, 1f)
                            b = (cy + nh * 0.5f).coerceIn(0f, 1f)
                        } else {
                            l = norm(xRaw); t = norm(yRaw)
                            r = (l + nw).coerceIn(0f, 1f)
                            b = (t + nh).coerceIn(0f, 1f)
                        }
                    }
                    target.isNotBlank() -> {
                        l = 0f; t = 0f; r = 0f; b = 0f
                    }
                    else -> return null
                }
                DrawShape(
                    type = "rect",
                    x1 = l,
                    y1 = t,
                    x2 = r,
                    y2 = b,
                    cornerRadius = cornerRadius,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    fill = fill,
                    dashed = dashed,
                    target = target
                )
            }

            "circle" -> {
                val cx: Float
                val cy: Float
                val rx: Float
                val ry: Float
                when {
                    box != null -> {
                        cx = ((box[0] + box[2]) * 0.5f).coerceIn(0f, 1f)
                        cy = ((box[1] + box[3]) * 0.5f).coerceIn(0f, 1f)
                        rx = ((box[2] - box[0]) * 0.5f).coerceIn(0.01f, 0.5f)
                        ry = ((box[3] - box[1]) * 0.5f).coerceIn(0.01f, 0.5f)
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null &&
                        rRaw == null && rxRaw == null && ryRaw == null -> {
                        val l = minOf(norm(x1Raw), norm(x2Raw))
                        val r = maxOf(norm(x1Raw), norm(x2Raw))
                        val t = minOf(norm(y1Raw), norm(y2Raw))
                        val b = maxOf(norm(y1Raw), norm(y2Raw))
                        cx = (l + r) * 0.5f; cy = (t + b) * 0.5f
                        rx = ((r - l) * 0.5f).coerceIn(0.01f, 0.5f)
                        ry = ((b - t) * 0.5f).coerceIn(0.01f, 0.5f)
                    }
                    (xRaw != null || x1Raw != null) && (yRaw != null || y1Raw != null) -> {
                        cx = norm(xRaw ?: x1Raw!!)
                        cy = norm(yRaw ?: y1Raw!!)
                        val baseRx = rxRaw?.let(::normSize)
                            ?: rRaw?.let(::normSize)
                            ?: wRaw?.let { normSize(it) * 0.5f }
                            ?: 0.08f
                        val baseRy = ryRaw?.let(::normSize)
                            ?: rRaw?.let(::normSize)
                            ?: hRaw?.let { normSize(it) * 0.5f }
                            ?: baseRx
                        rx = baseRx.coerceIn(0.01f, 0.5f)
                        ry = baseRy.coerceIn(0.01f, 0.5f)
                    }
                    target.isNotBlank() -> {
                        cx = 0f; cy = 0f; rx = 0.08f; ry = 0.08f
                    }
                    else -> return null
                }
                DrawShape(
                    type = "circle",
                    x1 = cx,
                    y1 = cy,
                    rx = rx,
                    ry = ry,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    fill = fill,
                    dashed = dashed,
                    target = target
                )
            }

            "text" -> {
                val txt = firstStr("text", "label", "content", "title")
                if (txt.isBlank()) return null
                val tx: Float
                val ty: Float
                when {
                    box != null -> {
                        tx = (box[0] + box[2]) * 0.5f
                        ty = (box[1] + box[3]) * 0.5f
                    }
                    (xRaw != null || x1Raw != null) && (yRaw != null || y1Raw != null) -> {
                        tx = norm(xRaw ?: x1Raw!!)
                        ty = norm(yRaw ?: y1Raw!!)
                    }
                    else -> {
                        tx = 0.5f; ty = 0.5f
                    }
                }
                DrawShape(
                    type = "text",
                    x1 = tx,
                    y1 = ty,
                    text = txt,
                    label = label,
                    color = color,
                    badge = badge,
                    textSizeSp = textSizeSp,
                    target = target
                )
            }

            "svg_path" -> {
                if (explicitSvgPath.isBlank()) return null
                DrawShape(
                    type = "svg_path",
                    svgPath = explicitSvgPath,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    fill = fill,
                    dashed = dashed,
                    target = target
                )
            }

            else -> null
        }
    }

    fun parseItems(
        raw: String?,
        preset: VisualPreset = VisualPreset.BULLET_POINTS
    ): List<VisualEntryItem> {
        val trimmed = stripCodeFences(raw.orEmpty()).trim()
        if (trimmed.isEmpty()) return emptyList()

        val isChecklistPrefix = CHECKED_PREFIX_REGEX.containsMatchIn(trimmed) ||
            UNCHECKED_PREFIX_REGEX.containsMatchIn(trimmed)

        // 1. Try JSON array directly (must be a complete [...] array, not a markdown checklist like "[x] Step 1")
        if (!isChecklistPrefix && trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull()
            if (arr != null) {
                return parseJsonArray(arr, preset)
            }
        }

        // 2. Try JSON object wrapper (e.g. {"items": [...]}) or single entry object
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            if (obj != null) {
                val nested = obj.optJSONArray("items")
                    ?: obj.optJSONArray("entries")
                    ?: obj.optJSONArray("steps")
                    ?: obj.optJSONArray("stats")
                    ?: obj.optJSONArray("points")
                if (nested != null) {
                    return parseJsonArray(nested, preset)
                }
                parseJsonObjectEntry(obj)?.let { return listOf(it) }
            }
        }

        // 3. Plain-text newline-separated fallback
        return parsePlainText(trimmed, preset)
    }

    private fun stripCodeFences(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```")) return t
        val afterOpen = t.substringAfter('\n', t.removePrefix("```"))
        return afterOpen.substringBeforeLast("```").trim()
    }

    private fun parseJsonArray(arr: JSONArray, preset: VisualPreset): List<VisualEntryItem> {
        val out = mutableListOf<VisualEntryItem>()
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_ITEMS) break
            val el = arr.opt(i) ?: continue
            when (el) {
                is JSONObject -> parseJsonObjectEntry(el)?.let { out.add(it) }
                is String -> parsePlainLine(el, preset)?.let { out.add(it) }
                else -> {
                    val s = el.toString().trim()
                    if (s.isNotEmpty()) out.add(VisualEntryItem(title = s))
                }
            }
        }
        return out
    }

    private fun parseJsonObjectEntry(obj: JSONObject): VisualEntryItem? {
        fun firstNonBlank(vararg keys: String): String {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.opt(k)?.toString()?.trim().orEmpty()
                    if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
                }
            }
            return ""
        }

        val title = firstNonBlank("title", "label", "name", "text", "step", "heading", "event")
        val detail = firstNonBlank("detail", "note", "description", "subtitle", "delta", "subtext", "info")
        val time = firstNonBlank("time", "timestamp", "when", "date", "slot")
        val value = firstNonBlank("value", "metric", "amount", "figure", "stat")
        val rawStatus = firstNonBlank("status", "state").lowercase()
        val activeFlag = obj.optBoolean("active", false) || obj.optBoolean("current", false)
        val doneFlag = obj.optBoolean("done", false) ||
            obj.optBoolean("completed", false) ||
            rawStatus in setOf("done", "complete", "completed", "finished")
        val resolvedStatus = when {
            rawStatus.isNotEmpty() -> rawStatus
            activeFlag -> "active"
            doneFlag -> "done"
            else -> ""
        }

        if (title.isEmpty() && value.isEmpty() && detail.isEmpty() && time.isEmpty()) return null
        return VisualEntryItem(
            title = title.ifEmpty { value.ifEmpty { detail } },
            detail = if (title.isEmpty() && value.isEmpty()) "" else detail,
            time = time,
            status = resolvedStatus,
            value = value,
            done = doneFlag
        )
    }

    private fun parsePlainText(raw: String, preset: VisualPreset): List<VisualEntryItem> {
        val lines = raw.split(Regex("\\r?\\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(MAX_ITEMS)
        return lines.mapNotNull { parsePlainLine(it, preset) }
    }

    private fun parsePlainLine(line: String, preset: VisualPreset): VisualEntryItem? {
        var clean = line.trim()
        if (clean.isEmpty()) return null

        var done = false
        var status = ""
        if (CHECKED_PREFIX_REGEX.containsMatchIn(clean)) {
            done = true
            status = "done"
            clean = clean.replaceFirst(CHECKED_PREFIX_REGEX, "").trim()
        } else if (UNCHECKED_PREFIX_REGEX.containsMatchIn(clean)) {
            clean = clean.replaceFirst(UNCHECKED_PREFIX_REGEX, "").trim()
        }
        clean = clean.replaceFirst(LIST_MARKER_REGEX, "").trim()
        if (clean.isEmpty()) return null

        return when (preset) {
            VisualPreset.TIMELINE -> {
                val m = TIMELINE_LINE_REGEX.find(clean)
                if (m != null) {
                    val t = m.groupValues[1].trim()
                    val rest = m.groupValues[2].trim()
                    val parts = rest.split(" — ", " · ", limit = 2)
                    VisualEntryItem(
                        title = parts[0].trim(),
                        detail = parts.getOrNull(1)?.trim().orEmpty(),
                        time = t,
                        status = status,
                        done = done
                    )
                } else {
                    VisualEntryItem(title = clean, status = status, done = done)
                }
            }

            VisualPreset.STATS -> {
                val m = STAT_LINE_REGEX.find(clean)
                if (m != null) {
                    val lbl = m.groupValues[1].trim()
                    val rhs = m.groupValues[2].trim()
                    val noteMatch = Regex("^(.+?)\\s*\\(([^)]+)\\)$").find(rhs)
                    if (noteMatch != null) {
                        VisualEntryItem(
                            title = lbl,
                            value = noteMatch.groupValues[1].trim(),
                            detail = noteMatch.groupValues[2].trim()
                        )
                    } else {
                        VisualEntryItem(title = lbl, value = rhs)
                    }
                } else {
                    VisualEntryItem(title = clean)
                }
            }

            else -> VisualEntryItem(title = clean, status = status, done = done)
        }
    }
}

/**
 * System-wide over-app holographic visualisation manager hosted by JarvisAccessibilityService
 * via TYPE_ACCESSIBILITY_OVERLAY (zero extra permissions).
 *
 * Maintains pure JVM-testable StateFlow state and manages two non-blocking Android windows:
 * 1. Full-screen 100% click-through annotation Canvas (HIGHLIGHT, CIRCLE, CALLOUT)
 * 2. Compact floating Stark glass HUD card (TIMELINE, BULLET_POINTS, STEPS, STATS)
 */
class JarvisVisualOverlayManager(
    private val settingsStore: SecureSettingsStore? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    timerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val uiDispatcher: CoroutineDispatcher? = null
) {
    private val lock = Any()
    private val timerScope = CoroutineScope(SupervisorJob() + timerDispatcher)
    private var uiScope: CoroutineScope? = null

    private val _activeOverlays = MutableStateFlow<List<VisualOverlayItem>>(emptyList())
    val activeOverlays: StateFlow<List<VisualOverlayItem>> = _activeOverlays.asStateFlow()

    private val expiryJobs = mutableMapOf<String, Job>()

    @Volatile
    private var hostContext: Context? = null
    private var windowManager: WindowManager? = null
    private var renderJob: Job? = null

    private var annotationView: JarvisAnnotationCanvasView? = null
    private var annotationAttached = false

    private var cardView: JarvisVisualCardView? = null
    private var cardAttached = false
    private var lastCardPosition: String = ""

    private var customCardView: JarvisCustomWebCardView? = null
    private var customCardAttached = false
    private var lastCustomCardPosition: String = ""

    private var drawClearChipView: JarvisDrawClearChipView? = null
    private var drawClearChipAttached = false

    fun isHostAttached(): Boolean = hostContext != null

    fun show(item: VisualOverlayItem, replace: Boolean = true): VisualOverlayItem {
        val nowMs = clock()
        val clampedDuration = item.durationSec.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC)
        val created = if (item.createdAtMs > 0L) item.createdAtMs else nowMs
        val expires = if (clampedDuration > 0f) {
            created + (clampedDuration * 1000f).toLong().coerceAtLeast(1L)
        } else {
            0L
        }
        val cleanId = item.id.trim().ifBlank { "vis_${UUID.randomUUID().toString().take(8)}" }
        val left = item.left01.coerceIn(0f, 1f)
        val top = item.top01.coerceIn(0f, 1f)
        val right = item.right01.coerceIn(0f, 1f).let { r ->
            if (r > left) r else (left + 0.02f).coerceAtMost(1f)
        }
        val bottom = item.bottom01.coerceIn(0f, 1f).let { b ->
            if (b > top) b else (top + 0.02f).coerceAtMost(1f)
        }

        val normalized = item.copy(
            id = cleanId,
            left01 = left,
            top01 = top,
            right01 = right,
            bottom01 = bottom,
            position = VisualOverlayParser.normalizePosition(item.position),
            accentColor = VisualOverlayParser.normalizeAccentColor(item.accentColor),
            durationSec = clampedDuration,
            createdAtMs = created,
            expiresAtMs = expires,
            cardWidthDp = item.cardWidthDp.coerceIn(220, 440),
            cardHeightDp = item.cardHeightDp.coerceIn(140, 640)
        )

        synchronized(lock) {
            val baseList = if (replace) {
                expiryJobs.values.forEach { it.cancel() }
                expiryJobs.clear()
                mutableListOf()
            } else {
                // Prune already-expired entries and remove duplicate ID if updating
                val kept = mutableListOf<VisualOverlayItem>()
                for (existing in _activeOverlays.value) {
                    val expired = existing.expiresAtMs in 1..nowMs
                    if (expired || existing.id == normalized.id) {
                        expiryJobs.remove(existing.id)?.cancel()
                    } else {
                        kept.add(existing)
                    }
                }
                kept
            }

            baseList.add(normalized)
            while (baseList.size > MAX_ACTIVE_OVERLAYS) {
                val dropped = baseList.removeAt(0)
                expiryJobs.remove(dropped.id)?.cancel()
            }

            _activeOverlays.value = baseList.toList()

            if (clampedDuration > 0f) {
                val waitMs = (expires - nowMs).coerceAtLeast(1L)
                expiryJobs[normalized.id] = timerScope.launch {
                    delay(waitMs)
                    dismiss(normalized.id)
                }
            }
        }

        return normalized
    }

    fun dismiss(overlayId: String? = null): Int {
        val cleanId = overlayId?.trim().orEmpty()
        if (cleanId.isEmpty()) {
            return clearAll()
        }
        synchronized(lock) {
            expiryJobs.remove(cleanId)?.cancel()
            val before = _activeOverlays.value
            val after = before.filterNot { it.id == cleanId }
            val removed = before.size - after.size
            if (removed > 0) {
                _activeOverlays.value = after
            }
            return removed
        }
    }

    fun clearAll(): Int {
        synchronized(lock) {
            val count = _activeOverlays.value.size
            expiryJobs.values.forEach { it.cancel() }
            expiryJobs.clear()
            if (count > 0) {
                _activeOverlays.value = emptyList()
            }
            return count
        }
    }

    fun clearDrawOverlays(): Int {
        synchronized(lock) {
            val before = _activeOverlays.value
            val after = before.filterNot { item ->
                val isDraw = item.preset == VisualPreset.DRAW
                if (isDraw) {
                    expiryJobs.remove(item.id)?.cancel()
                }
                isDraw
            }
            val removed = before.size - after.size
            if (removed > 0) {
                _activeOverlays.value = after
            }
            return removed
        }
    }

    fun pruneExpired(): Int {
        val nowMs = clock()
        synchronized(lock) {
            val before = _activeOverlays.value
            val after = before.filter { item ->
                val expired = item.expiresAtMs in 1..nowMs
                if (expired) {
                    expiryJobs.remove(item.id)?.cancel()
                }
                !expired
            }
            val removed = before.size - after.size
            if (removed > 0) {
                _activeOverlays.value = after
            }
            return removed
        }
    }

    fun attachHost(serviceContext: Context) {
        val scope = ensureUiScope()
        scope.launch {
            detachHostInternal()
            hostContext = serviceContext
            windowManager = serviceContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            startObserving(scope)
        }
    }

    fun detachHost(serviceContext: Context) {
        val scope = uiScope ?: return
        scope.launch {
            if (hostContext === serviceContext) {
                detachHostInternal()
            }
        }
    }

    private fun ensureUiScope(): CoroutineScope {
        val existing = uiScope
        if (existing != null) return existing
        val created = CoroutineScope(SupervisorJob() + (uiDispatcher ?: Dispatchers.Main.immediate))
        uiScope = created
        return created
    }

    private fun startObserving(scope: CoroutineScope) {
        renderJob?.cancel()
        val themeFlow = settingsStore?.settings
        renderJob = scope.launch {
            if (themeFlow != null) {
                combine(activeOverlays, themeFlow) { items, settings ->
                    items to settings.hudColorTheme
                }.collectLatest { (items, theme) ->
                    renderWindows(items, theme)
                }
            } else {
                activeOverlays.collectLatest { items ->
                    renderWindows(items, HudColorTheme.JARVIS_AMBER)
                }
            }
        }
    }

    private fun renderWindows(items: List<VisualOverlayItem>, theme: HudColorTheme) {
        val ctx = hostContext ?: return
        val wm = windowManager ?: return

        val annotations = items.filter { it.preset.isScreenAnnotation }
        val cards = items.filterNot { it.preset.isScreenAnnotation }

        // 1. Full-screen pass-through annotation layer
        if (annotations.isNotEmpty()) {
            val view = ensureAnnotationAttached(ctx, wm)
            view?.updateAnnotations(annotations, theme)
        } else {
            detachAnnotationWindow()
        }

        // 2. Floating HUD card window (native Stark card OR sandboxed WebView for preset=CUSTOM)
        val topCard = cards.lastOrNull()
        if (topCard != null && topCard.preset == VisualPreset.CUSTOM && topCard.html.isNotBlank()) {
            detachCardWindow()
            val customView = ensureCustomCardAttached(ctx, wm, topCard.position)
            if (customView != null) {
                if (customCardAttached && lastCustomCardPosition != topCard.position) {
                    lastCustomCardPosition = topCard.position
                    runCatching {
                        wm.updateViewLayout(customView, buildCardLayoutParams(ctx, wm, topCard.position, "JarvisCustomHudCard"))
                    }
                }
                customView.updateCard(
                    item = topCard,
                    stackIndex = cards.size,
                    stackTotal = cards.size,
                    theme = theme
                )
            }
        } else if (topCard != null) {
            detachCustomCardWindow()
            val view = ensureCardAttached(ctx, wm, topCard.position)
            if (view != null) {
                if (cardAttached && lastCardPosition != topCard.position) {
                    lastCardPosition = topCard.position
                    runCatching {
                        wm.updateViewLayout(view, buildCardLayoutParams(ctx, wm, topCard.position))
                    }
                }
                view.updateCard(
                    item = topCard,
                    stackIndex = cards.size,
                    stackTotal = cards.size,
                    theme = theme
                )
            }
        } else {
            detachCardWindow()
            detachCustomCardWindow()
        }

        // 3. Compact top-right "Clear ×" chip when ONLY DRAW overlays are active (no HUD card visible)
        val drawOverlays = annotations.filter { it.preset == VisualPreset.DRAW }
        if (topCard == null && drawOverlays.isNotEmpty()) {
            val chip = ensureDrawClearChipAttached(ctx, wm)
            chip?.updateStyle(drawOverlays.last().accentColor, theme)
        } else {
            detachDrawClearChipWindow()
        }
    }

    private fun ensureAnnotationAttached(ctx: Context, wm: WindowManager): JarvisAnnotationCanvasView? {
        val existing = annotationView
        if (existing != null && annotationAttached) return existing
        val view = existing ?: JarvisAnnotationCanvasView(ctx).also { annotationView = it }
        val params = buildAnnotationLayoutParams()
        return runCatching {
            wm.addView(view, params)
            annotationAttached = true
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach annotation overlay window: ${err.message}")
        }.getOrNull()
    }

    private fun detachAnnotationWindow() {
        val view = annotationView ?: return
        view.stopAnimation()
        if (annotationAttached) {
            runCatching { windowManager?.removeViewImmediate(view) }
            annotationAttached = false
        }
    }

    private fun ensureCardAttached(ctx: Context, wm: WindowManager, position: String): JarvisVisualCardView? {
        val existing = cardView
        if (existing != null && cardAttached) return existing
        val view = existing ?: JarvisVisualCardView(
            context = ctx,
            clock = clock,
            onDismissRequested = { id -> dismiss(id) }
        ).also { cardView = it }
        val params = buildCardLayoutParams(ctx, wm, position)
        return runCatching {
            wm.addView(view, params)
            cardAttached = true
            lastCardPosition = position
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach HUD card overlay window: ${err.message}")
        }.getOrNull()
    }

    private fun detachCardWindow() {
        val view = cardView ?: return
        view.stopAnimation()
        if (cardAttached) {
            runCatching { windowManager?.removeViewImmediate(view) }
            cardAttached = false
        }
        lastCardPosition = ""
    }

    private fun ensureCustomCardAttached(
        ctx: Context,
        wm: WindowManager,
        position: String
    ): JarvisCustomWebCardView? {
        val existing = customCardView
        if (existing != null && customCardAttached) return existing
        val view = existing ?: JarvisCustomWebCardView(
            context = ctx,
            clock = clock,
            onDismissRequested = { id -> dismiss(id) }
        ).also { customCardView = it }
        val params = buildCardLayoutParams(ctx, wm, position, "JarvisCustomHudCard")
        return runCatching {
            wm.addView(view, params)
            customCardAttached = true
            lastCustomCardPosition = position
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach Custom HUD WebView overlay window: ${err.message}")
        }.getOrNull()
    }

    private fun detachCustomCardWindow() {
        val view = customCardView ?: return
        view.stopAnimation()
        if (customCardAttached) {
            runCatching { windowManager?.removeViewImmediate(view) }
            customCardAttached = false
        }
        lastCustomCardPosition = ""
    }

    private fun ensureDrawClearChipAttached(
        ctx: Context,
        wm: WindowManager
    ): JarvisDrawClearChipView? {
        val existing = drawClearChipView
        if (existing != null && drawClearChipAttached) return existing
        val view = existing ?: JarvisDrawClearChipView(
            context = ctx,
            onClearRequested = { clearDrawOverlays() }
        ).also { drawClearChipView = it }
        val params = buildCardLayoutParams(ctx, wm, "top_right", "JarvisDrawClearChip")
        return runCatching {
            wm.addView(view, params)
            drawClearChipAttached = true
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach Draw Clear chip window: ${err.message}")
        }.getOrNull()
    }

    private fun detachDrawClearChipWindow() {
        val view = drawClearChipView ?: return
        if (drawClearChipAttached) {
            runCatching { windowManager?.removeViewImmediate(view) }
            drawClearChipAttached = false
        }
    }

    private fun detachHostInternal() {
        renderJob?.cancel()
        renderJob = null
        detachAnnotationWindow()
        detachCardWindow()
        detachCustomCardWindow()
        detachDrawClearChipWindow()
        customCardView?.destroyWebView()
        annotationView = null
        cardView = null
        customCardView = null
        drawClearChipView = null
        windowManager = null
        hostContext = null
    }

    private fun buildAnnotationLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = "JarvisVisualAnnotationLayer"
        }

    private fun buildCardLayoutParams(
        ctx: Context,
        wm: WindowManager,
        position: String,
        windowTitle: String = "JarvisVisualHudCard"
    ): WindowManager.LayoutParams {
        val density = ctx.resources.displayMetrics.density
        val topInset = resolveTopSafeInsetPx(ctx, wm, density)
        val bottomInset = resolveBottomSafeInsetPx(ctx, wm, density)
        val edgeMargin = (12f * density).toInt()
        // Leave clearance below the centered passive Ambient Pill (34dp tall at topInset+6dp)
        val topClearance = topInset + (50f * density).toInt()
        val bottomClearance = bottomInset + (16f * density).toInt()

        val (grav, xOff, yOff) = when (VisualOverlayParser.normalizePosition(position)) {
            "top_left" -> Triple(Gravity.TOP or Gravity.START, edgeMargin, topClearance)
            "top_center" -> Triple(Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, topClearance)
            "bottom_left" -> Triple(Gravity.BOTTOM or Gravity.START, edgeMargin, bottomClearance)
            "bottom_center" -> Triple(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, bottomClearance)
            "bottom_right" -> Triple(Gravity.BOTTOM or Gravity.END, edgeMargin, bottomClearance)
            "center" -> Triple(Gravity.CENTER, 0, 0)
            else -> Triple(Gravity.TOP or Gravity.END, edgeMargin, topClearance)
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = grav
            x = xOff
            y = yOff
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = windowTitle
        }
    }

    private fun resolveTopSafeInsetPx(ctx: Context, wm: WindowManager, density: Float): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = runCatching { wm.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                val insets = metrics.windowInsets
                val cutoutTop = insets.displayCutout?.safeInsetTop ?: 0
                val statusTop = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
                val top = maxOf(cutoutTop, statusTop)
                if (top > 0) return top
            }
        }
        val resId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) ctx.resources.getDimensionPixelSize(resId) else (36f * density).toInt()
    }

    private fun resolveBottomSafeInsetPx(ctx: Context, wm: WindowManager, density: Float): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = runCatching { wm.currentWindowMetrics }.getOrNull()
            if (metrics != null) {
                val insets = metrics.windowInsets
                val cutoutBottom = insets.displayCutout?.safeInsetBottom ?: 0
                val navBottom = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
                val bottom = maxOf(cutoutBottom, navBottom)
                if (bottom > 0) return bottom
            }
        }
        val resId = ctx.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (resId > 0) ctx.resources.getDimensionPixelSize(resId) else (24f * density).toInt()
    }

    companion object {
        private const val TAG = "JarvisVisualOverlay"
        const val MAX_ACTIVE_OVERLAYS = 8
        const val MIN_DURATION_SEC = 0f
        const val MAX_DURATION_SEC = 180f
    }
}

/**
 * Full-screen 100% click-through Stark holographic annotation canvas (HIGHLIGHT, CIRCLE, CALLOUT).
 * Uses a 60 FPS ValueAnimator for pulsing reticles, laser-swept circles, and glowing callout vectors.
 */
class JarvisAnnotationCanvasView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private var annotations: List<VisualOverlayItem> = emptyList()
    private var theme: HudColorTheme = HudColorTheme.JARVIS_AMBER

    private var animator: ValueAnimator? = null
    private var animStartUptimeMs: Long = SystemClock.uptimeMillis()
    private var elapsedSec: Float = 0f
    private val itemEntranceUptime = mutableMapOf<String, Long>()

    private val boxRect = RectF()
    private val chipRect = RectF()
    private val cardRect = RectF()
    private val ovalRect = RectF()
    private val outerRingRect = RectF()
    private val arrowPath = Path()
    private val arrowHeadPath = Path()
    private val clipPath = Path()
    private val drawShapePath = Path()
    private val partialShapePath = Path()
    private val pathMeasure = PathMeasure()
    private val tipPos = FloatArray(2)
    private val tipTan = FloatArray(2)
    private val drawBoundsRect = RectF()
    private val drawTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = 16f * density
        color = Color.rgb(245, 247, 250)
    }
    private val drawTextHaloPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(200, 6, 8, 12)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dashedRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        pathEffect = DashPathEffect(floatArrayOf(9f * density, 6f * density), 0f)
    }
    private val chipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val chipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f * density
    }
    private val scanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = 13f * density
        color = Color.rgb(245, 247, 250)
    }
    private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textSize = 11.5f * density
        color = Color.rgb(186, 196, 210)
    }

    init {
        setWillNotDraw(false)
    }

    fun updateAnnotations(items: List<VisualOverlayItem>, newTheme: HudColorTheme) {
        val nowUptime = SystemClock.uptimeMillis()
        val liveIds = items.map { it.id }.toSet()
        itemEntranceUptime.keys.retainAll(liveIds)
        for (it in items) {
            itemEntranceUptime.putIfAbsent(it.id, nowUptime)
        }
        annotations = items
        theme = newTheme
        if (items.isNotEmpty()) {
            startAnimation()
        } else {
            stopAnimation()
        }
        invalidate()
    }

    fun stopAnimation() {
        animator?.cancel()
        animator = null
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    private fun startAnimation() {
        if (animator?.isRunning == true) return
        animStartUptimeMs = SystemClock.uptimeMillis()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 4_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsedSec = (SystemClock.uptimeMillis() - animStartUptimeMs) / 1000f
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || annotations.isEmpty()) return

        val nowUptime = SystemClock.uptimeMillis()
        val nowWall = System.currentTimeMillis()
        for (item in annotations) {
            val enteredSec = ((nowUptime - (itemEntranceUptime[item.id] ?: nowUptime)) / 1000f).coerceAtLeast(0f)
            val enterT = easeOutCubic((enteredSec / 0.28f).coerceIn(0f, 1f))
            val palette = VisualOverlayColors.resolvePalette(item.accentColor, theme)
            when (item.preset) {
                VisualPreset.HIGHLIGHT -> drawHighlight(canvas, w, h, item, palette, enterT)
                VisualPreset.CIRCLE -> drawCircle(canvas, w, h, item, palette, enterT, enteredSec)
                VisualPreset.CALLOUT -> drawCallout(canvas, w, h, item, palette, enterT)
                VisualPreset.DRAW -> {
                    val drawElapsedMs = if (item.createdAtMs > 0L && nowWall >= item.createdAtMs) {
                        nowWall - item.createdAtMs
                    } else {
                        (enteredSec * 1000f).toLong()
                    }
                    val revealT = easeOutCubic((drawElapsedMs / 550f).coerceIn(0f, 1f))
                    drawVectorShapes(canvas, w, h, item, palette, revealT)
                }
                else -> Unit
            }
        }
    }

    private fun drawVectorShapes(
        canvas: Canvas,
        w: Float,
        h: Float,
        item: VisualOverlayItem,
        basePalette: VisualAccentPalette,
        revealT: Float
    ) {
        if (item.shapes.isEmpty()) return
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.5f)
        val fadeT = (revealT * 2.2f).coerceIn(0f, 1f)

        for (shape in item.shapes) {
            val shapePalette = if (shape.color.isBlank() || shape.color.equals("theme", ignoreCase = true)) {
                basePalette
            } else {
                VisualOverlayColors.resolvePalette(shape.color, theme)
            }
            val strokePx = shape.strokeWidth.coerceIn(1f, 24f) * density
            val dashEffect = if (shape.dashed) {
                DashPathEffect(floatArrayOf(strokePx * 3.0f, strokePx * 2.2f), 0f)
            } else {
                null
            }

            when (shape.type) {
                "freehand" -> {
                    val pts = shape.points
                    if (pts.size < 2) continue
                    drawShapePath.reset()
                    val x0 = pts[0].first * w
                    val y0 = pts[0].second * h
                    drawShapePath.moveTo(x0, y0)
                    if (shape.smooth && pts.size >= 3) {
                        for (i in 1 until pts.size - 1) {
                            val cx = pts[i].first * w
                            val cy = pts[i].second * h
                            val mx = (cx + pts[i + 1].first * w) * 0.5f
                            val my = (cy + pts[i + 1].second * h) * 0.5f
                            drawShapePath.quadTo(cx, cy, mx, my)
                        }
                        drawShapePath.lineTo(pts.last().first * w, pts.last().second * h)
                    } else {
                        for (i in 1 until pts.size) {
                            drawShapePath.lineTo(pts[i].first * w, pts[i].second * h)
                        }
                    }
                    if (shape.closed) drawShapePath.close()

                    if (shape.fill) {
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (38 * revealT).toInt())
                        canvas.drawPath(drawShapePath, fillPaint)
                    }
                    strokeLaserPath(canvas, drawShapePath, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        drawShapePath.computeBounds(drawBoundsRect, true)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, "", shapePalette, fadeT)
                    }
                }

                "line" -> {
                    val sx = shape.x1 * w
                    val sy = shape.y1 * h
                    val ex = shape.x2 * w
                    val ey = shape.y2 * h
                    drawShapePath.reset()
                    drawShapePath.moveTo(sx, sy)
                    drawShapePath.lineTo(ex, ey)
                    strokeLaserPath(canvas, drawShapePath, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        val mx = (sx + ex) * 0.5f
                        val my = (sy + ey) * 0.5f
                        drawBoundsRect.set(mx - 4f, my - 4f, mx + 4f, my + 4f)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, "", shapePalette, fadeT)
                    }
                }

                "arrow" -> {
                    val sx = shape.x1 * w
                    val sy = shape.y1 * h
                    val ex = shape.x2 * w
                    val ey = shape.y2 * h
                    val dx = ex - sx
                    val dy = ey - sy
                    val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
                    val mx = (sx + ex) * 0.5f
                    val my = (sy + ey) * 0.5f
                    val ctrlX = mx + (-dy / dist) * (shape.curve * dist)
                    val ctrlY = my + (dx / dist) * (shape.curve * dist)

                    drawShapePath.reset()
                    drawShapePath.moveTo(sx, sy)
                    if (abs(shape.curve) > 0.001f) {
                        drawShapePath.quadTo(ctrlX, ctrlY, ex, ey)
                    } else {
                        drawShapePath.lineTo(ex, ey)
                    }
                    strokeLaserPath(canvas, drawShapePath, strokePx, shapePalette, revealT, pulse, dashEffect)

                    // Crisp filled arrowhead riding the animated laser tip
                    if (revealT > 0.12f) {
                        pathMeasure.setPath(drawShapePath, false)
                        val len = pathMeasure.length
                        if (len > 2f && pathMeasure.getPosTan((len * revealT).coerceIn(0f, len), tipPos, tipTan)) {
                            val tipX = tipPos[0]
                            val tipY = tipPos[1]
                            val angle = atan2(tipTan[1].toDouble(), tipTan[0].toDouble())
                            val headLen = max(13f * density, strokePx * 3.4f)
                            val headSpread = 0.46
                            val ax1 = tipX - headLen * cos(angle - headSpread).toFloat()
                            val ay1 = tipY - headLen * sin(angle - headSpread).toFloat()
                            val ax2 = tipX - headLen * cos(angle + headSpread).toFloat()
                            val ay2 = tipY - headLen * sin(angle + headSpread).toFloat()

                            arrowHeadPath.reset()
                            arrowHeadPath.moveTo(tipX, tipY)
                            arrowHeadPath.lineTo(ax1, ay1)
                            arrowHeadPath.lineTo(ax2, ay2)
                            arrowHeadPath.close()

                            glowPaint.pathEffect = null
                            glowPaint.strokeWidth = strokePx * 1.8f
                            glowPaint.color = withAlpha(shapePalette.primaryArgb, ((70 + 22 * pulse) * fadeT).toInt())
                            canvas.drawPath(arrowHeadPath, glowPaint)

                            fillPaint.color = withAlpha(shapePalette.primaryArgb, (245 * fadeT).toInt())
                            canvas.drawPath(arrowHeadPath, fillPaint)
                            fillPaint.color = withAlpha(shapePalette.highlightArgb, (180 * fadeT).toInt())
                            canvas.drawPath(arrowHeadPath, fillPaint)
                        }
                    }

                    if (shape.label.isNotBlank()) {
                        val lx = if (abs(shape.curve) > 0.001f) (mx + ctrlX) * 0.5f else mx
                        val ly = if (abs(shape.curve) > 0.001f) (my + ctrlY) * 0.5f else my
                        drawBoundsRect.set(lx - 4f, ly - 4f, lx + 4f, ly + 4f)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, "", shapePalette, fadeT)
                    }
                }

                "rect" -> {
                    val left = min(shape.x1, shape.x2) * w
                    val right = max(shape.x1, shape.x2) * w
                    val top = min(shape.y1, shape.y2) * h
                    val bottom = max(shape.y1, shape.y2) * h
                    if (right - left < 2f || bottom - top < 2f) continue
                    boxRect.set(left, top, right, bottom)
                    val cr = min(shape.cornerRadius * density, min(boxRect.width(), boxRect.height()) * 0.45f)

                    drawShapePath.reset()
                    drawShapePath.addRoundRect(boxRect, cr, cr, Path.Direction.CW)
                    if (shape.fill) {
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (38 * revealT).toInt())
                        canvas.drawRoundRect(boxRect, cr, cr, fillPaint)
                    }
                    strokeLaserPath(canvas, drawShapePath, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        drawFloatingLabelChip(canvas, w, h, boxRect, shape.label, "", shapePalette, fadeT)
                    }
                }

                "circle" -> {
                    val cx = shape.x1 * w
                    val cy = shape.y1 * h
                    val rx = (shape.rx * w).coerceAtLeast(8f * density)
                    val ry = (shape.ry * h).coerceAtLeast(8f * density)
                    ovalRect.set(cx - rx, cy - ry, cx + rx, cy + ry)

                    drawShapePath.reset()
                    drawShapePath.addOval(ovalRect, Path.Direction.CW)
                    if (shape.fill) {
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (34 * revealT).toInt())
                        canvas.drawOval(ovalRect, fillPaint)
                    }
                    strokeLaserPath(canvas, drawShapePath, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        drawFloatingLabelChip(canvas, w, h, ovalRect, shape.label, "", shapePalette, fadeT)
                    }
                }

                "svg_path" -> {
                    if (shape.svgPath.isBlank()) continue
                    drawShapePath.reset()
                    SvgPathHelper.buildAndroidPath(shape.svgPath, w, h, drawShapePath)
                    if (shape.fill) {
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (38 * revealT).toInt())
                        canvas.drawPath(drawShapePath, fillPaint)
                    }
                    strokeLaserPath(canvas, drawShapePath, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        drawShapePath.computeBounds(drawBoundsRect, true)
                        if (!drawBoundsRect.isEmpty) {
                            drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, "", shapePalette, fadeT)
                        }
                    }
                }

                "text" -> {
                    val txt = shape.text.ifBlank { shape.label }.trim()
                    if (txt.isEmpty()) continue
                    drawVectorTextBadge(canvas, w, h, shape, txt, shapePalette, fadeT)
                }
            }
        }
    }

    private fun strokeLaserPath(
        canvas: Canvas,
        sourcePath: Path,
        strokePx: Float,
        palette: VisualAccentPalette,
        revealT: Float,
        pulse: Float,
        dashEffect: DashPathEffect?
    ) {
        val targetPath = if (revealT >= 0.999f) {
            sourcePath
        } else {
            partialShapePath.reset()
            pathMeasure.setPath(sourcePath, false)
            while (true) {
                val len = pathMeasure.length
                if (len > 0f) {
                    pathMeasure.getSegment(0f, len * revealT, partialShapePath, true)
                }
                if (!pathMeasure.nextContour()) break
            }
            partialShapePath
        }

        // 1. Soft neon glow outer halo
        glowPaint.pathEffect = dashEffect
        glowPaint.strokeWidth = strokePx * 2.7f
        glowPaint.color = withAlpha(palette.primaryArgb, ((58 + 24 * pulse) * revealT.coerceAtLeast(0.35f)).toInt())
        canvas.drawPath(targetPath, glowPaint)

        // 2. Primary vivid stroke
        strokePaint.pathEffect = dashEffect
        strokePaint.strokeWidth = strokePx
        strokePaint.color = withAlpha(palette.primaryArgb, 244)
        canvas.drawPath(targetPath, strokePaint)

        // 3. Hot laser core
        if (strokePx >= 2.2f * density) {
            strokePaint.strokeWidth = strokePx * 0.40f
            strokePaint.color = withAlpha(palette.highlightArgb, 185)
            canvas.drawPath(targetPath, strokePaint)
        }

        glowPaint.pathEffect = null
        strokePaint.pathEffect = null
    }

    private fun drawVectorTextBadge(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        shape: DrawShape,
        text: String,
        palette: VisualAccentPalette,
        alphaT: Float
    ) {
        val scaledSp = shape.textSizeSp.coerceIn(10f, 44f)
        drawTextPaint.textSize = scaledSp * density
        val maxTextW = (screenW - 44f * density).coerceAtLeast(80f * density)
        val ellipsized = TextUtils.ellipsize(text, drawTextPaint, maxTextW, TextUtils.TruncateAt.END).toString()
        val textW = drawTextPaint.measureText(ellipsized)
        val fm = drawTextPaint.fontMetrics
        val textH = fm.descent - fm.ascent

        val cx = shape.x1 * screenW
        val cy = shape.y1 * screenH

        if (shape.badge) {
            val padH = 12f * density
            val padV = 6f * density
            val dotReserve = 12f * density
            val pillW = (textW + padH * 2f + dotReserve).coerceAtMost(screenW - 20f * density)
            val pillH = max(28f * density, textH + padV * 2f)
            val left = (cx - pillW * 0.5f).coerceIn(10f * density, (screenW - pillW - 10f * density).coerceAtLeast(10f * density))
            val top = (cy - pillH * 0.5f).coerceIn(28f * density, (screenH - pillH - 20f * density).coerceAtLeast(28f * density))
            chipRect.set(left, top, left + pillW, top + pillH)
            val radius = pillH * 0.5f

            fillPaint.color = Color.argb((84 * alphaT).toInt(), 0, 0, 0)
            canvas.drawRoundRect(
                chipRect.left - 1.5f * density,
                chipRect.top + 2f * density,
                chipRect.right + 1.5f * density,
                chipRect.bottom + 4f * density,
                radius,
                radius,
                fillPaint
            )
            chipBgPaint.color = withAlpha(0xFF080A0E.toInt(), (224 * alphaT).toInt())
            canvas.drawRoundRect(chipRect, radius, radius, chipBgPaint)
            chipBorderPaint.color = withAlpha(palette.primaryArgb, (195 * alphaT).toInt())
            canvas.drawRoundRect(chipRect, radius, radius, chipBorderPaint)

            fillPaint.color = withAlpha(palette.highlightArgb, (245 * alphaT).toInt())
            canvas.drawCircle(chipRect.left + padH + 2f * density, chipRect.centerY(), 3.2f * density, fillPaint)

            drawTextPaint.color = Color.argb((250 * alphaT).toInt(), 246, 248, 252)
            val baseline = chipRect.centerY() - (fm.descent + fm.ascent) * 0.5f
            canvas.drawText(ellipsized, chipRect.left + padH + dotReserve, baseline, drawTextPaint)
        } else {
            val drawX = (cx - textW * 0.5f).coerceIn(12f * density, (screenW - textW - 12f * density).coerceAtLeast(12f * density))
            val baseline = (cy - (fm.descent + fm.ascent) * 0.5f)
                .coerceIn(36f * density, screenH - 24f * density)

            drawTextHaloPaint.textSize = drawTextPaint.textSize
            drawTextHaloPaint.strokeWidth = 4.5f * density
            drawTextHaloPaint.color = Color.argb((210 * alphaT).toInt(), 6, 8, 12)
            canvas.drawText(ellipsized, drawX, baseline, drawTextHaloPaint)

            drawTextPaint.color = withAlpha(palette.highlightArgb, (250 * alphaT).toInt())
            canvas.drawText(ellipsized, drawX, baseline, drawTextPaint)
        }
    }

    private fun drawHighlight(
        canvas: Canvas,
        w: Float,
        h: Float,
        item: VisualOverlayItem,
        palette: VisualAccentPalette,
        enterT: Float
    ) {
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.4f)
        val pad = (4f + pulse * 2f + (1f - enterT) * 14f) * density
        val left = (item.left01 * w - pad).coerceIn(6f * density, w - 32f * density)
        val top = (item.top01 * h - pad).coerceIn(6f * density, h - 32f * density)
        val right = (item.right01 * w + pad).coerceIn(left + 24f * density, w - 6f * density)
        val bottom = (item.bottom01 * h + pad).coerceIn(top + 24f * density, h - 6f * density)
        boxRect.set(left, top, right, bottom)
        val cornerR = min(14f * density, min(boxRect.width(), boxRect.height()) * 0.25f)

        // 1. Translucent holographic fill
        fillPaint.color = withAlpha(palette.primaryArgb, ((28 + 20 * pulse) * enterT).toInt())
        canvas.drawRoundRect(boxRect, cornerR, cornerR, fillPaint)

        // 2. Subtle vertical scan beam sweeping inside highlight box
        clipPath.reset()
        clipPath.addRoundRect(boxRect, cornerR, cornerR, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        val scanCycle = (elapsedSec * 0.65f) % 1f
        val scanY = boxRect.top - boxRect.height() * 0.2f + scanCycle * (boxRect.height() * 1.4f)
        val beamHalf = max(14f * density, boxRect.height() * 0.18f)
        scanPaint.shader = LinearGradient(
            boxRect.left, scanY - beamHalf,
            boxRect.left, scanY + beamHalf,
            intArrayOf(
                Color.TRANSPARENT,
                withAlpha(palette.highlightArgb, (48 * enterT).toInt()),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(boxRect, scanPaint)
        scanPaint.shader = null
        canvas.restore()

        // 3. Soft outer glow halo + pulsing rounded rect outline
        glowPaint.strokeWidth = 7f * density
        glowPaint.color = withAlpha(palette.primaryArgb, ((42 + 26 * pulse) * enterT).toInt())
        canvas.drawRoundRect(boxRect, cornerR, cornerR, glowPaint)

        strokePaint.strokeWidth = 1.8f * density
        strokePaint.color = withAlpha(palette.primaryArgb, ((185 + 55 * pulse) * enterT).toInt())
        canvas.drawRoundRect(boxRect, cornerR, cornerR, strokePaint)

        // 4. Crisp Iron Man L-shaped corner reticles
        val arm = min(18f * density, min(boxRect.width(), boxRect.height()) * 0.34f).coerceAtLeast(8f * density)
        val inset = -2f * density
        val rl = boxRect.left + inset
        val rt = boxRect.top + inset
        val rr = boxRect.right - inset
        val rb = boxRect.bottom - inset
        strokePaint.strokeWidth = 2.8f * density
        strokePaint.color = withAlpha(palette.highlightArgb, (245 * enterT).toInt())

        // Top-left L
        canvas.drawLine(rl, rt + arm, rl, rt, strokePaint)
        canvas.drawLine(rl, rt, rl + arm, rt, strokePaint)
        // Top-right L
        canvas.drawLine(rr - arm, rt, rr, rt, strokePaint)
        canvas.drawLine(rr, rt, rr, rt + arm, strokePaint)
        // Bottom-left L
        canvas.drawLine(rl, rb - arm, rl, rb, strokePaint)
        canvas.drawLine(rl, rb, rl + arm, rb, strokePaint)
        // Bottom-right L
        canvas.drawLine(rr - arm, rb, rr, rb, strokePaint)
        canvas.drawLine(rr, rb - arm, rr, rb, strokePaint)

        // 5. Floating label chip above or below box
        if (item.title.isNotBlank() || item.subtitle.isNotBlank()) {
            drawFloatingLabelChip(canvas, w, h, boxRect, item.title, item.subtitle, palette, enterT)
        }
    }

    private fun drawCircle(
        canvas: Canvas,
        w: Float,
        h: Float,
        item: VisualOverlayItem,
        palette: VisualAccentPalette,
        enterT: Float,
        enteredSec: Float
    ) {
        val cx = item.centerX01 * w
        val cy = item.centerY01 * h
        val rawW = item.width01 * w
        val rawH = item.height01 * h
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.6f)
        val breathe = (pulse * 2.5f) * density

        val rx = (rawW * 0.58f + 12f * density).coerceIn(28f * density, w * 0.44f) + breathe
        val ry = (rawH * 0.58f + 12f * density).coerceIn(28f * density, h * 0.38f) + breathe
        ovalRect.set(cx - rx, cy - ry, cx + rx, cy + ry)

        // 1. Subtle translucent core tint
        fillPaint.color = withAlpha(palette.primaryArgb, ((18 + 14 * pulse) * enterT).toInt())
        canvas.drawOval(ovalRect, fillPaint)

        // 2. Animated rotating dashed outer targeting ring + 4 cardinal ticks
        val outerPad = 8.5f * density
        outerRingRect.set(cx - rx - outerPad, cy - ry - outerPad, cx + rx + outerPad, cy + ry + outerPad)
        canvas.save()
        canvas.rotate((elapsedSec * 28f) % 360f, cx, cy)
        dashedRingPaint.color = withAlpha(palette.primaryArgb, (150 * enterT).toInt())
        canvas.drawOval(outerRingRect, dashedRingPaint)
        canvas.restore()

        val tickLen = 7f * density
        strokePaint.strokeWidth = 2f * density
        strokePaint.color = withAlpha(palette.highlightArgb, (220 * enterT).toInt())
        canvas.drawLine(cx, outerRingRect.top - tickLen * 0.4f, cx, outerRingRect.top + tickLen * 0.7f, strokePaint)
        canvas.drawLine(cx, outerRingRect.bottom - tickLen * 0.7f, cx, outerRingRect.bottom + tickLen * 0.4f, strokePaint)
        canvas.drawLine(outerRingRect.left - tickLen * 0.4f, cy, outerRingRect.left + tickLen * 0.7f, cy, strokePaint)
        canvas.drawLine(outerRingRect.right - tickLen * 0.7f, cy, outerRingRect.right + tickLen * 0.4f, cy, strokePaint)

        // 3. Laser stroke-drawn glowing main oval/circle
        val sweepDeg = (easeOutCubic((enteredSec / 0.38f).coerceIn(0f, 1f)) * 360f).coerceAtLeast(18f)
        glowPaint.strokeWidth = 8.5f * density
        glowPaint.color = withAlpha(palette.primaryArgb, ((54 + 28 * pulse) * enterT).toInt())
        canvas.drawArc(ovalRect, -90f, sweepDeg, false, glowPaint)

        strokePaint.strokeWidth = 2.6f * density
        strokePaint.color = withAlpha(palette.highlightArgb, ((215 + 40 * pulse) * enterT).toInt())
        canvas.drawArc(ovalRect, -90f, sweepDeg, false, strokePaint)

        // 4. Floating label chip above or below ring
        if (item.title.isNotBlank() || item.subtitle.isNotBlank()) {
            drawFloatingLabelChip(canvas, w, h, outerRingRect, item.title, item.subtitle, palette, enterT)
        }
    }

    private fun drawCallout(
        canvas: Canvas,
        w: Float,
        h: Float,
        item: VisualOverlayItem,
        palette: VisualAccentPalette,
        enterT: Float
    ) {
        val tx = (item.centerX01 * w).coerceIn(18f * density, w - 18f * density)
        val ty = (item.centerY01 * h).coerceIn(28f * density, h - 28f * density)
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 5.0f)

        // 1. Target beacon + expanding sonar pulse right on target center
        val sonarT = (elapsedSec * 1.1f) % 1f
        strokePaint.strokeWidth = 1.6f * density
        strokePaint.color = withAlpha(palette.primaryArgb, ((1f - sonarT) * 190f * enterT).toInt())
        canvas.drawCircle(tx, ty, (5f + sonarT * 18f) * density, strokePaint)

        fillPaint.color = withAlpha(palette.primaryArgb, (110 * enterT).toInt())
        canvas.drawCircle(tx, ty, (7.5f + pulse * 2f) * density, fillPaint)
        fillPaint.color = withAlpha(palette.highlightArgb, (250 * enterT).toInt())
        canvas.drawCircle(tx, ty, 3.8f * density, fillPaint)

        // 2. Measure floating Stark explanation card
        val displayTitle = item.title.ifBlank { "Target" }
        val displaySub = item.subtitle.trim()
        val maxCardW = (w * 0.72f).coerceIn(170f * density, 276f * density)
        val padH = 14f * density
        val padV = 10f * density
        val innerMaxW = (maxCardW - padH * 2f).toInt().coerceAtLeast(1)

        titlePaint.color = Color.argb((248 * enterT).toInt(), 245, 247, 250)
        subtitlePaint.color = Color.argb((215 * enterT).toInt(), 186, 196, 210)

        val titleLayout = buildStaticLayout(displayTitle, titlePaint, innerMaxW, maxLines = 2)
        val subLayout = if (displaySub.isNotEmpty()) {
            buildStaticLayout(displaySub, subtitlePaint, innerMaxW, maxLines = 3)
        } else null

        val contentW = max(
            maxLineWidth(titleLayout),
            subLayout?.let { maxLineWidth(it) } ?: 0f
        ).coerceIn(84f * density, innerMaxW.toFloat())
        val cardW = contentW + padH * 2f + 10f * density
        val gap = if (subLayout != null) 4f * density else 0f
        val cardH = padV * 2f + titleLayout.height + gap + (subLayout?.height ?: 0)

        val placeBelow = ty < h * 0.44f
        val verticalGap = 54f * density
        val cardTop = if (placeBelow) {
            (ty + verticalGap).coerceAtMost(h - cardH - 36f * density)
        } else {
            (ty - verticalGap - cardH).coerceAtLeast(64f * density)
        }
        val desiredLeft = if (tx > w * 0.62f) {
            tx - cardW * 0.78f
        } else if (tx < w * 0.38f) {
            tx - cardW * 0.22f
        } else {
            tx - cardW * 0.5f
        }
        val cardLeft = desiredLeft.coerceIn(14f * density, (w - cardW - 14f * density).coerceAtLeast(14f * density))
        cardRect.set(cardLeft, cardTop, cardLeft + cardW, cardTop + cardH)

        // 3. Curved glowing Bezier arrow from card edge to target center (stopping cleanly at beacon rim)
        val startX = tx.coerceIn(cardRect.left + 20f * density, cardRect.right - 20f * density)
        val startY = if (placeBelow) cardRect.top else cardRect.bottom
        val dx = tx - startX
        val dy = ty - startY
        val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
        val stopDist = 11f * density
        val endX = tx - (dx / dist) * min(stopDist, dist * 0.35f)
        val endY = ty - (dy / dist) * min(stopDist, dist * 0.35f)

        val ctrlOffset = (if (tx >= w * 0.5f) -22f else 22f) * density
        val ctrlX = (startX + endX) * 0.5f + ctrlOffset
        val ctrlY = (startY + endY) * 0.5f

        arrowPath.reset()
        arrowPath.moveTo(startX, startY)
        arrowPath.quadTo(ctrlX, ctrlY, endX, endY)

        glowPaint.strokeWidth = 6.5f * density
        glowPaint.color = withAlpha(palette.primaryArgb, ((62 + 24 * pulse) * enterT).toInt())
        canvas.drawPath(arrowPath, glowPaint)

        strokePaint.strokeWidth = 2.4f * density
        strokePaint.color = withAlpha(palette.highlightArgb, (242 * enterT).toInt())
        canvas.drawPath(arrowPath, strokePaint)

        // Arrowhead aligned with tangent at t=1 (ctrl -> end)
        val angle = atan2((endY - ctrlY).toDouble(), (endX - ctrlX).toDouble())
        val headLen = 11f * density
        val headSpread = 0.48
        val x1 = endX - headLen * cos(angle - headSpread).toFloat()
        val y1 = endY - headLen * sin(angle - headSpread).toFloat()
        val x2 = endX - headLen * cos(angle + headSpread).toFloat()
        val y2 = endY - headLen * sin(angle + headSpread).toFloat()
        arrowHeadPath.reset()
        arrowHeadPath.moveTo(endX, endY)
        arrowHeadPath.lineTo(x1, y1)
        arrowHeadPath.lineTo(x2, y2)
        arrowHeadPath.close()
        fillPaint.color = withAlpha(palette.highlightArgb, (248 * enterT).toInt())
        canvas.drawPath(arrowHeadPath, fillPaint)

        // 4. Floating Stark explanation card
        val r = 13f * density
        fillPaint.color = Color.argb((84 * enterT).toInt(), 0, 0, 0)
        canvas.drawRoundRect(
            cardRect.left - 2f * density,
            cardRect.top + 3f * density,
            cardRect.right + 2f * density,
            cardRect.bottom + 6f * density,
            r + 2f * density,
            r + 2f * density,
            fillPaint
        )

        chipBgPaint.color = withAlpha(0xFF080A0E.toInt(), (219 * enterT).toInt()) // #DB080A0E
        canvas.drawRoundRect(cardRect, r, r, chipBgPaint)

        // Left accent pillar inside card
        fillPaint.color = withAlpha(palette.primaryArgb, (225 * enterT).toInt())
        canvas.drawRoundRect(
            cardRect.left + 5f * density,
            cardRect.top + 8f * density,
            cardRect.left + 8f * density,
            cardRect.bottom - 8f * density,
            2f * density,
            2f * density,
            fillPaint
        )

        chipBorderPaint.color = withAlpha(palette.primaryArgb, (165 * enterT).toInt())
        canvas.drawRoundRect(cardRect, r, r, chipBorderPaint)

        canvas.save()
        canvas.translate(cardRect.left + padH + 4f * density, cardRect.top + padV)
        titleLayout.draw(canvas)
        if (subLayout != null) {
            canvas.translate(0f, titleLayout.height + gap)
            subLayout.draw(canvas)
        }
        canvas.restore()
    }

    private fun drawFloatingLabelChip(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        anchorRect: RectF,
        title: String,
        subtitle: String,
        palette: VisualAccentPalette,
        enterT: Float
    ) {
        val labelText = buildString {
            if (title.isNotBlank()) append(title.trim())
            if (subtitle.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(subtitle.trim())
            }
        }.take(64)
        if (labelText.isEmpty()) return

        titlePaint.color = Color.argb((248 * enterT).toInt(), 245, 247, 250)
        val textW = titlePaint.measureText(labelText)
        val maxChipW = screenW - 28f * density
        val chipW = (textW + 30f * density).coerceAtMost(maxChipW)
        val chipH = 30f * density
        val gap = 10f * density

        val preferTop = anchorRect.top - gap - chipH
        val chipTop = if (preferTop >= 52f * density) {
            preferTop
        } else {
            (anchorRect.bottom + gap).coerceAtMost(screenH - chipH - 24f * density)
        }
        val chipLeft = (anchorRect.centerX() - chipW * 0.5f)
            .coerceIn(12f * density, (screenW - chipW - 12f * density).coerceAtLeast(12f * density))
        chipRect.set(chipLeft, chipTop, chipLeft + chipW, chipTop + chipH)
        val radius = chipH * 0.5f

        // Shadow + Stark glass capsule
        fillPaint.color = Color.argb((78 * enterT).toInt(), 0, 0, 0)
        canvas.drawRoundRect(
            chipRect.left - 1.5f * density,
            chipRect.top + 2f * density,
            chipRect.right + 1.5f * density,
            chipRect.bottom + 4f * density,
            radius,
            radius,
            fillPaint
        )
        chipBgPaint.color = withAlpha(0xFF080A0E.toInt(), (222 * enterT).toInt())
        canvas.drawRoundRect(chipRect, radius, radius, chipBgPaint)
        chipBorderPaint.color = withAlpha(palette.primaryArgb, (180 * enterT).toInt())
        canvas.drawRoundRect(chipRect, radius, radius, chipBorderPaint)

        // Glowing accent dot
        fillPaint.color = withAlpha(palette.highlightArgb, (245 * enterT).toInt())
        canvas.drawCircle(chipRect.left + 12f * density, chipRect.centerY(), 3.2f * density, fillPaint)

        // Ellipsized single-line chip text
        val availTextW = (chipW - 28f * density).coerceAtLeast(24f * density)
        val ellipsized = TextUtils.ellipsize(labelText, titlePaint, availTextW, TextUtils.TruncateAt.END).toString()
        val baseline = chipRect.centerY() - (titlePaint.descent() + titlePaint.ascent()) * 0.5f
        canvas.drawText(ellipsized, chipRect.left + 21f * density, baseline, titlePaint)
    }

    private fun buildStaticLayout(text: String, paint: TextPaint, widthPx: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.15f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    private fun maxLineWidth(layout: StaticLayout): Float {
        var maxW = 0f
        for (i in 0 until layout.lineCount) {
            maxW = max(maxW, layout.getLineWidth(i))
        }
        return maxW
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }
}

/**
 * Compact floating Stark holographic HUD Card rendered via TYPE_ACCESSIBILITY_OVERLAY
 * (FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL). Touches outside the card pass straight through
 * to the app underneath; tapping the top-right × button (or swiping horizontally) dismisses cleanly.
 */
class JarvisVisualCardView(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onDismissRequested: (String) -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private var currentItem: VisualOverlayItem? = null
    private var stackIndex: Int = 1
    private var stackTotal: Int = 1
    private var theme: HudColorTheme = HudColorTheme.JARVIS_AMBER

    private var animator: ValueAnimator? = null
    private var entranceStartUptimeMs: Long = SystemClock.uptimeMillis()
    private var elapsedSec: Float = 0f

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var dragOffsetX = 0f
    private var draggingHorizontally = false

    private val cardRect = RectF()
    private val closeHitRect = RectF()
    private val closeVisualRect = RectF()
    private val tileRect = RectF()
    private val barRect = RectF()

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val tagPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = 9.5f * density
        letterSpacing = 0.14f
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = 15f * density
        color = Color.rgb(245, 247, 250)
    }
    private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textSize = 11.5f * density
        color = Color.rgb(168, 178, 194)
    }
    private val itemTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = 13f * density
        color = Color.rgb(238, 242, 247)
    }
    private val itemDetailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textSize = 11.2f * density
        color = Color.rgb(160, 172, 190)
    }
    private val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 10.5f * density
    }
    private val statLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textSize = 10f * density
        letterSpacing = 0.06f
        color = Color.rgb(162, 174, 192)
    }
    private val statValuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 16f * density
        color = Color.rgb(248, 250, 252)
    }
    private val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
    }

    private data class MeasuredRow(
        val entry: VisualEntryItem,
        val index: Int,
        val titleLayout: StaticLayout,
        val detailLayout: StaticLayout?,
        val heightPx: Float
    )

    private var measuredCardW = 0f
    private var measuredCardH = 0f
    private var measuredTitleLayout: StaticLayout? = null
    private var measuredSubtitleLayout: StaticLayout? = null
    private var measuredRows: List<MeasuredRow> = emptyList()
    private var measuredHeaderH = 0f

    init {
        setWillNotDraw(false)
    }

    fun updateCard(
        item: VisualOverlayItem,
        stackIndex: Int,
        stackTotal: Int,
        theme: HudColorTheme
    ) {
        val isNewId = currentItem?.id != item.id
        currentItem = item
        this.stackIndex = stackIndex
        this.stackTotal = stackTotal
        this.theme = theme
        dragOffsetX = 0f
        if (isNewId) {
            entranceStartUptimeMs = SystemClock.uptimeMillis()
        }
        startAnimation()
        requestLayout()
        invalidate()
    }

    fun stopAnimation() {
        animator?.cancel()
        animator = null
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    private fun startAnimation() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 4_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsedSec = (SystemClock.uptimeMillis() - entranceStartUptimeMs) / 1000f
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val dm = resources.displayMetrics
        val shadowPad = (6f * density)
        val cardW = (dm.widthPixels * 0.86f).coerceIn(272f * density, 356f * density)
        val maxCardH = (dm.heightPixels * 0.52f).coerceAtLeast(180f * density)
        measuredCardW = cardW

        val item = currentItem
        if (item == null) {
            setMeasuredDimension(1, 1)
            return
        }

        val padH = 16f * density
        val padTop = 14f * density
        val padBottom = 16f * density
        val closeReserve = 36f * density
        val headerTextW = (cardW - padH * 2f - closeReserve).toInt().coerceAtLeast(80)

        val tagRowH = 16f * density
        val titleText = item.title.trim().ifBlank { presetDisplayLabel(item.preset) }
        measuredTitleLayout = buildStaticLayout(titleText, titlePaint, headerTextW, maxLines = 2)
        measuredSubtitleLayout = item.subtitle.trim().takeIf { it.isNotEmpty() }?.let {
            buildStaticLayout(it, subtitlePaint, headerTextW, maxLines = 2)
        }

        val headerH = padTop + tagRowH + 4f * density +
            (measuredTitleLayout?.height ?: 0) +
            (measuredSubtitleLayout?.let { 3f * density + it.height } ?: 0f) +
            10f * density
        measuredHeaderH = headerH

        val bodyH = measureBody(item, cardW - padH * 2f)
        val totalH = (headerH + (if (bodyH > 0f) 10f * density + bodyH else 0f) + padBottom)
            .coerceAtMost(maxCardH)
        measuredCardH = totalH

        val totalW = (cardW + shadowPad * 2f).toInt()
        val totalMeasuredH = (totalH + shadowPad * 2f).toInt()
        setMeasuredDimension(totalW, totalMeasuredH)
    }

    private fun measureBody(item: VisualOverlayItem, contentW: Float): Float {
        measuredRows = emptyList()
        val entries = item.items
        if (entries.isEmpty()) return 0f

        return when (item.preset) {
            VisualPreset.STATS -> {
                val visible = entries.take(8)
                val rowCount = (visible.size + 1) / 2
                val tileH = 62f * density
                val gap = 8f * density
                rowCount * tileH + max(0, rowCount - 1) * gap
            }

            VisualPreset.TIMELINE,
            VisualPreset.BULLET_POINTS,
            VisualPreset.STEPS -> {
                val visible = entries.take(8)
                val leftColW = when (item.preset) {
                    VisualPreset.STEPS -> 30f * density
                    VisualPreset.TIMELINE -> 22f * density
                    else -> 16f * density
                }
                val textW = (contentW - leftColW).toInt().coerceAtLeast(60)
                val rowGap = 9f * density
                val rows = mutableListOf<MeasuredRow>()
                var total = 0f
                visible.forEachIndexed { idx, entry ->
                    val titleStr = if (item.preset == VisualPreset.TIMELINE && entry.time.isNotBlank()) {
                        "${entry.time}  ·  ${entry.title}"
                    } else {
                        entry.title
                    }
                    val tLayout = buildStaticLayout(titleStr, itemTitlePaint, textW, maxLines = 2)
                    val dLayout = entry.detail.trim().takeIf { it.isNotEmpty() }?.let {
                        buildStaticLayout(it, itemDetailPaint, textW, maxLines = 2)
                    }
                    val minRowH = if (item.preset == VisualPreset.STEPS) 26f * density else 20f * density
                    val h = max(minRowH, tLayout.height + (dLayout?.let { 2f * density + it.height } ?: 0f))
                    rows.add(MeasuredRow(entry, idx, tLayout, dLayout, h))
                    total += h + if (idx < visible.lastIndex) rowGap else 0f
                }
                measuredRows = rows
                total
            }

            else -> 0f
        }
    }

    override fun onDraw(canvas: Canvas) {
        val item = currentItem ?: return
        val palette = VisualOverlayColors.resolvePalette(item.accentColor, theme)
        val enteredSec = ((SystemClock.uptimeMillis() - entranceStartUptimeMs) / 1000f).coerceAtLeast(0f)
        val enterT = easeOutCubic((enteredSec / 0.24f).coerceIn(0f, 1f))
        val swipeAlpha = (1f - (abs(dragOffsetX) / (measuredCardW * 0.7f))).coerceIn(0.25f, 1f)
        val alpha = enterT * swipeAlpha

        val shadowPad = 6f * density
        val slideY = (1f - enterT) * -10f * density
        cardRect.set(
            shadowPad + dragOffsetX,
            shadowPad + slideY,
            shadowPad + measuredCardW + dragOffsetX,
            shadowPad + measuredCardH + slideY
        )
        val cornerR = 16f * density

        // 1. Ambient drop shadow for high contrast over bright white apps
        shadowPaint.color = Color.argb((96 * alpha).toInt(), 0, 0, 0)
        canvas.drawRoundRect(
            cardRect.left - 2f * density,
            cardRect.top + 3f * density,
            cardRect.right + 2f * density,
            cardRect.bottom + 6f * density,
            cornerR + 2f * density,
            cornerR + 2f * density,
            shadowPaint
        )

        // 2. Dark translucent Stark glass (#DB080A0E)
        bgPaint.color = withAlpha(0xFF080A0E.toInt(), (219 * alpha).toInt())
        canvas.drawRoundRect(cardRect, cornerR, cornerR, bgPaint)

        // 3. Subtle top-left holographic accent glow sheen
        sheenPaint.shader = RadialGradient(
            cardRect.left + 36f * density,
            cardRect.top + 18f * density,
            cardRect.width() * 0.72f,
            intArrayOf(withAlpha(palette.primaryArgb, (34 * alpha).toInt()), Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(cardRect, cornerR, cornerR, sheenPaint)
        sheenPaint.shader = null

        // 4. Accent hairline border
        borderPaint.color = withAlpha(palette.primaryArgb, (150 * alpha).toInt())
        canvas.drawRoundRect(cardRect, cornerR, cornerR, borderPaint)

        // 5. Header row: glowing indicator + preset label + optional stack badge + title + subtitle + × close
        val padH = 16f * density
        val contentLeft = cardRect.left + padH
        val headerTop = cardRect.top + 14f * density

        // Glowing dot + preset micro-label
        fillPaint.color = withAlpha(palette.highlightArgb, (240 * alpha).toInt())
        canvas.drawCircle(contentLeft + 4f * density, headerTop + 6f * density, 3.2f * density, fillPaint)

        tagPaint.color = withAlpha(palette.primaryArgb, (230 * alpha).toInt())
        val progressSuffix = buildHeaderSuffix(item)
        val headerTag = buildString {
            append(presetDisplayLabel(item.preset))
            if (progressSuffix.isNotEmpty()) append("  ·  ").append(progressSuffix)
            if (stackTotal > 1) append("  ·  $stackIndex/$stackTotal")
        }
        canvas.drawText(headerTag, contentLeft + 13f * density, headerTop + 9.5f * density, tagPaint)

        // Close button (×) top-right
        val closeSize = 26f * density
        val closeRight = cardRect.right - 12f * density
        val closeTop = cardRect.top + 12f * density
        closeVisualRect.set(closeRight - closeSize, closeTop, closeRight, closeTop + closeSize)
        closeHitRect.set(
            closeVisualRect.left - 12f * density,
            closeVisualRect.top - 10f * density,
            closeVisualRect.right + 12f * density,
            closeVisualRect.bottom + 12f * density
        )
        fillPaint.color = Color.argb((40 * alpha).toInt(), 255, 255, 255)
        canvas.drawCircle(closeVisualRect.centerX(), closeVisualRect.centerY(), closeSize * 0.5f, fillPaint)
        strokePaint.strokeWidth = 1.7f * density
        strokePaint.color = Color.argb((220 * alpha).toInt(), 236, 240, 246)
        val crossR = 4.6f * density
        val ccx = closeVisualRect.centerX()
        val ccy = closeVisualRect.centerY()
        canvas.drawLine(ccx - crossR, ccy - crossR, ccx + crossR, ccy + crossR, strokePaint)
        canvas.drawLine(ccx + crossR, ccy - crossR, ccx - crossR, ccy + crossR, strokePaint)

        // Title & subtitle
        var cursorY = headerTop + 20f * density
        measuredTitleLayout?.let { tl ->
            titlePaint.color = Color.argb((248 * alpha).toInt(), 245, 247, 250)
            canvas.save()
            canvas.translate(contentLeft, cursorY)
            tl.draw(canvas)
            canvas.restore()
            cursorY += tl.height
        }
        measuredSubtitleLayout?.let { sl ->
            cursorY += 3f * density
            subtitlePaint.color = Color.argb((210 * alpha).toInt(), 168, 178, 194)
            canvas.save()
            canvas.translate(contentLeft, cursorY)
            sl.draw(canvas)
            canvas.restore()
        }

        // 6. Divider + preset body (clipped cleanly inside card bounds)
        val bodyTop = cardRect.top + measuredHeaderH
        if (item.items.isNotEmpty()) {
            dividerPaint.shader = LinearGradient(
                contentLeft, bodyTop,
                cardRect.right - padH, bodyTop,
                intArrayOf(
                    withAlpha(palette.primaryArgb, (110 * alpha).toInt()),
                    Color.argb((38 * alpha).toInt(), 255, 255, 255),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.65f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawLine(contentLeft, bodyTop, cardRect.right - padH, bodyTop, dividerPaint)
            dividerPaint.shader = null

            val bodyStartY = bodyTop + 10f * density
            val bodyClipBottom = cardRect.bottom - 10f * density
            canvas.save()
            canvas.clipRect(cardRect.left, bodyStartY - 2f * density, cardRect.right, bodyClipBottom)
            when (item.preset) {
                VisualPreset.TIMELINE -> drawTimelineBody(canvas, contentLeft, bodyStartY, palette, alpha)
                VisualPreset.BULLET_POINTS -> drawBulletBody(canvas, contentLeft, bodyStartY, palette, alpha)
                VisualPreset.STEPS -> drawStepsBody(canvas, contentLeft, bodyStartY, cardRect.width() - padH * 2f, palette, alpha)
                VisualPreset.STATS -> drawStatsBody(canvas, contentLeft, bodyStartY, cardRect.width() - padH * 2f, item.items, palette, alpha)
                else -> Unit
            }
            canvas.restore()
        }

        // 7. Subtle bottom countdown progress bar
        if (item.durationSec > 0f && item.expiresAtMs > item.createdAtMs) {
            val totalMs = (item.expiresAtMs - item.createdAtMs).toFloat().coerceAtLeast(1f)
            val remMs = (item.expiresAtMs - clock()).toFloat().coerceIn(0f, totalMs)
            val frac = (remMs / totalMs).coerceIn(0f, 1f)
            val trackLeft = cardRect.left + 16f * density
            val trackRight = cardRect.right - 16f * density
            val barY = cardRect.bottom - 5.5f * density
            val barH = 2.4f * density

            barRect.set(trackLeft, barY, trackRight, barY + barH)
            fillPaint.color = Color.argb((30 * alpha).toInt(), 255, 255, 255)
            canvas.drawRoundRect(barRect, barH, barH, fillPaint)

            val fillRight = trackLeft + (trackRight - trackLeft) * frac
            barRect.set(trackLeft, barY, fillRight, barY + barH)
            fillPaint.color = withAlpha(palette.primaryArgb, (210 * alpha).toInt())
            canvas.drawRoundRect(barRect, barH, barH, fillPaint)
        }
    }

    private fun drawTimelineBody(
        canvas: Canvas,
        left: Float,
        startY: Float,
        palette: VisualAccentPalette,
        alpha: Float
    ) {
        if (measuredRows.isEmpty()) return
        val railX = left + 7f * density
        val rowGap = 9f * density
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.8f)

        // Compute dot Y centers to draw continuous vertical glowing rail
        val dotYs = FloatArray(measuredRows.size)
        var y = startY
        for (i in measuredRows.indices) {
            dotYs[i] = y + 7.5f * density
            y += measuredRows[i].heightPx + rowGap
        }
        if (dotYs.size >= 2) {
            strokePaint.strokeWidth = 1.8f * density
            strokePaint.color = withAlpha(palette.primaryArgb, (92 * alpha).toInt())
            canvas.drawLine(railX, dotYs.first(), railX, dotYs.last(), strokePaint)
        }

        var rowY = startY
        for (i in measuredRows.indices) {
            val row = measuredRows[i]
            val dotY = dotYs[i]
            val st = row.entry.status.lowercase()
            val isDone = row.entry.done || st in setOf("done", "complete", "completed")
            val isActive = st in setOf("active", "current", "now", "in_progress")

            when {
                isActive -> {
                    fillPaint.color = withAlpha(palette.primaryArgb, ((58 + 38 * pulse) * alpha).toInt())
                    canvas.drawCircle(railX, dotY, (7.5f + pulse * 1.5f) * density, fillPaint)
                    fillPaint.color = withAlpha(palette.highlightArgb, (250 * alpha).toInt())
                    canvas.drawCircle(railX, dotY, 4.0f * density, fillPaint)
                }

                isDone -> {
                    fillPaint.color = withAlpha(0xFF34D399.toInt(), (235 * alpha).toInt())
                    canvas.drawCircle(railX, dotY, 4.4f * density, fillPaint)
                    fillPaint.color = Color.argb((240 * alpha).toInt(), 8, 10, 14)
                    canvas.drawCircle(railX, dotY, 1.5f * density, fillPaint)
                }

                else -> {
                    fillPaint.color = Color.argb((240 * alpha).toInt(), 12, 16, 22)
                    canvas.drawCircle(railX, dotY, 4.2f * density, fillPaint)
                    strokePaint.strokeWidth = 1.6f * density
                    strokePaint.color = withAlpha(palette.primaryArgb, (185 * alpha).toInt())
                    canvas.drawCircle(railX, dotY, 4.2f * density, strokePaint)
                }
            }

            itemTitlePaint.color = if (isActive) {
                withAlpha(palette.highlightArgb, (252 * alpha).toInt())
            } else {
                Color.argb(((if (isDone) 195 else 242) * alpha).toInt(), 238, 242, 247)
            }
            itemDetailPaint.color = Color.argb((200 * alpha).toInt(), 160, 172, 190)

            canvas.save()
            canvas.translate(left + 22f * density, rowY)
            row.titleLayout.draw(canvas)
            row.detailLayout?.let { dl ->
                canvas.translate(0f, row.titleLayout.height + 2f * density)
                dl.draw(canvas)
            }
            canvas.restore()

            rowY += row.heightPx + rowGap
        }
    }

    private fun drawBulletBody(
        canvas: Canvas,
        left: Float,
        startY: Float,
        palette: VisualAccentPalette,
        alpha: Float
    ) {
        val rowGap = 9f * density
        var rowY = startY
        for (row in measuredRows) {
            val dotX = left + 4.5f * density
            val dotY = rowY + 7.5f * density
            fillPaint.color = withAlpha(palette.primaryArgb, (68 * alpha).toInt())
            canvas.drawCircle(dotX, dotY, 5.2f * density, fillPaint)
            fillPaint.color = withAlpha(palette.highlightArgb, (242 * alpha).toInt())
            canvas.drawCircle(dotX, dotY, 2.5f * density, fillPaint)

            itemTitlePaint.color = Color.argb((242 * alpha).toInt(), 238, 242, 247)
            itemDetailPaint.color = Color.argb((200 * alpha).toInt(), 160, 172, 190)

            canvas.save()
            canvas.translate(left + 16f * density, rowY)
            row.titleLayout.draw(canvas)
            row.detailLayout?.let { dl ->
                canvas.translate(0f, row.titleLayout.height + 2f * density)
                dl.draw(canvas)
            }
            canvas.restore()

            rowY += row.heightPx + rowGap
        }
    }

    private fun drawStepsBody(
        canvas: Canvas,
        left: Float,
        startY: Float,
        contentW: Float,
        palette: VisualAccentPalette,
        alpha: Float
    ) {
        val rowGap = 9f * density
        var rowY = startY
        for (row in measuredRows) {
            val st = row.entry.status.lowercase()
            val isDone = row.entry.done || st in setOf("done", "complete", "completed")
            val isActive = st in setOf("active", "current", "now", "in_progress")

            if (isActive) {
                tileRect.set(
                    left - 4f * density,
                    rowY - 3f * density,
                    left + contentW + 4f * density,
                    rowY + row.heightPx + 3f * density
                )
                fillPaint.color = withAlpha(palette.primaryArgb, (28 * alpha).toInt())
                canvas.drawRoundRect(tileRect, 9f * density, 9f * density, fillPaint)
            }

            val badgeR = 10.5f * density
            val bx = left + badgeR
            val by = rowY + badgeR
            when {
                isDone -> {
                    fillPaint.color = withAlpha(0xFF34D399.toInt(), (230 * alpha).toInt())
                    canvas.drawCircle(bx, by, badgeR, fillPaint)
                    badgePaint.color = Color.argb((250 * alpha).toInt(), 8, 12, 16)
                }

                isActive -> {
                    fillPaint.color = withAlpha(palette.primaryArgb, (235 * alpha).toInt())
                    canvas.drawCircle(bx, by, badgeR, fillPaint)
                    badgePaint.color = Color.argb((250 * alpha).toInt(), 8, 10, 14)
                }

                else -> {
                    fillPaint.color = Color.argb((220 * alpha).toInt(), 18, 22, 30)
                    canvas.drawCircle(bx, by, badgeR, fillPaint)
                    strokePaint.strokeWidth = 1.25f * density
                    strokePaint.color = withAlpha(palette.primaryArgb, (160 * alpha).toInt())
                    canvas.drawCircle(bx, by, badgeR, strokePaint)
                    badgePaint.color = withAlpha(palette.highlightArgb, (230 * alpha).toInt())
                }
            }
            val badgeText = if (isDone) "✓" else String.format("%02d", row.index + 1)
            val badgeBase = by - (badgePaint.descent() + badgePaint.ascent()) * 0.5f
            canvas.drawText(badgeText, bx, badgeBase, badgePaint)

            itemTitlePaint.color = if (isActive) {
                withAlpha(palette.highlightArgb, (252 * alpha).toInt())
            } else {
                Color.argb(((if (isDone) 190 else 242) * alpha).toInt(), 238, 242, 247)
            }
            itemDetailPaint.color = Color.argb((200 * alpha).toInt(), 160, 172, 190)

            canvas.save()
            canvas.translate(left + 30f * density, rowY + 1f * density)
            row.titleLayout.draw(canvas)
            row.detailLayout?.let { dl ->
                canvas.translate(0f, row.titleLayout.height + 2f * density)
                dl.draw(canvas)
            }
            canvas.restore()

            rowY += row.heightPx + rowGap
        }
    }

    private fun drawStatsBody(
        canvas: Canvas,
        left: Float,
        startY: Float,
        contentW: Float,
        entries: List<VisualEntryItem>,
        palette: VisualAccentPalette,
        alpha: Float
    ) {
        val visible = entries.take(8)
        val gap = 8f * density
        val colW = (contentW - gap) * 0.5f
        val tileH = 62f * density
        val tileR = 11f * density

        for (i in visible.indices) {
            val entry = visible[i]
            val row = i / 2
            val col = i % 2
            val isSoloLast = (i == visible.lastIndex && col == 0)
            val x = left + col * (colW + gap)
            val w = if (isSoloLast) contentW else colW
            val y = startY + row * (tileH + gap)

            tileRect.set(x, y, x + w, y + tileH)
            fillPaint.color = Color.argb((24 * alpha).toInt(), 255, 255, 255)
            canvas.drawRoundRect(tileRect, tileR, tileR, fillPaint)
            strokePaint.strokeWidth = 1f * density
            strokePaint.color = withAlpha(palette.primaryArgb, (76 * alpha).toInt())
            canvas.drawRoundRect(tileRect, tileR, tileR, strokePaint)

            val pad = 10f * density
            val availW = (w - pad * 2f).coerceAtLeast(24f * density)

            statLabelPaint.color = Color.argb((205 * alpha).toInt(), 162, 174, 192)
            val labelEllip = TextUtils.ellipsize(
                entry.title.uppercase(),
                statLabelPaint,
                availW,
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(labelEllip, x + pad, y + 18f * density, statLabelPaint)

            val valText = entry.value.ifBlank { entry.title }
            statValuePaint.color = withAlpha(palette.highlightArgb, (250 * alpha).toInt())
            val valEllip = TextUtils.ellipsize(valText, statValuePaint, availW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(valEllip, x + pad, y + 39f * density, statValuePaint)

            if (entry.detail.isNotBlank()) {
                timePaint.color = withAlpha(palette.primaryArgb, (210 * alpha).toInt())
                val noteEllip = TextUtils.ellipsize(entry.detail, timePaint, availW, TextUtils.TruncateAt.END).toString()
                canvas.drawText(noteEllip, x + pad, y + 54f * density, timePaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val item = currentItem ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = event.x
                touchDownY = event.y
                dragOffsetX = 0f
                draggingHorizontally = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - touchDownX
                val dy = event.y - touchDownY
                if (!draggingHorizontally && abs(dx) > 12f * density && abs(dx) > abs(dy) * 1.2f) {
                    draggingHorizontally = true
                }
                if (draggingHorizontally) {
                    dragOffsetX = dx
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (draggingHorizontally) {
                    val shouldDismiss = abs(dragOffsetX) > 58f * density
                    dragOffsetX = 0f
                    draggingHorizontally = false
                    invalidate()
                    if (shouldDismiss) {
                        onDismissRequested(item.id)
                    }
                    return true
                }
                if (closeHitRect.contains(event.x, event.y)) {
                    onDismissRequested(item.id)
                    return true
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragOffsetX = 0f
                draggingHorizontally = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun presetDisplayLabel(preset: VisualPreset): String = when (preset) {
        VisualPreset.CUSTOM -> "CUSTOM HUD"
        VisualPreset.DRAW -> "DRAW"
        VisualPreset.TIMELINE -> "TIMELINE"
        VisualPreset.BULLET_POINTS -> "BRIEFING"
        VisualPreset.STEPS -> "STEPS"
        VisualPreset.STATS -> "TELEMETRY"
        VisualPreset.HIGHLIGHT -> "HIGHLIGHT"
        VisualPreset.CIRCLE -> "TARGET"
        VisualPreset.CALLOUT -> "CALLOUT"
    }

    private fun buildHeaderSuffix(item: VisualOverlayItem): String {
        if (item.preset != VisualPreset.STEPS || item.items.isEmpty()) return ""
        val doneCount = item.items.count {
            it.done || it.status.lowercase() in setOf("done", "complete", "completed")
        }
        val activeIdx = item.items.indexOfFirst {
            it.status.lowercase() in setOf("active", "current", "now", "in_progress")
        }
        return when {
            activeIdx >= 0 -> "${activeIdx + 1}/${item.items.size}"
            doneCount > 0 -> "$doneCount/${item.items.size} DONE"
            else -> "${item.items.size} STEPS"
        }
    }

    private fun buildStaticLayout(text: String, paint: TextPaint, widthPx: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.14f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }
}

/**
 * Floating Stark glass container hosting a strictly offline, transparent sandboxed Android WebView
 * for self-made bespoke HTML/CSS/SVG/Canvas visualisations (`preset == VisualPreset.CUSTOM`).
 * Touches outside this card pass 100% through to the underlying app.
 */
class JarvisCustomWebCardView(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onDismissRequested: (String) -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private var currentItem: VisualOverlayItem? = null
    private var lastLoadedKey: String = ""

    private val cardContainer: LinearLayout
    private val cardBgDrawable: GradientDrawable
    private val dotView: View
    private val badgeTextView: TextView
    private val titleTextView: TextView
    private val subtitleTextView: TextView
    private val closeButton: TextView
    private val dividerView: View
    private val webView: WebView
    private val countdownBar: CountdownBarView

    private var countdownAnimator: ValueAnimator? = null

    init {
        val outerPad = (6f * density).toInt()
        setPadding(outerPad, outerPad, outerPad, outerPad)

        cardBgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 16f * density
            setColor(0xDB080A0E.toInt())
            setStroke((1.25f * density).toInt().coerceAtLeast(1), 0x96F0B44C.toInt())
        }

        cardContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBgDrawable
            elevation = 8f * density
            clipToOutline = true
        }

        // 1. Stark Header Bar (glowing dot + CUSTOM HUD badge + title/subtitle + 1-tap × dismiss)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (14f * density).toInt(),
                (11f * density).toInt(),
                (10f * density).toInt(),
                (9f * density).toInt()
            )
        }

        val headerTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val tagRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        dotView = View(context).apply {
            val sz = (7f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = (6f * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFF3D6.toInt())
            }
        }
        badgeTextView = TextView(context).apply {
            text = "CUSTOM HUD"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.14f
            setTextColor(0xE6F0B44C.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tagRow.addView(dotView)
        tagRow.addView(badgeTextView)
        headerTextCol.addView(tagRow)

        titleTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(245, 247, 250))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (2f * density).toInt(), 0, 0)
        }
        headerTextCol.addView(titleTextView)

        subtitleTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(Color.rgb(168, 178, 194))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            setPadding(0, (2f * density).toInt(), 0, 0)
        }
        headerTextCol.addView(subtitleTextView)

        val closeBtnSize = (30f * density).toInt()
        closeButton = TextView(context).apply {
            text = "×"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(236, 240, 246))
            contentDescription = "Dismiss visual overlay"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(44, 255, 255, 255))
            }
            layoutParams = LinearLayout.LayoutParams(closeBtnSize, closeBtnSize).apply {
                marginStart = (8f * density).toInt()
                gravity = Gravity.TOP
            }
            setOnClickListener {
                currentItem?.id?.let { onDismissRequested(it) }
            }
        }

        headerRow.addView(headerTextCol)
        headerRow.addView(closeButton)
        cardContainer.addView(headerRow)

        // Divider hairline
        dividerView = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (1f * density).toInt().coerceAtLeast(1)
            ).apply {
                marginStart = (14f * density).toInt()
                marginEnd = (14f * density).toInt()
            }
            setBackgroundColor(0x55F0B44C)
        }
        cardContainer.addView(dividerView)

        // 2. Strictly sandboxed, offline transparent WebView
        webView = WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = true
            settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                blockNetworkLoads = true
                loadsImagesAutomatically = true
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean = true

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true
            }
        }
        cardContainer.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (300f * density).toInt()
            )
        )

        // 3. Subtle bottom auto-dismiss progress bar
        countdownBar = CountdownBarView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (8f * density).toInt()
            )
        }
        cardContainer.addView(countdownBar)

        addView(
            cardContainer,
            LayoutParams(
                (340f * density).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    fun updateCard(
        item: VisualOverlayItem,
        stackIndex: Int,
        stackTotal: Int,
        theme: HudColorTheme
    ) {
        currentItem = item
        val palette = VisualOverlayColors.resolvePalette(item.accentColor, theme)
        val accentHex = VisualOverlayColors.toHexRgb(palette.primaryArgb)

        // Update Stark styling
        cardBgDrawable.setStroke(
            (1.25f * density).toInt().coerceAtLeast(1),
            Color.argb(155, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
        )
        (dotView.background as? GradientDrawable)?.setColor(palette.highlightArgb)
        badgeTextView.setTextColor(
            Color.argb(232, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
        )
        badgeTextView.text = if (stackTotal > 1) "CUSTOM HUD  ·  $stackIndex/$stackTotal" else "CUSTOM HUD"
        dividerView.setBackgroundColor(
            Color.argb(95, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
        )

        titleTextView.text = item.title.trim().ifBlank { "Holographic Visual" }
        val cleanSub = item.subtitle.trim()
        if (cleanSub.isNotEmpty()) {
            subtitleTextView.text = cleanSub
            subtitleTextView.visibility = View.VISIBLE
        } else {
            subtitleTextView.visibility = View.GONE
        }

        // Size container & WebView cleanly within viewport bounds
        val dm = resources.displayMetrics
        val maxW = (dm.widthPixels * 0.90f).toInt().coerceAtLeast((240f * density).toInt())
        val maxBodyH = (dm.heightPixels * 0.56f).toInt().coerceAtLeast((160f * density).toInt())
        val desiredW = (item.cardWidthDp.coerceIn(220, 440) * density).toInt().coerceAtMost(maxW)
        val desiredBodyH = (item.cardHeightDp.coerceIn(140, 640) * density).toInt().coerceAtMost(maxBodyH)

        val containerLp = cardContainer.layoutParams
        if (containerLp.width != desiredW) {
            containerLp.width = desiredW
            cardContainer.layoutParams = containerLp
        }
        val webLp = webView.layoutParams
        if (webLp.height != desiredBodyH) {
            webLp.height = desiredBodyH
            webView.layoutParams = webLp
        }

        // Reload WebView HTML only when content or resolved accent changes
        val loadKey = "${item.id}|$accentHex|${item.html.hashCode()}"
        if (lastLoadedKey != loadKey) {
            lastLoadedKey = loadKey
            val doc = VisualOverlayHtmlBuilder.wrapCustomHtml(item.html, accentHex)
            webView.loadDataWithBaseURL(null, doc, "text/html", "UTF-8", null)
        }

        // Update auto-dismiss countdown progress bar
        countdownBar.setAccentColor(palette.primaryArgb)
        if (item.durationSec > 0f && item.expiresAtMs > item.createdAtMs) {
            countdownBar.visibility = View.VISIBLE
            startCountdownAnimation()
        } else {
            countdownBar.visibility = View.GONE
            stopAnimation()
        }
        requestLayout()
    }

    private fun startCountdownAnimation() {
        updateCountdownFraction()
        if (countdownAnimator?.isRunning == true) return
        countdownAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { updateCountdownFraction() }
            start()
        }
    }

    private fun updateCountdownFraction() {
        val item = currentItem ?: return
        if (item.durationSec <= 0f || item.expiresAtMs <= item.createdAtMs) {
            countdownBar.setFraction(0f)
            return
        }
        val totalMs = (item.expiresAtMs - item.createdAtMs).toFloat().coerceAtLeast(1f)
        val remMs = (item.expiresAtMs - clock()).toFloat().coerceIn(0f, totalMs)
        countdownBar.setFraction((remMs / totalMs).coerceIn(0f, 1f))
    }

    fun stopAnimation() {
        countdownAnimator?.cancel()
        countdownAnimator = null
    }

    fun destroyWebView() {
        stopAnimation()
        runCatching {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    private class CountdownBarView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private var fraction = 1f
        private var accentArgb = 0xFFF0B44C.toInt()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(32, 255, 255, 255)
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val barRect = RectF()

        fun setAccentColor(argb: Int) {
            accentArgb = argb
            invalidate()
        }

        fun setFraction(f: Float) {
            fraction = f.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val padX = 14f * density
            val trackW = (width - padX * 2f).coerceAtLeast(1f)
            val barH = 2.4f * density
            val top = (height - barH) * 0.5f
            barRect.set(padX, top, padX + trackW, top + barH)
            canvas.drawRoundRect(barRect, barH, barH, trackPaint)

            barRect.set(padX, top, padX + trackW * fraction, top + barH)
            fillPaint.color = Color.argb(
                210,
                Color.red(accentArgb),
                Color.green(accentArgb),
                Color.blue(accentArgb)
            )
            canvas.drawRoundRect(barRect, barH, barH, fillPaint)
        }
    }
}

/**
 * Compact non-blocking top-right floating "Clear ×" chip shown when ONLY over-screen `DRAW`
 * annotations are active (no HUD card visible) so the user can erase drawings in 1 tap while
 * the entire drawing stays 100% click-through.
 */
class JarvisDrawClearChipView(
    context: Context,
    private val onClearRequested: () -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val pillBg: GradientDrawable
    private val dotView: View

    init {
        val pad = (4f * density).toInt()
        setPadding(pad, pad, pad, pad)

        pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f * density
            setColor(0xDB080A0E.toInt())
            setStroke((1.2f * density).toInt().coerceAtLeast(1), 0xB8F0B44C.toInt())
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = 6f * density
            setPadding(
                (11f * density).toInt(),
                (6f * density).toInt(),
                (12f * density).toInt(),
                (6f * density).toInt()
            )
            setOnClickListener { onClearRequested() }
        }

        dotView = View(context).apply {
            val sz = (6.5f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = (7f * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFF3D6.toInt())
            }
        }

        val label = TextView(context).apply {
            text = "Clear ×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(245, 247, 250))
            contentDescription = "Clear screen drawing"
        }

        row.addView(dotView)
        row.addView(label)
        addView(
            row,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    fun updateStyle(accentColor: String, theme: HudColorTheme) {
        val palette = VisualOverlayColors.resolvePalette(accentColor, theme)
        pillBg.setStroke(
            (1.2f * density).toInt().coerceAtLeast(1),
            Color.argb(
                190,
                Color.red(palette.primaryArgb),
                Color.green(palette.primaryArgb),
                Color.blue(palette.primaryArgb)
            )
        )
        (dotView.background as? GradientDrawable)?.setColor(palette.highlightArgb)
    }
}
