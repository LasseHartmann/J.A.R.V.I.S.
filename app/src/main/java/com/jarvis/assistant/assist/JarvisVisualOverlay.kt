package com.jarvis.assistant.assist

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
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
import android.provider.Settings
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

enum class VisualOverlayKind(val wireName: String) {
    DRAW("draw"),
    PROJECT("project");

    companion object {
        fun fromWire(raw: String?): VisualOverlayKind? {
            return when (raw?.trim()?.lowercase()) {
                "draw", "marker", "sketch", "annotate" -> DRAW
                "project", "projection", "hud", "custom", "html", "svg" -> PROJECT
                else -> null
            }
        }
    }
}

enum class ProjectionMode(val wireName: String) {
    FULLSCREEN("fullscreen"),
    CARD("card");

    companion object {
        fun fromWire(raw: String?): ProjectionMode {
            return when (raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_')) {
                "card", "floating", "panel", "window", "widget" -> CARD
                else -> FULLSCREEN
            }
        }
    }
}

enum class DrawBrush(val wireName: String, val defaultStrokeDp: Float) {
    MARKER("marker", 6.5f),
    HIGHLIGHTER("highlighter", 26f),
    PEN("pen", 2.8f),
    NEON("neon", 4.5f),
    PENCIL("pencil", 3.4f),
    AIRBRUSH("airbrush", 18f),
    CALLIGRAPHY("calligraphy", 8.0f),
    ERASER("eraser", 18f);

    companion object {
        fun fromWire(raw: String?, fallback: DrawBrush = MARKER): DrawBrush {
            val clean = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
            if (clean.isEmpty()) return fallback
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
                ?: when (clean) {
                    "felt", "felt_tip", "sharpie", "broad", "bold" -> MARKER
                    "highlight", "chisel", "chisel_tip", "translucent", "textmarker", "hi_lite", "hilite" -> HIGHLIGHTER
                    "ink", "fine", "fineliner", "stylus", "thin" -> PEN
                    "laser", "glow", "holo", "hologram", "stark" -> NEON
                    "graphite", "charcoal", "sketch_pencil", "lead" -> PENCIL
                    "spray", "spraypaint", "soft", "soft_brush", "shade", "shading" -> AIRBRUSH
                    "fountain", "nib", "chisel_nib", "brush_pen", "italic" -> CALLIGRAPHY
                    "erase", "rubber", "clear_stroke" -> ERASER
                    else -> fallback
                }
        }
    }
}

enum class TextBoxStyle(val wireName: String) {
    GLASS("glass"),
    PAPER("paper"),
    STICKY("sticky"),
    TRANSPARENT("transparent"),
    OUTLINE("outline");

    companion object {
        fun fromWire(raw: String?, fallback: TextBoxStyle = GLASS): TextBoxStyle {
            val clean = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
            if (clean.isEmpty()) return fallback
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
                ?: when (clean) {
                    "dark", "hud", "stark", "card" -> GLASS
                    "white", "light", "worksheet", "document", "doc", "clean" -> PAPER
                    "note", "postit", "post_it", "yellow", "amber", "sticky_note" -> STICKY
                    "clear", "none", "ink", "plain", "bare", "overlay", "floating" -> TRANSPARENT
                    "border", "bordered", "wire", "wireframe", "frame", "framed" -> OUTLINE
                    else -> fallback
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
    val strokeWidth: Float = DrawBrush.MARKER.defaultStrokeDp,
    val brush: DrawBrush = DrawBrush.MARKER,
    val delayMs: Long = 0L,
    val smooth: Boolean = true,
    val closed: Boolean = false,
    val fill: Boolean = false,
    val dashed: Boolean = false,
    val badge: Boolean = true,
    val textSizeSp: Float = 16f,
    val svgPath: String = "",
    val target: String = "",
    val fromTarget: String = "",
    val toTarget: String = "",
    val title: String = "",
    val boxStyle: TextBoxStyle = TextBoxStyle.GLASS,
    val textAlign: String = "left",
    val editable: Boolean = true,
    val id: String = "",
    val opacity: Float = 1f,
    val rotation: Float = 0f,
    val fillGradientStart: String = "",
    val fillGradientEnd: String = "",
    val gradientType: String = "linear",
    val shadow: Boolean = false,
    val arrowHead: String = "single",
    val tailX: Float = Float.NaN,
    val tailY: Float = Float.NaN,
    val tailStyle: String = "speech",
    val sides: Int = 5,
    val innerRadiusRatio: Float = 0.45f,
    val bracketStyle: String = "curly",
    val bracketSide: String = "auto",
    val icon: String = "",
    val group: String = ""
)

data class SvgPathCommand(
    val cmd: Char,
    val args: List<Float>
)

/**
 * Lightweight pure-Kotlin SVG path tokenizer & Android Path builder supporting
 * M/m, L/l, H/h, V/v, Q/q, C/c, S/s, T/t, Z/z commands scaled from 0..1000 (or 0..1) to screen (w, h).
 */
object SvgPathHelper {

    private const val MAX_COMMANDS = 768
    private val TOKEN_REGEX = Regex("[MmLlHhVvQqCcSsTtZz]|[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")

    fun tokenizeSvgPath(d: String): List<SvgPathCommand> {
        val raw = d.trim()
        if (raw.isEmpty()) return emptyList()
        val tokens = TOKEN_REGEX.findAll(raw).map { it.value }.toList()
        if (tokens.isEmpty()) return emptyList()

        val out = mutableListOf<SvgPathCommand>()
        var idx = 0

        fun argCountFor(c: Char): Int = when (c) {
            'Z', 'z' -> 0
            'H', 'h', 'V', 'v' -> 1
            'M', 'm', 'L', 'l', 'T', 't' -> 2
            'Q', 'q', 'S', 's' -> 4
            'C', 'c' -> 6
            else -> -1
        }

        while (idx < tokens.size && out.size < MAX_COMMANDS) {
            val tok = tokens[idx]
            if (tok.length == 1 && tok[0].isLetter()) {
                val cmd = tok[0]
                idx++
                val needed = argCountFor(cmd)
                if (needed < 0) continue
                if (needed == 0) {
                    out.add(SvgPathCommand(cmd, emptyList()))
                    continue
                }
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
                    curCmd = when (curCmd) {
                        'M' -> 'L'
                        'm' -> 'l'
                        else -> curCmd
                    }
                }
            } else {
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
        var lastCubicCtrlX = 0f
        var lastCubicCtrlY = 0f
        var lastQuadCtrlX = 0f
        var lastQuadCtrlY = 0f
        var prevCmd = ' '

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
                    lastQuadCtrlX = x1; lastQuadCtrlY = y1
                    curX = x; curY = y
                }
                'q' -> {
                    val x1 = curX + sx(a[0]); val y1 = curY + sy(a[1])
                    val x = curX + sx(a[2]); val y = curY + sy(a[3])
                    outPath.quadTo(x1, y1, x, y)
                    lastQuadCtrlX = x1; lastQuadCtrlY = y1
                    curX = x; curY = y
                }
                'T' -> {
                    val x1 = if (prevCmd in charArrayOf('Q', 'q', 'T', 't')) 2f * curX - lastQuadCtrlX else curX
                    val y1 = if (prevCmd in charArrayOf('Q', 'q', 'T', 't')) 2f * curY - lastQuadCtrlY else curY
                    val x = sx(a[0]); val y = sy(a[1])
                    outPath.quadTo(x1, y1, x, y)
                    lastQuadCtrlX = x1; lastQuadCtrlY = y1
                    curX = x; curY = y
                }
                't' -> {
                    val x1 = if (prevCmd in charArrayOf('Q', 'q', 'T', 't')) 2f * curX - lastQuadCtrlX else curX
                    val y1 = if (prevCmd in charArrayOf('Q', 'q', 'T', 't')) 2f * curY - lastQuadCtrlY else curY
                    val x = curX + sx(a[0]); val y = curY + sy(a[1])
                    outPath.quadTo(x1, y1, x, y)
                    lastQuadCtrlX = x1; lastQuadCtrlY = y1
                    curX = x; curY = y
                }
                'C' -> {
                    val x1 = sx(a[0]); val y1 = sy(a[1])
                    val x2 = sx(a[2]); val y2 = sy(a[3])
                    val x = sx(a[4]); val y = sy(a[5])
                    outPath.cubicTo(x1, y1, x2, y2, x, y)
                    lastCubicCtrlX = x2; lastCubicCtrlY = y2
                    curX = x; curY = y
                }
                'c' -> {
                    val x1 = curX + sx(a[0]); val y1 = curY + sy(a[1])
                    val x2 = curX + sx(a[2]); val y2 = curY + sy(a[3])
                    val x = curX + sx(a[4]); val y = curY + sy(a[5])
                    outPath.cubicTo(x1, y1, x2, y2, x, y)
                    lastCubicCtrlX = x2; lastCubicCtrlY = y2
                    curX = x; curY = y
                }
                'S' -> {
                    val x1 = if (prevCmd in charArrayOf('C', 'c', 'S', 's')) 2f * curX - lastCubicCtrlX else curX
                    val y1 = if (prevCmd in charArrayOf('C', 'c', 'S', 's')) 2f * curY - lastCubicCtrlY else curY
                    val x2 = sx(a[0]); val y2 = sy(a[1])
                    val x = sx(a[2]); val y = sy(a[3])
                    outPath.cubicTo(x1, y1, x2, y2, x, y)
                    lastCubicCtrlX = x2; lastCubicCtrlY = y2
                    curX = x; curY = y
                }
                's' -> {
                    val x1 = if (prevCmd in charArrayOf('C', 'c', 'S', 's')) 2f * curX - lastCubicCtrlX else curX
                    val y1 = if (prevCmd in charArrayOf('C', 'c', 'S', 's')) 2f * curY - lastCubicCtrlY else curY
                    val x2 = curX + sx(a[0]); val y2 = curY + sy(a[1])
                    val x = curX + sx(a[2]); val y = curY + sy(a[3])
                    outPath.cubicTo(x1, y1, x2, y2, x, y)
                    lastCubicCtrlX = x2; lastCubicCtrlY = y2
                    curX = x; curY = y
                }
                'Z', 'z' -> {
                    outPath.close()
                    curX = startX
                    curY = startY
                }
            }
            prevCmd = c.cmd
        }
        return outPath
    }
}

/**
 * Wraps self-made bespoke HTML/CSS/SVG/Canvas markup inside a strict offline-sandboxed
 * transparent document with zero external network access — supporting both full-screen
 * click-through scene projections and floating Stark glass cards.
 */
object VisualOverlayHtmlBuilder {

    const val STRICT_OFFLINE_CSP =
        "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:"

    private const val MAX_HTML_CHARS = 256_000
    private val EXISTING_CSP_META_REGEX =
        Regex("""<meta\b[^>]*http-equiv\s*=\s*["']?Content-Security-Policy["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val HEAD_OPEN_REGEX = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_REGEX = Regex("""<html\b[^>]*>""", RegexOption.IGNORE_CASE)

    fun wrapFullscreenProjectionHtml(rawHtml: String, accentHex: String): String {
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
              --accent-soft: rgba($r, $g, $b, 0.18);
              --text: #F8FAFC;
              --muted: #CBD5E1;
              --border: rgba($r, $g, $b, 0.42);
              --surface: rgba(8, 12, 18, 0.78);
            }
            * { box-sizing: border-box; }
            html, body {
              background: transparent !important;
              width: 100vw;
              height: 100vh;
              margin: 0;
              padding: 0;
              overflow: hidden;
              pointer-events: none;
              color: var(--text);
              font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
              -webkit-font-smoothing: antialiased;
            }
            #jarvis-projection-root {
              position: fixed;
              inset: 0;
              width: 100vw;
              height: 100vh;
              background: transparent !important;
              overflow: hidden;
            }
            #jarvis-projection-root > svg {
              width: 100%;
              height: 100%;
              display: block;
            }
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
            <div id="jarvis-projection-root">
            $strippedCsp
            </div>
            </body>
            </html>
        """.trimIndent()
    }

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

    fun stripMarkdownFences(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```")) return t
        val afterOpen = t.substringAfter('\n', t.removePrefix("```"))
        return afterOpen.substringBeforeLast("```").trim()
    }
}

data class VisualOverlayItem(
    val id: String,
    val kind: VisualOverlayKind,
    val projectionMode: ProjectionMode = ProjectionMode.FULLSCREEN,
    val title: String = "",
    val html: String = "",
    val shapes: List<DrawShape> = emptyList(),
    val modelUsed: String = "",
    val position: String = "top_right",
    val accentColor: String = "theme",
    val cardWidthDp: Int = 340,
    val cardHeightDp: Int = 360,
    val durationSec: Float = 60f,
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val pinned: Boolean = false,
    val streamingStatus: String = ""
)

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
            "yellow", "lemon", "highlighter" -> VisualAccentPalette(
                primaryArgb = 0xFFFDE047.toInt(),
                secondaryArgb = 0xFFEAB308.toInt(),
                highlightArgb = 0xFFFEF9C3.toInt()
            )
            "pink", "magenta", "rose", "hotpink" -> VisualAccentPalette(
                primaryArgb = 0xFFF472B6.toInt(),
                secondaryArgb = 0xFFDB2777.toInt(),
                highlightArgb = 0xFFFCE7F3.toInt()
            )
            "amber", "gold", "orange" -> VisualAccentPalette(
                primaryArgb = 0xFFF0B44C.toInt(),
                secondaryArgb = 0xFFC87D20.toInt(),
                highlightArgb = 0xFFFFF3D6.toInt()
            )
            "cyan", "frost", "arc" -> VisualAccentPalette(
                primaryArgb = 0xFF38BDF8.toInt(),
                secondaryArgb = 0xFF0284C7.toInt(),
                highlightArgb = 0xFFE0F2FE.toInt()
            )
            "blue", "cobalt", "royal" -> VisualAccentPalette(
                primaryArgb = 0xFF2563EB.toInt(),
                secondaryArgb = 0xFF1D4ED8.toInt(),
                highlightArgb = 0xFFDBEAFE.toInt()
            )
            "navy", "ink", "indigo" -> VisualAccentPalette(
                primaryArgb = 0xFF1E3A8A.toInt(),
                secondaryArgb = 0xFF172554.toInt(),
                highlightArgb = 0xFFDBEAFE.toInt()
            )
            "black", "charcoal", "slate", "dark" -> VisualAccentPalette(
                primaryArgb = 0xFF0F172A.toInt(),
                secondaryArgb = 0xFF020617.toInt(),
                highlightArgb = 0xFF334155.toInt()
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
 * Preset-free parser for over-screen marker/highlighter/pen/neon shapes, accent colors,
 * and floating HUD card positions.
 */
object VisualOverlayParser {

    const val MAX_DRAW_SHAPES = 96
    const val MAX_DRAW_POINTS = 256
    const val DEFAULT_STAGGER_DELAY_MS = 120L
    const val MAX_AUTO_STAGGER_MS = 2_400L

    private val VALID_POSITIONS = setOf(
        "top_right", "top_left", "top_center",
        "bottom_right", "bottom_left", "bottom_center",
        "center"
    )

    private val VALID_ACCENTS = setOf(
        "theme", "amber", "yellow", "pink", "cyan", "blue", "navy", "black", "emerald", "red", "white"
    )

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
            clean in setOf("lemon", "highlighter") -> "yellow"
            clean in setOf("magenta", "rose", "hotpink") -> "pink"
            clean in setOf("gold", "orange") -> "amber"
            clean in setOf("frost", "arc") -> "cyan"
            clean in setOf("cobalt", "royal") -> "blue"
            clean in setOf("ink", "indigo") -> "navy"
            clean in setOf("charcoal", "slate", "dark") -> "black"
            clean in setOf("green", "mint", "success") -> "emerald"
            clean in setOf("crimson", "danger", "alert") -> "red"
            clean in setOf("mono", "silver") -> "white"
            else -> "theme"
        }
    }

    fun shortModelBadge(modelUsed: String): String {
        val clean = modelUsed.trim().lowercase()
        if (clean.isEmpty()) return ""
        return when {
            clean.contains("carbon") -> "CARBON"
            clean.contains("neon") -> "NEON"
            clean.contains("hydrogen") -> "HYDROGEN"
            clean.contains("flash-lite") -> "FLASH-LITE"
            else -> modelUsed.substringAfterLast('/').uppercase().take(12)
        }
    }

    /**
     * Parses a JSON array or wrapper object ({"shapes": [...]}) of over-screen drawing shapes,
     * stripping markdown fences, capping at 48 shapes and 256 points per stroke, normalizing
     * 0..1000 or 0..1 coordinates into 0f..1f, resolving per-shape brush styles, and applying
     * sequential staggered reveal delays (`delay_ms` or automatic 120ms stagger).
     */
    fun parseDrawShapes(
        raw: String,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): List<DrawShape> {
        val trimmed = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
        if (trimmed.isEmpty()) return emptyList()

        val jsonArr: JSONArray? = when {
            trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
            trimmed.startsWith("{") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                if (obj != null) {
                    obj.optJSONArray("shapes")
                        ?: obj.optJSONArray("boxes")
                        ?: obj.optJSONArray("textboxes")
                        ?: obj.optJSONArray("text_boxes")
                        ?: obj.optJSONArray("notes")
                        ?: obj.optJSONArray("elements")
                        ?: obj.optJSONArray("strokes")
                        ?: obj.optJSONArray("drawings")
                        ?: obj.optJSONArray("items")
                        ?: JSONArray().put(obj)
                } else null
            }
            else -> {
                val arrMatch = Regex("\\[.*]", RegexOption.DOT_MATCHES_ALL).find(trimmed)
                arrMatch?.let { m -> runCatching { JSONArray(m.value) }.getOrNull() }
            }
        }
        val shapeObjects: List<JSONObject> = if (jsonArr != null && jsonArr.length() > 0) {
            buildList(jsonArr.length()) {
                for (i in 0 until jsonArr.length()) {
                    jsonArr.optJSONObject(i)?.let { add(it) }
                }
            }
        } else {
            recoverPartialJsonShapeObjects(trimmed)
        }
        if (shapeObjects.isEmpty()) return emptyList()

        val out = mutableListOf<DrawShape>()
        val usedIds = mutableSetOf<String>()
        for (obj in shapeObjects) {
            if (out.size >= MAX_DRAW_SHAPES) break
            val autoDelay = (out.size * DEFAULT_STAGGER_DELAY_MS).coerceAtMost(MAX_AUTO_STAGGER_MS)
            parseSingleDrawShape(obj, defaultBrush, autoDelay, usedIds)?.let { out.add(it) }
        }
        return out
    }

    /**
     * Resilient recovery for truncated JSON shape arrays/objects (e.g. cut off mid-array
     * on MAX_TOKENS): scans balanced `{...}` object substrings outside JSON string literals
     * and parses every complete shape object produced before truncation.
     */
    internal fun recoverPartialJsonShapeObjects(raw: String): List<JSONObject> {
        val trimmed = VisualOverlayHtmlBuilder.stripMarkdownFences(raw).trim()
        if (trimmed.isEmpty()) return emptyList()

        val wrapperMatch = Regex(""""(?:shapes|boxes|textboxes|text_boxes|notes|elements|strokes|drawings|items)"\s*:\s*\[""").find(trimmed)
        val firstBracket = trimmed.indexOf('[')
        val firstBrace = trimmed.indexOf('{')
        val scanStart = when {
            wrapperMatch != null -> wrapperMatch.range.last + 1
            firstBracket >= 0 && (firstBrace < 0 || firstBracket < firstBrace) -> firstBracket + 1
            else -> 0
        }

        val recovered = mutableListOf<JSONObject>()
        var inString = false
        var escaped = false
        var depth = 0
        var objStart = -1

        for (idx in scanStart until trimmed.length) {
            val c = trimmed[idx]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) objStart = idx
                    depth++
                }
                '}' -> {
                    if (depth > 0) {
                        depth--
                        if (depth == 0 && objStart >= 0) {
                            val slice = trimmed.substring(objStart, idx + 1)
                            runCatching { JSONObject(slice) }.getOrNull()?.let { recovered.add(it) }
                            objStart = -1
                            if (recovered.size >= MAX_DRAW_SHAPES) break
                        }
                    }
                }
            }
        }
        return recovered
    }

    /**
     * Parses a single streamed shape [JSONObject] directly (v6.3.0 live stroke streaming)
     * with caller-controlled [defaultDelayMs] (`0L` for instant live draw-in) and shared [existingIds].
     */
    fun parseSingleDrawShapeObject(
        obj: JSONObject,
        defaultBrush: DrawBrush = DrawBrush.MARKER,
        defaultDelayMs: Long = 0L,
        existingIds: MutableSet<String> = mutableSetOf()
    ): DrawShape? = parseSingleDrawShape(obj, defaultBrush, defaultDelayMs, existingIds)

    private fun parseSingleDrawShape(
        obj: JSONObject,
        defaultBrush: DrawBrush,
        defaultDelayMs: Long,
        existingIds: MutableSet<String> = mutableSetOf()
    ): DrawShape? {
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

        fun firstMultilineStr(vararg keys: String): String {
            for (k in keys) {
                if (obj.has(k) && !obj.isNull(k)) {
                    val v = obj.opt(k)
                    if (v is String || v is Number || v is Boolean) {
                        val s = v.toString()
                            .replace("\r\n", "\n")
                            .replace("\r", "\n")
                            .trim()
                        if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) return s
                    }
                }
            }
            return ""
        }

        val rawType = firstStr("type", "shape", "kind").lowercase().replace('-', '_').replace(' ', '_')
        val explicitSvgPath = firstStr("svg_path", "svgPath", "d").ifBlank {
            (obj.opt("path") as? String)?.trim().orEmpty()
        }
        val pts = parsePointsList()
        val canonicalType = when (rawType) {
            "freehand", "polyline", "stroke", "pen", "scribble", "curve", "marker" -> "freehand"
            "polygon", "poly", "triangle", "hexagon", "pentagon", "diamond" -> "polygon"
            "star", "sparkle" -> "star"
            "path" -> if (pts.isNotEmpty() || explicitSvgPath.isBlank()) "freehand" else "svg_path"
            "line", "segment", "underline", "strike", "strikethrough", "highlighter" -> "line"
            "arrow", "pointer", "vector" -> "arrow"
            "rect", "box", "rectangle", "frame", "highlight", "square", "rounded_rect", "round_rect" -> "rect"
            "circle", "ellipse", "oval", "ring", "dot" -> "circle"
            "callout", "speech_bubble", "thought_bubble", "bubble" -> "callout"
            "bracket", "brace", "curly_brace", "square_bracket" -> "bracket"
            "badge_icon", "stamp", "icon_badge", "icon" -> "badge_icon"
            "textbox", "text_box", "note", "callout_box", "sticky", "sticky_note" -> "textbox"
            "text", "label", "caption", "badge" -> "text"
            "svg_path", "svgpath", "svg", "d" -> "svg_path"
            "" -> when {
                explicitSvgPath.isNotBlank() -> "svg_path"
                firstStr("icon", "stamp").isNotBlank() -> "badge_icon"
                pts.size >= 2 -> "freehand"
                obj.has("tx") || obj.has("tail_x") || obj.has("tail") -> "callout"
                firstMultilineStr("text", "content").isNotBlank() && (
                    firstStr("box_style", "boxStyle").isNotBlank() ||
                        obj.has("title") ||
                        obj.has("align") ||
                        obj.has("text_align") ||
                        obj.has("width") ||
                        obj.has("w")
                    ) -> "textbox"
                firstStr("text").isNotBlank() -> "text"
                else -> return null
            }
            else -> return null
        }

        val brushStr = if (canonicalType in setOf("textbox", "callout", "bracket")) {
            firstStr("brush", "tool")
        } else {
            firstStr("brush", "style", "tool")
        }
        val inferredBrush = when {
            brushStr.isNotBlank() -> DrawBrush.fromWire(brushStr, defaultBrush)
            rawType == "highlighter" -> DrawBrush.HIGHLIGHTER
            else -> defaultBrush
        }
        val delayMs = optNum("delay_ms", "delayMs", "delay")?.toLong()?.coerceIn(0L, 15_000L)
            ?: defaultDelayMs

        val target = firstStr("target")
        val fromTarget = firstStr("from_target", "fromTarget")
        val toTarget = firstStr("to_target", "toTarget")
        val label = firstStr("label", "caption", "title")
        val color = normalizeAccentColor(firstStr("color", "stroke", "accent_color", "accentColor").ifBlank { "theme" })
        val strokeWidth = (optNum("stroke_width", "strokeWidth", "width_dp", "thickness")
            ?: inferredBrush.defaultStrokeDp.toDouble())
            .toFloat().coerceIn(1f, 44f)
        val smooth = obj.optBoolean("smooth", canonicalType == "freehand")
        val closed = obj.optBoolean("closed", canonicalType in setOf("polygon", "star"))
        val fill = obj.optBoolean("fill", canonicalType == "badge_icon")
        val dashed = obj.optBoolean("dashed", false)
        val badge = obj.optBoolean("badge", true)
        val defaultTextSizeSp = if (canonicalType in setOf("textbox", "callout")) 15.0 else 16.0
        val textSizeSp = (optNum("text_size_sp", "textSizeSp", "text_size", "font_size", "size") ?: defaultTextSizeSp)
            .toFloat().coerceIn(10f, 44f)
        val defaultCornerRadius = if (canonicalType in setOf("textbox", "callout")) 10.0 else 12.0
        val cornerRadius = (optNum("corner_radius", "cornerRadius", "radius_dp") ?: defaultCornerRadius)
            .toFloat().coerceIn(0f, 64f)
        val rawCurve = optNum("curve", "bend") ?: 0.0
        val curve = (if (abs(rawCurve) > 1.5) rawCurve / 1000.0 else rawCurve).toFloat().coerceIn(-0.8f, 0.8f)

        // Phase 3 shared styling & semantic ID
        val rawOpacity = optNum("opacity", "alpha") ?: 1.0
        val opacity = (if (rawOpacity > 1.0) rawOpacity / 100.0 else rawOpacity).toFloat().coerceIn(0.05f, 1f)
        val rotation = (optNum("rotation", "angle", "rotate") ?: 0.0).toFloat()
        val (gradStart, gradEnd, gradType) = DrawingStudioHelper.parseFillGradient(obj)
        val shadow = obj.optBoolean("shadow", false)
        val arrowHead = DrawingStudioHelper.normalizeArrowHead(firstStr("arrow_head", "arrowHead", "head_style"))
        val rawId = firstStr("id", "shape_id", "shapeId", "name")
        val rawGroup = ShapeIdGenerator.sanitizeId(firstStr("group", "group_id", "groupId"))
        fun resolveId(txt: String = "", ttl: String = ""): String = ShapeIdGenerator.ensureSemanticId(
            rawId = rawId,
            type = canonicalType,
            label = label,
            text = txt,
            title = ttl,
            existingIds = existingIds
        )

        val box = parseBox2d()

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
        val innerRRaw = optNum("inner_radius", "innerRadius")
        val fromPair = optPointPair("from") ?: optPointPair("start")
        val toPair = optPointPair("to") ?: optPointPair("end")
        val tailPair = optPointPair("tail") ?: optPointPair("pointer")
        val txRaw = optNum("tx", "tail_x", "tailX") ?: tailPair?.first
        val tyRaw = optNum("ty", "tail_y", "tailY") ?: tailPair?.second

        val geomCandidates = listOfNotNull(
            x1Raw, y1Raw, x2Raw, y2Raw, xRaw, yRaw, wRaw, hRaw, rRaw, rxRaw, ryRaw, innerRRaw,
            fromPair?.first, fromPair?.second, toPair?.first, toPair?.second, txRaw, tyRaw
        )
        val geomScale = if (geomCandidates.any { abs(it) > 1.0 }) 1000.0 else 1.0
        fun norm(v: Double): Float = (v / geomScale).toFloat().coerceIn(0f, 1f)
        fun normSize(v: Double): Float = (abs(v) / geomScale).toFloat().coerceIn(0.005f, 1f)

        val parsedShape: DrawShape? = when (canonicalType) {
            "freehand" -> {
                if (pts.size < 2 && target.isBlank() && fromTarget.isBlank() && toTarget.isBlank()) return null
                DrawShape(
                    type = "freehand",
                    id = resolveId(),
                    points = pts,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    smooth = smooth,
                    closed = closed,
                    fill = fill,
                    dashed = dashed,
                    target = target,
                    fromTarget = fromTarget,
                    toTarget = toTarget,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
                )
            }

            "polygon", "star" -> {
                val defaultSides = when (rawType) {
                    "triangle" -> 3
                    "diamond" -> 4
                    "pentagon" -> 5
                    "hexagon" -> 6
                    else -> if (canonicalType == "star") 5 else 6
                }
                val sides = (optNum("sides", "vertices", "points_count", "n") ?: defaultSides.toDouble())
                    .roundToInt().coerceIn(3, 24)
                val cx = when {
                    box != null -> (box[0] + box[2]) * 0.5f
                    xRaw != null -> norm(xRaw)
                    x1Raw != null -> norm(x1Raw)
                    else -> 0.5f
                }
                val cy = when {
                    box != null -> (box[1] + box[3]) * 0.5f
                    yRaw != null -> norm(yRaw)
                    y1Raw != null -> norm(y1Raw)
                    else -> 0.5f
                }
                val rx = when {
                    box != null -> ((box[2] - box[0]) * 0.5f).coerceIn(0.01f, 0.5f)
                    rxRaw != null -> normSize(rxRaw).coerceIn(0.01f, 0.5f)
                    rRaw != null -> normSize(rRaw).coerceIn(0.01f, 0.5f)
                    else -> 0.10f
                }
                val ry = when {
                    box != null -> ((box[3] - box[1]) * 0.5f).coerceIn(0.01f, 0.5f)
                    ryRaw != null -> normSize(ryRaw).coerceIn(0.01f, 0.5f)
                    rRaw != null -> normSize(rRaw).coerceIn(0.01f, 0.5f)
                    else -> rx
                }
                val innerRatio = if (canonicalType == "star") {
                    val explicitRatio = optNum("inner_radius_ratio", "innerRadiusRatio")?.toFloat()
                    when {
                        explicitRatio != null -> explicitRatio.coerceIn(0.15f, 0.90f)
                        innerRRaw != null -> (normSize(innerRRaw) / rx.coerceAtLeast(0.01f)).coerceIn(0.15f, 0.90f)
                        else -> 0.45f
                    }
                } else 1f
                val vertices = if (pts.size >= 3) pts else DrawingStudioHelper.computeRegularPolygonPoints(
                    cx = cx, cy = cy, rx = rx, ry = ry, sides = sides, rotationDeg = 0f,
                    innerRadiusRatio = if (canonicalType == "star") innerRatio else null
                )
                if (vertices.size < 3) return null
                DrawShape(
                    type = canonicalType,
                    id = resolveId(),
                    points = vertices,
                    x1 = cx, y1 = cy, rx = rx, ry = ry,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    smooth = false,
                    closed = true,
                    fill = fill,
                    dashed = dashed,
                    target = target,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow,
                    sides = sides,
                    innerRadiusRatio = innerRatio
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
                    id = resolveId(),
                    x1 = sx,
                    y1 = sy,
                    x2 = ex,
                    y2 = ey,
                    curve = if (canonicalType == "arrow") curve else 0f,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    dashed = dashed,
                    target = target,
                    fromTarget = fromTarget,
                    toTarget = toTarget,
                    opacity = opacity,
                    rotation = rotation,
                    shadow = shadow,
                    arrowHead = if (canonicalType == "arrow") arrowHead else "single"
                )
            }

            "bracket" -> {
                val sx: Float; val sy: Float; val ex: Float; val ey: Float
                when {
                    fromPair != null && toPair != null -> {
                        sx = norm(fromPair.first); sy = norm(fromPair.second)
                        ex = norm(toPair.first); ey = norm(toPair.second)
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null -> {
                        sx = norm(x1Raw); sy = norm(y1Raw)
                        ex = norm(x2Raw); ey = norm(y2Raw)
                    }
                    box != null -> {
                        sx = box[0]; sy = box[1]; ex = box[2]; ey = box[3]
                    }
                    else -> return null
                }
                val defaultStyle = if (rawType in setOf("brace", "curly_brace")) "curly" else "square"
                val rawStyle = firstStr("style", "bracket_style", "bracketStyle").lowercase()
                val bStyle = when (rawStyle) {
                    "curly", "brace", "curly_brace" -> "curly"
                    "square", "bracket", "square_bracket" -> "square"
                    else -> defaultStyle
                }
                val bSide = firstStr("side", "direction", "facing").lowercase().ifBlank { "auto" }
                DrawShape(
                    type = "bracket",
                    id = resolveId(),
                    x1 = sx, y1 = sy, x2 = ex, y2 = ey,
                    label = label.ifBlank { firstStr("text") },
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    dashed = dashed,
                    target = target,
                    opacity = opacity,
                    rotation = rotation,
                    shadow = shadow,
                    bracketStyle = bStyle,
                    bracketSide = bSide
                )
            }

            "badge_icon" -> {
                val cx = when {
                    box != null -> (box[0] + box[2]) * 0.5f
                    xRaw != null -> norm(xRaw)
                    x1Raw != null -> norm(x1Raw)
                    else -> 0.5f
                }
                val cy = when {
                    box != null -> (box[1] + box[3]) * 0.5f
                    yRaw != null -> norm(yRaw)
                    y1Raw != null -> norm(y1Raw)
                    else -> 0.5f
                }
                val rad = when {
                    rxRaw != null -> normSize(rxRaw).coerceIn(0.018f, 0.25f)
                    rRaw != null -> normSize(rRaw).coerceIn(0.018f, 0.25f)
                    box != null -> ((box[2] - box[0]) * 0.5f).coerceIn(0.018f, 0.25f)
                    else -> 0.036f
                }
                val icon = DrawingStudioHelper.normalizeBadgeIcon(firstStr("icon", "stamp", "symbol", "number", "text"))
                DrawShape(
                    type = "badge_icon",
                    id = resolveId(txt = icon),
                    x1 = cx, y1 = cy, rx = rad, ry = rad,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    fill = true,
                    target = target,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow,
                    icon = icon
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
                    id = resolveId(),
                    x1 = l,
                    y1 = t,
                    x2 = r,
                    y2 = b,
                    cornerRadius = cornerRadius,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    fill = fill,
                    dashed = dashed,
                    target = target,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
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
                    id = resolveId(),
                    x1 = cx,
                    y1 = cy,
                    rx = rx,
                    ry = ry,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    fill = fill,
                    dashed = dashed,
                    target = target,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
                )
            }

            "textbox", "callout" -> {
                val txt = firstMultilineStr("text", "content", "label", "target").take(1200)
                val tbTitle = firstStr("title", "header", "heading").replace('\n', ' ').trim().take(90)
                if (txt.isBlank() && tbTitle.isBlank()) return null

                val defaultBoxStyle = if (rawType == "sticky" || rawType == "sticky_note") {
                    TextBoxStyle.STICKY
                } else {
                    TextBoxStyle.GLASS
                }
                val boxStyle = TextBoxStyle.fromWire(
                    firstStr("box_style", "boxStyle", "style"),
                    fallback = defaultBoxStyle
                )
                val rawAlign = firstStr("text_align", "textAlign", "align", "alignment").lowercase()
                val textAlign = when (rawAlign) {
                    "center", "centre", "middle" -> "center"
                    "right", "end" -> "right"
                    else -> "left"
                }
                val editable = obj.optBoolean("editable", true)

                val l: Float
                val t: Float
                val r: Float
                val b: Float
                when {
                    box != null -> {
                        l = box[0]
                        t = box[1]
                        r = maxOf(box[2], (l + 0.12f).coerceAtMost(0.98f))
                        b = box[3]
                    }
                    x1Raw != null && y1Raw != null && x2Raw != null && y2Raw != null -> {
                        val a = norm(x1Raw); val c = norm(x2Raw)
                        val d = norm(y1Raw); val e = norm(y2Raw)
                        l = minOf(a, c); r = maxOf(a, c)
                        t = minOf(d, e); b = maxOf(d, e)
                    }
                    (xRaw != null || x1Raw != null) && (yRaw != null || y1Raw != null) -> {
                        val originX = norm(xRaw ?: x1Raw!!)
                        val originY = norm(yRaw ?: y1Raw!!)
                        val nw = wRaw?.let(::normSize)
                            ?: if (x2Raw != null) abs(norm(x2Raw) - originX).coerceAtLeast(0.08f) else 0.38f
                        val isCenter = obj.has("cx") || obj.has("cy")
                        val rawLeft = if (isCenter) (originX - nw * 0.5f).coerceIn(0f, 1f) else originX
                        if (rawLeft + nw > 1f) {
                            l = (1f - nw).coerceAtLeast(0f)
                            r = (l + nw).coerceAtMost(1f)
                        } else {
                            l = rawLeft
                            r = (rawLeft + nw).coerceIn(0f, 1f)
                        }
                        t = originY
                        b = if (hRaw != null && hRaw > 0.0) {
                            (t + normSize(hRaw)).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                    }
                    target.isNotBlank() -> {
                        l = 0f
                        t = 0f
                        r = wRaw?.let(::normSize) ?: 0f
                        b = if (hRaw != null && hRaw > 0.0) normSize(hRaw) else 0f
                    }
                    else -> {
                        val nw = wRaw?.let(::normSize) ?: 0.38f
                        l = ((1f - nw) * 0.5f).coerceIn(0.04f, 0.90f)
                        t = 0.18f
                        r = (l + nw).coerceAtMost(0.96f)
                        b = if (hRaw != null && hRaw > 0.0) {
                            (t + normSize(hRaw)).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                    }
                }
                val tailStyle = if (rawType == "thought_bubble" || firstStr("tail_style", "bubble_style").lowercase() == "thought") {
                    "thought"
                } else "speech"
                val normTx = txRaw?.let(::norm) ?: if (canonicalType == "callout") ((l + r) * 0.5f) else Float.NaN
                val normTy = tyRaw?.let(::norm) ?: if (canonicalType == "callout") ((if (b > t) b else t + 0.14f) + 0.08f).coerceAtMost(0.98f) else Float.NaN
                DrawShape(
                    type = canonicalType,
                    id = resolveId(txt = txt, ttl = tbTitle),
                    x1 = l,
                    y1 = t,
                    x2 = r,
                    y2 = b,
                    cornerRadius = cornerRadius,
                    text = txt,
                    label = firstStr("label", "caption"),
                    color = color,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    textSizeSp = textSizeSp,
                    target = target,
                    title = tbTitle,
                    boxStyle = boxStyle,
                    textAlign = textAlign,
                    editable = editable,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow,
                    tailX = normTx,
                    tailY = normTy,
                    tailStyle = tailStyle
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
                    id = resolveId(txt = txt),
                    x1 = tx,
                    y1 = ty,
                    text = txt,
                    label = label,
                    color = color,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    badge = badge,
                    textSizeSp = textSizeSp,
                    target = target,
                    opacity = opacity,
                    rotation = rotation,
                    shadow = shadow
                )
            }

            "svg_path" -> {
                if (explicitSvgPath.isBlank()) return null
                DrawShape(
                    type = "svg_path",
                    id = resolveId(),
                    svgPath = explicitSvgPath,
                    label = label,
                    color = color,
                    strokeWidth = strokeWidth,
                    brush = inferredBrush,
                    delayMs = delayMs,
                    fill = fill,
                    dashed = dashed,
                    target = target,
                    opacity = opacity,
                    rotation = rotation,
                    fillGradientStart = gradStart,
                    fillGradientEnd = gradEnd,
                    gradientType = gradType,
                    shadow = shadow
                )
            }

            else -> null
        }
        return parsedShape?.let { if (rawGroup.isNotBlank()) it.copy(group = rawGroup) else it }
    }
}

/**
 * Preset-free system-wide over-app Screen Marker & Holographic Scene Projection manager
 * hosted by JarvisAccessibilityService via TYPE_ACCESSIBILITY_OVERLAY (zero extra permissions).
 *
 * Manages 4 clean windows:
 * 1. Full-screen 100% click-through marker/highlighter/pen/neon Canvas (`DRAW`)
 * 2. Full-screen 100% click-through transparent sandboxed WebView (`PROJECT` + `FULLSCREEN`)
 * 3. Floating Stark glass interactive HUD card (`PROJECT` + `CARD`)
 * 4. Compact 1-tap `Clear ×` pill whenever `DRAW` or `FULLSCREEN` projection is active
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

    private val _whiteboardMode = MutableStateFlow(false)
    val whiteboardMode: StateFlow<Boolean> = _whiteboardMode.asStateFlow()

    private val undoStack = ArrayDeque<List<VisualOverlayItem>>()
    private val redoStack = ArrayDeque<List<VisualOverlayItem>>()
    private val expiryJobs = mutableMapOf<String, Job>()
    private val bgRefineJobs = mutableMapOf<String, Job>()

    private var _lastArchivedDrawItem: VisualOverlayItem? = null
    private var _lastArchivedDrawAtMs: Long = 0L
    val lastArchivedDrawItem: VisualOverlayItem? get() = synchronized(lock) { _lastArchivedDrawItem }
    val lastArchivedDrawAtMs: Long get() = synchronized(lock) { _lastArchivedDrawAtMs }

    private var cachedCleanScreenJpeg: ByteArray? = null
    private var cachedCleanCapturedAtMs: Long = 0L
    private var cachedCleanForegroundPkg: String = ""

    private val whiteboardPalette = listOf("amber", "red", "cyan", "emerald", "yellow", "pink", "white", "black")
    @Volatile
    private var whiteboardColorIndex: Int = 0

    var onPromoteToWindowRequested: (suspend () -> Pair<Boolean, String>)? = null

    val canUndo: Boolean get() = synchronized(lock) { undoStack.isNotEmpty() }
    val canRedo: Boolean get() = synchronized(lock) { redoStack.isNotEmpty() }
    val undoDepth: Int get() = synchronized(lock) { undoStack.size }
    val redoDepth: Int get() = synchronized(lock) { redoStack.size }

    fun currentWhiteboardColor(): String = whiteboardPalette[whiteboardColorIndex % whiteboardPalette.size]

    fun cycleWhiteboardColor(): String {
        whiteboardColorIndex = (whiteboardColorIndex + 1) % whiteboardPalette.size
        val next = currentWhiteboardColor()
        uiScope?.launch {
            annotationView?.setWhiteboardInkColor(VisualOverlayColors.resolvePalette(next, HudColorTheme.JARVIS_AMBER).primaryArgb)
            drawClearChipView?.updateWhiteboardColorDot(VisualOverlayColors.resolvePalette(next, HudColorTheme.JARVIS_AMBER).primaryArgb)
        }
        return next
    }

    @Volatile
    private var hostContext: Context? = null
    private var windowManager: WindowManager? = null
    private var renderJob: Job? = null

    private var annotationView: JarvisAnnotationCanvasView? = null
    private var annotationAttached = false
    private var annotationTouchable = false

    private var fullscreenProjectionView: JarvisFullscreenProjectionView? = null
    private var fullscreenProjectionAttached = false

    private var customCardView: JarvisCustomWebCardView? = null
    private var customCardAttached = false
    private var lastCustomCardPosition: String = ""

    private var drawClearChipView: JarvisDrawClearChipView? = null
    private var drawClearChipAttached = false
    private var lastClearChipPosition: String = ""
    private var hyperIslandPrimaryFlow: StateFlow<Boolean> = MutableStateFlow(false)
    @Volatile
    private var temporarilyHidden: Boolean = false

    fun bindHyperIslandPrimary(flow: StateFlow<Boolean>) {
        hyperIslandPrimaryFlow = flow
    }

    fun isHostAttached(): Boolean = hostContext != null

    fun setWhiteboardMode(enabled: Boolean) {
        _whiteboardMode.value = enabled
    }

    fun toggleWhiteboardMode(): Boolean {
        val next = !_whiteboardMode.value
        _whiteboardMode.value = next
        return next
    }

    private fun pushUndoSnapshotLocked(snapshot: List<VisualOverlayItem>) {
        while (undoStack.size >= MAX_HISTORY_DEPTH) {
            undoStack.removeFirst()
        }
        undoStack.addLast(snapshot)
    }

    private fun pushRedoSnapshotLocked(snapshot: List<VisualOverlayItem>) {
        while (redoStack.size >= MAX_HISTORY_DEPTH) {
            redoStack.removeFirst()
        }
        redoStack.addLast(snapshot)
    }

    private fun rescheduleExpiryJobsLocked(items: List<VisualOverlayItem>, nowMs: Long) {
        expiryJobs.values.forEach { it.cancel() }
        expiryJobs.clear()
        for (item in items) {
            if (!item.pinned && item.streamingStatus.isEmpty() && item.durationSec > 0f && item.expiresAtMs > 0L) {
                val waitMs = (item.expiresAtMs - nowMs).coerceAtLeast(1L)
                expiryJobs[item.id] = timerScope.launch {
                    delay(waitMs)
                    dismiss(item.id)
                }
            }
        }
    }

    private fun cancelBackgroundRefineLocked(overlayId: String? = null) {
        if (overlayId == null) {
            bgRefineJobs.values.forEach { it.cancel() }
            bgRefineJobs.clear()
        } else {
            bgRefineJobs.remove(overlayId)?.cancel()
        }
    }

    fun activeBackgroundRefineCount(): Int = synchronized(lock) {
        bgRefineJobs.values.count { it.isActive }
    }

    private fun archiveDrawOverlayLocked(candidates: List<VisualOverlayItem>) {
        val lastDraw = candidates.lastOrNull { it.kind == VisualOverlayKind.DRAW && it.shapes.isNotEmpty() }
        if (lastDraw != null) {
            _lastArchivedDrawItem = lastDraw
            _lastArchivedDrawAtMs = clock()
        }
    }

    /**
     * Caches a single lightweight clean screen JPEG (768px @ 65%, ~45-80 KB) for instant
     * flicker-free `modify_drawing(action="refine")` reuse within [CLEAN_SCREEN_CACHE_TTL_MS].
     */
    fun cacheCleanScreenJpeg(
        jpeg: ByteArray?,
        foregroundPkg: String = "",
        capturedAtMs: Long = clock()
    ) {
        synchronized(lock) {
            if (jpeg == null || jpeg.isEmpty()) {
                cachedCleanScreenJpeg = null
                cachedCleanCapturedAtMs = 0L
                cachedCleanForegroundPkg = ""
            } else {
                cachedCleanScreenJpeg = jpeg
                cachedCleanCapturedAtMs = capturedAtMs
                cachedCleanForegroundPkg = normalizeAppForegroundPackage(foregroundPkg)
            }
        }
    }

    fun getCachedCleanScreenJpeg(
        currentForegroundPkg: String = "",
        nowMs: Long = clock()
    ): ByteArray? = synchronized(lock) {
        val jpeg = cachedCleanScreenJpeg ?: return@synchronized null
        val ageMs = nowMs - cachedCleanCapturedAtMs
        if (jpeg.isEmpty() || ageMs < 0L || ageMs > CLEAN_SCREEN_CACHE_TTL_MS) {
            cachedCleanScreenJpeg = null
            cachedCleanCapturedAtMs = 0L
            cachedCleanForegroundPkg = ""
            return@synchronized null
        }
        val cleanCur = normalizeAppForegroundPackage(currentForegroundPkg)
        if (cachedCleanForegroundPkg.isNotEmpty() && cleanCur.isNotEmpty() && cachedCleanForegroundPkg != cleanCur) {
            return@synchronized null
        }
        jpeg
    }

    private fun normalizeAppForegroundPackage(rawPkg: String): String {
        val clean = rawPkg.trim()
        if (clean.isEmpty()) return ""
        val lower = clean.lowercase()
        // Transient overlay, HyperIsland, IME, and SystemUI focus packages must not falsely
        // invalidate the 45s clean-background cache while the underlying app hasn't changed.
        if (lower == "com.jarvis.assistant" ||
            lower == "com.android.systemui" ||
            lower == "miui.systemui.plugin" ||
            lower == "com.miui.systemui" ||
            lower == "com.xiaomi.xmsf" ||
            lower.contains("inputmethod") ||
            lower.endsWith(".systemui")
        ) {
            return ""
        }
        return clean
    }

    fun clearCachedCleanScreenJpeg() {
        synchronized(lock) {
            cachedCleanScreenJpeg = null
            cachedCleanCapturedAtMs = 0L
            cachedCleanForegroundPkg = ""
        }
    }

    fun hasRecentArchivedDrawing(nowMs: Long = clock()): Boolean = synchronized(lock) {
        val hasActive = _activeOverlays.value.any { it.kind == VisualOverlayKind.DRAW && it.shapes.isNotEmpty() }
        if (hasActive) return@synchronized false
        val archived = _lastArchivedDrawItem ?: return@synchronized false
        if (archived.shapes.isEmpty() || _lastArchivedDrawAtMs <= 0L) return@synchronized false
        val ageMs = nowMs - _lastArchivedDrawAtMs
        ageMs in 0L..AUTO_RESTORE_WINDOW_MS
    }

    /**
     * Returns the active `DRAW` overlay if one exists, OR silently auto-restores a recently archived
     * screen drawing (within [AUTO_RESTORE_WINDOW_MS] = 5 min) so edits never hit an expiry cliff.
     * Returns Pair(overlayItem, wasAutoRestored).
     */
    fun ensureActiveOrAutoRestoreDrawing(overlayId: String? = null): Pair<VisualOverlayItem?, Boolean> {
        val cleanId = overlayId?.trim().orEmpty()
        val nowMs = clock()
        synchronized(lock) {
            val existing = _activeOverlays.value.lastOrNull { item ->
                item.kind == VisualOverlayKind.DRAW &&
                    item.shapes.isNotEmpty() &&
                    (cleanId.isEmpty() || item.id == cleanId)
            }
            if (existing != null) {
                return existing to false
            }
            val archived = _lastArchivedDrawItem?.takeIf { it.shapes.isNotEmpty() } ?: return null to false
            if (cleanId.isNotEmpty() && archived.id != cleanId) return null to false
            val ageMs = nowMs - _lastArchivedDrawAtMs
            if (_lastArchivedDrawAtMs <= 0L || ageMs !in 0L..AUTO_RESTORE_WINDOW_MS) {
                return null to false
            }
        }
        val restored = restoreLastDrawing()
        return restored to (restored != null)
    }

    fun setStatusHint(overlayId: String? = null, status: String): VisualOverlayItem? {
        val cleanId = overlayId?.trim().orEmpty().ifBlank {
            _activeOverlays.value.lastOrNull { it.kind == VisualOverlayKind.DRAW }?.id.orEmpty()
        }
        if (cleanId.isEmpty()) return null
        return updateStreamingStatus(cleanId, status)
    }

    /**
     * Compact active/recently-archived drawing context block for system prompt injection.
     * Returns `""` when idle (0 idle tokens!).
     */
    fun buildActiveDrawingContextSummary(imageCanvasManager: ImageCanvasManager? = null): String {
        val nowMs = clock()
        val activeDraws = _activeOverlays.value.filter { it.kind == VisualOverlayKind.DRAW && it.shapes.isNotEmpty() }
        if (activeDraws.isNotEmpty()) {
            val latest = activeDraws.last()
            val allShapes = activeDraws.flatMap { it.shapes }
            return DrawingStudioHelper.formatActiveDrawingContext(
                overlayId = latest.id,
                title = latest.title,
                shapes = allShapes,
                pinned = activeDraws.any { it.pinned },
                archivedSecondsAgo = null,
                surface = "screen"
            )
        }
        val canvasSnap = imageCanvasManager?.currentSnapshot()
        if (canvasSnap != null) {
            val canvasShapes = imageCanvasManager.listVectorShapes()
            if (canvasShapes.isNotEmpty()) {
                return DrawingStudioHelper.formatActiveDrawingContext(
                    overlayId = canvasSnap.windowId,
                    title = canvasSnap.title,
                    shapes = canvasShapes.map { DrawingStudioHelper.normalizedShapeToDrawShape(it) },
                    pinned = true,
                    archivedSecondsAgo = null,
                    surface = "image_window"
                )
            }
        }
        synchronized(lock) {
            val archived = _lastArchivedDrawItem?.takeIf { it.shapes.isNotEmpty() } ?: return ""
            val ageMs = nowMs - _lastArchivedDrawAtMs
            if (_lastArchivedDrawAtMs <= 0L || ageMs !in 0L..AUTO_RESTORE_WINDOW_MS) return ""
            return DrawingStudioHelper.formatActiveDrawingContext(
                overlayId = archived.id,
                title = archived.title,
                shapes = archived.shapes,
                pinned = archived.pinned,
                archivedSecondsAgo = (ageMs / 1000L).coerceAtLeast(0L),
                surface = "screen"
            )
        }
    }

    fun show(item: VisualOverlayItem, replace: Boolean = true): VisualOverlayItem {
        val nowMs = clock()
        val clampedDuration = item.durationSec.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC)
        val created = if (item.createdAtMs > 0L) item.createdAtMs else nowMs
        val expires = if (!item.pinned && clampedDuration > 0f) {
            created + (clampedDuration * 1000f).toLong().coerceAtLeast(1L)
        } else {
            0L
        }
        val prefix = if (item.kind == VisualOverlayKind.DRAW) "draw_" else "proj_"
        val cleanId = item.id.trim().ifBlank { "$prefix${UUID.randomUUID().toString().take(8)}" }

        val normalized = item.copy(
            id = cleanId,
            position = VisualOverlayParser.normalizePosition(item.position),
            accentColor = VisualOverlayParser.normalizeAccentColor(item.accentColor),
            durationSec = clampedDuration,
            createdAtMs = created,
            expiresAtMs = expires,
            cardWidthDp = item.cardWidthDp.coerceIn(220, 440),
            cardHeightDp = item.cardHeightDp.coerceIn(140, 640)
        )

        synchronized(lock) {
            if (normalized.kind == VisualOverlayKind.DRAW) {
                pushUndoSnapshotLocked(_activeOverlays.value)
                redoStack.clear()
            }
            val baseList = if (replace) {
                archiveDrawOverlayLocked(_activeOverlays.value)
                expiryJobs.values.forEach { it.cancel() }
                expiryJobs.clear()
                cancelBackgroundRefineLocked(null)
                mutableListOf()
            } else {
                val kept = mutableListOf<VisualOverlayItem>()
                val removed = mutableListOf<VisualOverlayItem>()
                for (existing in _activeOverlays.value) {
                    val expired = !existing.pinned && existing.streamingStatus.isEmpty() && existing.expiresAtMs in 1..nowMs
                    if (expired || existing.id == normalized.id) {
                        expiryJobs.remove(existing.id)?.cancel()
                        cancelBackgroundRefineLocked(existing.id)
                        removed.add(existing)
                    } else {
                        kept.add(existing)
                    }
                }
                archiveDrawOverlayLocked(removed)
                kept
            }

            baseList.add(normalized)
            while (baseList.size > MAX_ACTIVE_OVERLAYS) {
                val dropped = baseList.removeAt(0)
                expiryJobs.remove(dropped.id)?.cancel()
                cancelBackgroundRefineLocked(dropped.id)
                if (dropped.kind == VisualOverlayKind.DRAW && dropped.shapes.isNotEmpty()) {
                    _lastArchivedDrawItem = dropped
                    _lastArchivedDrawAtMs = nowMs
                }
            }

            _activeOverlays.value = baseList.toList()

            if (!normalized.pinned && normalized.streamingStatus.isEmpty() && clampedDuration > 0f) {
                val waitMs = (expires - nowMs).coerceAtLeast(1L)
                expiryJobs[normalized.id] = timerScope.launch {
                    delay(waitMs)
                    dismiss(normalized.id)
                }
            }
        }

        return normalized
    }

    /**
     * Starts an instant t=0 streaming overlay (`streamingStatus = "scanning"` by default) so the
     * user immediately sees visual feedback before Vision generation finishes (v6.3.0).
     */
    fun startStreamingOverlay(
        overlayId: String = "draw_${UUID.randomUUID().toString().take(8)}",
        title: String = "",
        modelUsed: String = "",
        accentColor: String = "theme",
        durationSec: Float = DEFAULT_DRAW_DURATION_SEC,
        replace: Boolean = false,
        initialStatus: String = "scanning"
    ): VisualOverlayItem {
        val nowMs = clock()
        val clampedDuration = durationSec.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC)
        val cleanId = overlayId.trim().ifBlank { "draw_${UUID.randomUUID().toString().take(8)}" }
        val item = VisualOverlayItem(
            id = cleanId,
            kind = VisualOverlayKind.DRAW,
            title = title.trim(),
            shapes = emptyList(),
            modelUsed = modelUsed.trim(),
            accentColor = VisualOverlayParser.normalizeAccentColor(accentColor),
            durationSec = clampedDuration,
            createdAtMs = nowMs,
            expiresAtMs = 0L,
            pinned = false,
            streamingStatus = initialStatus.trim()
        )
        synchronized(lock) {
            pushUndoSnapshotLocked(_activeOverlays.value)
            redoStack.clear()
            val baseList = if (replace) {
                archiveDrawOverlayLocked(_activeOverlays.value)
                expiryJobs.values.forEach { it.cancel() }
                expiryJobs.clear()
                cancelBackgroundRefineLocked(null)
                mutableListOf()
            } else {
                val kept = mutableListOf<VisualOverlayItem>()
                val removed = mutableListOf<VisualOverlayItem>()
                for (existing in _activeOverlays.value) {
                    val expired = !existing.pinned && existing.streamingStatus.isEmpty() && existing.expiresAtMs in 1..nowMs
                    if (expired || existing.id == cleanId) {
                        expiryJobs.remove(existing.id)?.cancel()
                        cancelBackgroundRefineLocked(existing.id)
                        removed.add(existing)
                    } else {
                        kept.add(existing)
                    }
                }
                archiveDrawOverlayLocked(removed)
                kept
            }
            baseList.add(item)
            while (baseList.size > MAX_ACTIVE_OVERLAYS) {
                val dropped = baseList.removeAt(0)
                expiryJobs.remove(dropped.id)?.cancel()
                cancelBackgroundRefineLocked(dropped.id)
                if (dropped.kind == VisualOverlayKind.DRAW && dropped.shapes.isNotEmpty()) {
                    _lastArchivedDrawItem = dropped
                    _lastArchivedDrawAtMs = nowMs
                }
            }
            _activeOverlays.value = baseList.toList()
        }
        return item
    }

    /**
     * Appends live-streamed shapes onto an active streaming overlay with `delayMs = 0L` so newly
     * arrived strokes draw in immediately without re-animating earlier strokes. Returns `null` if
     * the user already dismissed the overlay mid-stream.
     */
    fun appendStreamedShapes(
        overlayId: String,
        newShapes: List<DrawShape>,
        title: String = "",
        modelUsed: String = "",
        status: String = "drawing"
    ): VisualOverlayItem? {
        val cleanId = overlayId.trim()
        if (cleanId.isEmpty()) return null
        synchronized(lock) {
            val before = _activeOverlays.value
            val idx = before.indexOfFirst { it.id == cleanId }
            if (idx < 0) return null
            val current = before[idx]
            val existingIds = current.shapes.mapNotNull { it.id.takeIf(String::isNotBlank) }.toMutableSet()
            val remaining = (VisualOverlayParser.MAX_DRAW_SHAPES - current.shapes.size).coerceAtLeast(0)
            val stamped = if (newShapes.isNotEmpty() && remaining > 0) {
                newShapes.take(remaining).map { s ->
                    val uniqueId = if (s.id.isNotBlank() && existingIds.add(s.id)) {
                        s.id
                    } else {
                        ShapeIdGenerator.ensureSemanticId(
                            rawId = s.id,
                            type = s.type,
                            label = s.label,
                            text = s.text,
                            title = s.title,
                            existingIds = existingIds
                        )
                    }
                    s.copy(id = uniqueId, delayMs = 0L)
                }
            } else emptyList()

            val updatedItem = current.copy(
                title = title.trim().ifBlank { current.title },
                modelUsed = modelUsed.trim().ifBlank { current.modelUsed },
                shapes = current.shapes + stamped,
                streamingStatus = status.trim()
            )
            val updated = before.toMutableList().apply { this[idx] = updatedItem }.toList()
            _activeOverlays.value = updated
            return updatedItem
        }
    }

    /**
     * Updates the live `streamingStatus` (`""` | `"scanning"` | `"drawing"` | `"refining"`) of an
     * active overlay and arms its auto-dismiss TTL once streaming/refining finishes (`status == ""`).
     */
    fun updateStreamingStatus(
        overlayId: String,
        status: String,
        title: String? = null,
        modelUsed: String? = null
    ): VisualOverlayItem? {
        val cleanId = overlayId.trim()
        if (cleanId.isEmpty()) return null
        val cleanStatus = status.trim()
        val nowMs = clock()
        synchronized(lock) {
            val before = _activeOverlays.value
            val idx = before.indexOfFirst { it.id == cleanId }
            if (idx < 0) return null
            val current = before[idx]
            val nextExpires = if (cleanStatus.isEmpty() && !current.pinned && current.durationSec > 0f) {
                nowMs + (current.durationSec * 1000f).toLong().coerceAtLeast(1L)
            } else if (cleanStatus.isNotEmpty()) {
                0L
            } else {
                current.expiresAtMs
            }
            val updatedItem = current.copy(
                title = title?.trim()?.takeIf { it.isNotBlank() } ?: current.title,
                modelUsed = modelUsed?.trim()?.takeIf { it.isNotBlank() } ?: current.modelUsed,
                streamingStatus = cleanStatus,
                expiresAtMs = nextExpires
            )
            val updated = before.toMutableList().apply { this[idx] = updatedItem }.toList()
            _activeOverlays.value = updated
            if (cleanStatus.isEmpty()) {
                expiryJobs.remove(cleanId)?.cancel()
                if (!updatedItem.pinned && updatedItem.durationSec > 0f && updatedItem.expiresAtMs > 0L) {
                    val waitMs = (updatedItem.expiresAtMs - nowMs).coerceAtLeast(1L)
                    expiryJobs[cleanId] = timerScope.launch {
                        delay(waitMs)
                        dismiss(cleanId)
                    }
                }
            } else {
                expiryJobs.remove(cleanId)?.cancel()
            }
            return updatedItem
        }
    }

    /**
     * Silently removes an aborted/empty streaming overlay (e.g. capture or API failure before any
     * shapes arrived) without polluting the archive or leaving an empty scanning chip.
     */
    fun cancelStreamingOverlay(overlayId: String) {
        val cleanId = overlayId.trim()
        if (cleanId.isEmpty()) return
        synchronized(lock) {
            expiryJobs.remove(cleanId)?.cancel()
            cancelBackgroundRefineLocked(cleanId)
            val before = _activeOverlays.value
            val after = before.filterNot { it.id == cleanId }
            if (after.size != before.size) {
                _activeOverlays.value = after
                if (after.none { it.kind == VisualOverlayKind.DRAW }) {
                    _whiteboardMode.value = false
                }
            }
        }
    }

    /**
     * Applies Pass-2 background refined shapes in-place onto an active overlay without pushing a
     * noisy extra undo step or re-animating unchanged strokes. Returns `null` if dismissed.
     */
    fun applyRefinedShapes(
        overlayId: String,
        refinedShapes: List<DrawShape>,
        clearStatus: Boolean = true
    ): VisualOverlayItem? {
        val cleanId = overlayId.trim()
        if (cleanId.isEmpty() || refinedShapes.isEmpty()) return null
        val nowMs = clock()
        synchronized(lock) {
            val before = _activeOverlays.value
            val idx = before.indexOfFirst { it.id == cleanId }
            if (idx < 0) return null
            val current = before[idx]
            val stamped = refinedShapes.take(VisualOverlayParser.MAX_DRAW_SHAPES).map { it.copy(delayMs = 0L) }
            val nextStatus = if (clearStatus) "" else current.streamingStatus
            val nextExpires = if (nextStatus.isEmpty() && !current.pinned && current.durationSec > 0f) {
                nowMs + (current.durationSec * 1000f).toLong().coerceAtLeast(1L)
            } else {
                current.expiresAtMs
            }
            val updatedItem = current.copy(
                shapes = stamped,
                streamingStatus = nextStatus,
                expiresAtMs = nextExpires
            )
            val updated = before.toMutableList().apply { this[idx] = updatedItem }.toList()
            _activeOverlays.value = updated
            if (nextStatus.isEmpty()) {
                expiryJobs.remove(cleanId)?.cancel()
                if (!updatedItem.pinned && updatedItem.durationSec > 0f && updatedItem.expiresAtMs > 0L) {
                    val waitMs = (updatedItem.expiresAtMs - nowMs).coerceAtLeast(1L)
                    expiryJobs[cleanId] = timerScope.launch {
                        delay(waitMs)
                        dismiss(cleanId)
                    }
                }
            }
            return updatedItem
        }
    }

    /**
     * Launches a managed non-blocking background Pass-2 refinement job tied to [overlayId].
     * Automatically cancels cleanly whenever `dismiss`, `dismissAll`, `clearAll`, or `clearDrawOverlays` runs!
     */
    fun launchBackgroundRefine(
        overlayId: String,
        block: suspend () -> Unit
    ): Job {
        val cleanId = overlayId.trim()
        val job = synchronized(lock) {
            cancelBackgroundRefineLocked(cleanId)
            if (cleanId.isEmpty() || _activeOverlays.value.none { it.id == cleanId }) {
                return Job().apply { cancel() }
            }
            val created = timerScope.launch(start = CoroutineStart.LAZY) {
                val self = currentCoroutineContext()[Job]
                try {
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    Log.w(TAG, "Background Pass-2 refine failed for $cleanId: ${err.message}")
                } finally {
                    synchronized(lock) {
                        if (bgRefineJobs[cleanId] === self) {
                            bgRefineJobs.remove(cleanId)
                        }
                    }
                    val cur = _activeOverlays.value.firstOrNull { it.id == cleanId }
                    if (cur != null && cur.streamingStatus == "refining") {
                        updateStreamingStatus(cleanId, "")
                    }
                }
            }
            bgRefineJobs[cleanId] = created
            created
        }
        job.start()
        return job
    }

    /**
     * Brings back the most recently dismissed, replaced, or expired `DRAW` overlay immediately.
     */
    fun restoreLastDrawing(): VisualOverlayItem? {
        val nowMs = clock()
        synchronized(lock) {
            val archived = _lastArchivedDrawItem?.takeIf { it.shapes.isNotEmpty() } ?: return null
            val before = _activeOverlays.value
            pushUndoSnapshotLocked(before)
            redoStack.clear()

            val dur = if (archived.durationSec > 0f) {
                archived.durationSec.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC)
            } else {
                DEFAULT_DRAW_DURATION_SEC
            }
            val expires = if (archived.pinned || dur <= 0f) 0L else nowMs + (dur * 1000f).toLong().coerceAtLeast(1L)
            val restored = archived.copy(
                createdAtMs = nowMs,
                durationSec = dur,
                expiresAtMs = expires
            )

            val updated = before.filterNot { it.id == restored.id }.toMutableList()
            updated.add(restored)
            while (updated.size > MAX_ACTIVE_OVERLAYS) {
                val dropped = updated.removeAt(0)
                expiryJobs.remove(dropped.id)?.cancel()
            }
            _activeOverlays.value = updated.toList()
            rescheduleExpiryJobsLocked(updated, nowMs)
            return restored
        }
    }

    fun setPinned(overlayId: String? = null, pinned: Boolean): Pair<Boolean, String> {
        val nowMs = clock()
        val cleanId = overlayId?.trim().orEmpty()
        synchronized(lock) {
            val before = _activeOverlays.value
            val targets = before.filter { item ->
                if (cleanId.isNotEmpty()) item.id == cleanId
                else item.kind == VisualOverlayKind.DRAW
            }
            if (targets.isEmpty()) {
                return false to "No active screen drawing overlay found to ${if (pinned) "pin" else "unpin"}."
            }
            pushUndoSnapshotLocked(before)
            redoStack.clear()
            val targetIds = targets.map { it.id }.toSet()
            val updated = before.map { item ->
                if (item.id in targetIds) {
                    val dur = if (item.durationSec > 0f) item.durationSec else DEFAULT_DRAW_DURATION_SEC
                    val nextExpires = if (pinned) 0L else nowMs + (dur * 1000f).toLong().coerceAtLeast(1L)
                    item.copy(pinned = pinned, expiresAtMs = nextExpires)
                } else item
            }
            _activeOverlays.value = updated
            rescheduleExpiryJobsLocked(updated, nowMs)
            return true to if (pinned) {
                "Pinned ${targets.size} screen drawing layer${if (targets.size == 1) "" else "s"} (auto-dismiss disabled)."
            } else {
                "Unpinned ${targets.size} screen drawing layer${if (targets.size == 1) "" else "s"} (auto-dismiss restored)."
            }
        }
    }

    fun undo(): Pair<Boolean, String> {
        val nowMs = clock()
        synchronized(lock) {
            if (undoStack.isEmpty()) {
                return false to "Nothing to undo on active screen drawings."
            }
            val prev = undoStack.removeLast()
            pushRedoSnapshotLocked(_activeOverlays.value)
            _activeOverlays.value = prev
            rescheduleExpiryJobsLocked(prev, nowMs)
            return true to "Undid screen drawing change (undo=${undoStack.size}, redo=${redoStack.size})."
        }
    }

    fun redo(): Pair<Boolean, String> {
        val nowMs = clock()
        synchronized(lock) {
            if (redoStack.isEmpty()) {
                return false to "Nothing to redo on active screen drawings."
            }
            val next = redoStack.removeLast()
            pushUndoSnapshotLocked(_activeOverlays.value)
            _activeOverlays.value = next
            rescheduleExpiryJobsLocked(next, nowMs)
            return true to "Redid screen drawing change (undo=${undoStack.size}, redo=${redoStack.size})."
        }
    }

    /**
     * Adds a user-drawn stroke from interactive whiteboard mode (or erases intersecting vector shapes
     * when `brush == DrawBrush.ERASER`), recording an Undo snapshot automatically.
     */
    fun addUserStroke(
        points: List<Pair<Float, Float>>,
        color: String = currentWhiteboardColor(),
        brush: DrawBrush = DrawBrush.MARKER,
        strokeWidth: Float = brush.defaultStrokeDp
    ): DrawShape? {
        if (points.isEmpty()) return null
        val normPts = if (points.size == 1) {
            val p = points[0]
            listOf(p, (p.first + 0.004f).coerceAtMost(1f) to (p.second + 0.004f).coerceAtMost(1f))
        } else {
            points.take(VisualOverlayParser.MAX_DRAW_POINTS)
        }
        val nowMs = clock()
        synchronized(lock) {
            val before = _activeOverlays.value
            if (brush == DrawBrush.ERASER) {
                var removedAny = false
                val updated = before.mapNotNull { item ->
                    if (item.kind != VisualOverlayKind.DRAW) return@mapNotNull item
                    val remaining = item.shapes.filterNot { s ->
                        DrawingStudioHelper.eraserStrokeHitsDrawShape(normPts, s)
                    }
                    if (remaining.size != item.shapes.size) removedAny = true
                    if (remaining.isEmpty()) null else item.copy(shapes = remaining)
                }
                if (removedAny) {
                    pushUndoSnapshotLocked(before)
                    redoStack.clear()
                    _activeOverlays.value = updated
                    rescheduleExpiryJobsLocked(updated, nowMs)
                }
                return null
            }

            pushUndoSnapshotLocked(before)
            redoStack.clear()

            val existingIds = before.filter { it.kind == VisualOverlayKind.DRAW }
                .flatMap { it.shapes }
                .mapNotNull { it.id.takeIf(String::isNotBlank) }
                .toMutableSet()
            val strokeId = ShapeIdGenerator.ensureSemanticId(
                rawId = "",
                type = "user_stroke",
                existingIds = existingIds
            )
            val newShape = DrawShape(
                type = "freehand",
                id = strokeId,
                points = normPts,
                color = VisualOverlayParser.normalizeAccentColor(color),
                strokeWidth = strokeWidth.coerceIn(1f, 44f),
                brush = brush,
                delayMs = 0L,
                smooth = true
            )

            val lastDrawIdx = before.indexOfLast { it.kind == VisualOverlayKind.DRAW }
            val updated = if (lastDrawIdx >= 0) {
                val target = before[lastDrawIdx]
                val nextShapes = (target.shapes + newShape).takeLast(VisualOverlayParser.MAX_DRAW_SHAPES)
                val nextItem = target.copy(
                    shapes = nextShapes,
                    expiresAtMs = if (target.pinned || target.durationSec <= 0f) 0L
                    else nowMs + (target.durationSec * 1000f).toLong().coerceAtLeast(1L)
                )
                before.toMutableList().apply { this[lastDrawIdx] = nextItem }.toList()
            } else {
                val created = VisualOverlayItem(
                    id = "draw_${UUID.randomUUID().toString().take(8)}",
                    kind = VisualOverlayKind.DRAW,
                    title = "Whiteboard",
                    shapes = listOf(newShape),
                    accentColor = VisualOverlayParser.normalizeAccentColor(color),
                    durationSec = DEFAULT_DRAW_DURATION_SEC,
                    createdAtMs = nowMs,
                    expiresAtMs = nowMs + (DEFAULT_DRAW_DURATION_SEC * 1000f).toLong()
                )
                before + created
            }
            _activeOverlays.value = updated
            rescheduleExpiryJobsLocked(updated, nowMs)
            return newShape
        }
    }

    /**
     * Surgically modifies active screen drawing shapes (`move`, `scale`, `restyle`, `delete`, `add`)
     * — including `shape_id="all"` whole-drawing transforms — while recording a single atomic Undo snapshot.
     */
    fun modifyShapes(
        overlayId: String? = null,
        patches: List<DrawingShapePatch>,
        defaultBrush: DrawBrush = DrawBrush.MARKER
    ): Pair<Int, List<String>> {
        if (patches.isEmpty()) return 0 to emptyList()
        val nowMs = clock()
        val cleanId = overlayId?.trim().orEmpty()
        synchronized(lock) {
            val before = _activeOverlays.value
            val drawIndices = before.indices.filter { idx ->
                val it = before[idx]
                it.kind == VisualOverlayKind.DRAW && (cleanId.isEmpty() || it.id == cleanId)
            }
            if (drawIndices.isEmpty()) return 0 to emptyList()

            val mutable = before.toMutableList()
            var totalApplied = 0
            for (patch in patches) {
                val applyToAllLayers = cleanId.isEmpty() &&
                    (DrawingStudioHelper.isAllShapeTarget(patch.shapeId) ||
                        DrawingStudioHelper.isAllShapeTarget(patch.group) ||
                        patch.shapeIds.any { DrawingStudioHelper.isAllShapeTarget(it) }) &&
                    drawIndices.size > 1
                if (applyToAllLayers) {
                    val allShapes = drawIndices.flatMap { mutable[it].shapes }
                    if (allShapes.isNotEmpty()) {
                        val effectivePatch = if ((patch.action == "move" && (patch.x != null || patch.y != null)) ||
                            patch.action == "scale" || patch.action == "rotate"
                        ) {
                            val combined = DrawingStudioHelper.computeCombinedDrawBounds01(allShapes)
                            val cx = (combined[0] + combined[2]) * 0.5f
                            val cy = (combined[1] + combined[3]) * 0.5f
                            when (patch.action) {
                                "move" -> patch.copy(
                                    x = null,
                                    y = null,
                                    dx = if (patch.x != null) patch.x - cx else 0f,
                                    dy = if (patch.y != null) patch.y - cy else 0f
                                )
                                "scale" -> {
                                    // Scale each layer around the shared combined bounding-box center
                                    val factor = patch.scaleFactor?.coerceIn(0.1f, 5.0f) ?: 1f
                                    for (idx in drawIndices) {
                                        val item = mutable[idx]
                                        if (item.shapes.isEmpty()) continue
                                        val scaled = item.shapes.map { DrawingStudioHelper.scaleDrawShape(it, factor, cx, cy) }
                                        totalApplied += scaled.size
                                        val nextExpires = if (item.pinned || item.durationSec <= 0f) 0L
                                        else nowMs + (item.durationSec * 1000f).toLong().coerceAtLeast(1L)
                                        mutable[idx] = item.copy(shapes = scaled, expiresAtMs = nextExpires)
                                    }
                                    continue
                                }
                                else -> {
                                    // Rotate each layer rigidly around the shared combined bounding-box center
                                    val deltaDeg = patch.angleDeg
                                        ?: patch.rotation?.let { absTarget -> absTarget - allShapes.first().rotation }
                                        ?: 0f
                                    if (abs(deltaDeg) >= 0.001f) {
                                        for (idx in drawIndices) {
                                            val item = mutable[idx]
                                            if (item.shapes.isEmpty()) continue
                                            val rotated = item.shapes.map { DrawingStudioHelper.rotateDrawShape(it, deltaDeg, cx, cy) }
                                            totalApplied += rotated.size
                                            val nextExpires = if (item.pinned || item.durationSec <= 0f) 0L
                                            else nowMs + (item.durationSec * 1000f).toLong().coerceAtLeast(1L)
                                            mutable[idx] = item.copy(shapes = rotated, expiresAtMs = nextExpires)
                                        }
                                    }
                                    continue
                                }
                            }
                        } else patch

                        for (idx in drawIndices) {
                            val item = mutable[idx]
                            val (nextShapes, count) = DrawingStudioHelper.applyPatchesToDrawShapes(
                                existing = item.shapes,
                                patches = listOf(effectivePatch),
                                defaultBrush = defaultBrush
                            )
                            if (count > 0) {
                                totalApplied += count
                                val nextExpires = if (item.pinned || item.durationSec <= 0f) 0L
                                else nowMs + (item.durationSec * 1000f).toLong().coerceAtLeast(1L)
                                mutable[idx] = item.copy(shapes = nextShapes, expiresAtMs = nextExpires)
                            }
                        }
                    }
                    continue
                }

                val targetIdx = when {
                    cleanId.isNotEmpty() -> drawIndices.first()
                    patch.action == "add" -> drawIndices.last()
                    patch.shapeId.isNotBlank() || patch.shapeIds.isNotEmpty() || !patch.group.isNullOrBlank() -> {
                        drawIndices.lastOrNull { idx ->
                            DrawingStudioHelper.findMatchingDrawIndices(
                                list = mutable[idx].shapes,
                                shapeId = patch.shapeId,
                                shapeIds = patch.shapeIds,
                                group = patch.group
                            ).isNotEmpty()
                        } ?: drawIndices.last()
                    }
                    else -> drawIndices.last()
                }
                val item = mutable[targetIdx]
                val (nextShapes, count) = DrawingStudioHelper.applyPatchesToDrawShapes(
                    existing = item.shapes,
                    patches = listOf(patch),
                    defaultBrush = defaultBrush
                )
                if (count > 0) {
                    totalApplied += count
                    val nextExpires = if (item.pinned || item.durationSec <= 0f) 0L
                    else nowMs + (item.durationSec * 1000f).toLong().coerceAtLeast(1L)
                    mutable[targetIdx] = item.copy(shapes = nextShapes, expiresAtMs = nextExpires)
                }
            }
            if (totalApplied == 0) return 0 to emptyList()

            pushUndoSnapshotLocked(before)
            redoStack.clear()
            val cleaned = mutable.filterNot { it.kind == VisualOverlayKind.DRAW && it.shapes.isEmpty() }
            if (cleaned.none { it.kind == VisualOverlayKind.DRAW }) {
                archiveDrawOverlayLocked(before)
            }
            _activeOverlays.value = cleaned
            rescheduleExpiryJobsLocked(cleaned, nowMs)
            val remainingIds = cleaned.filter { it.kind == VisualOverlayKind.DRAW }
                .flatMap { it.shapes }
                .mapNotNull { it.id.takeIf(String::isNotBlank) }
            return totalApplied to remainingIds
        }
    }

    /**
     * Atomically replaces all shapes of the active screen drawing in one undoable step (used by `modify_drawing(action="refine")` when `replace_all` is returned).
     */
    fun replaceDrawShapes(
        overlayId: String? = null,
        newShapes: List<DrawShape>
    ): Pair<Int, List<String>> {
        if (newShapes.isEmpty()) return 0 to emptyList()
        val nowMs = clock()
        val cleanId = overlayId?.trim().orEmpty()
        synchronized(lock) {
            val before = _activeOverlays.value
            val targetIdx = before.indexOfLast { it.kind == VisualOverlayKind.DRAW && (cleanId.isEmpty() || it.id == cleanId) }
            if (targetIdx < 0) return 0 to emptyList()
            pushUndoSnapshotLocked(before)
            redoStack.clear()
            val target = before[targetIdx]
            val nextExpires = if (target.pinned || target.durationSec <= 0f) 0L
            else nowMs + (target.durationSec * 1000f).toLong().coerceAtLeast(1L)
            val stamped = newShapes.take(VisualOverlayParser.MAX_DRAW_SHAPES).map { it.copy(delayMs = 0L) }
            val updated = before.toMutableList().apply {
                this[targetIdx] = target.copy(shapes = stamped, expiresAtMs = nextExpires)
            }.toList()
            _activeOverlays.value = updated
            rescheduleExpiryJobsLocked(updated, nowMs)
            val ids = stamped.mapNotNull { it.id.takeIf(String::isNotBlank) }
            return stamped.size to ids
        }
    }

    fun listDrawShapes(overlayId: String? = null): List<Pair<String, DrawShape>> {
        val cleanId = overlayId?.trim().orEmpty()
        return _activeOverlays.value
            .filter { it.kind == VisualOverlayKind.DRAW && (cleanId.isEmpty() || it.id == cleanId) }
            .flatMap { item -> item.shapes.map { shape -> item.id to shape } }
    }

    fun activeDrawShapes(overlayId: String? = null): List<DrawShape> =
        listDrawShapes(overlayId).map { it.second }

    suspend fun <T> withOverlaysTemporarilyHidden(block: suspend () -> T): T {
        val hadAny = annotationAttached || fullscreenProjectionAttached || customCardAttached || drawClearChipAttached
        temporarilyHidden = true
        if (hadAny) {
            runCatching {
                val mainDisp = uiDispatcher ?: Dispatchers.Main.immediate
                withContext(mainDisp) {
                    annotationView?.visibility = View.INVISIBLE
                    fullscreenProjectionView?.visibility = View.INVISIBLE
                    customCardView?.visibility = View.INVISIBLE
                    drawClearChipView?.visibility = View.INVISIBLE
                }
            }
            delay(70L)
        }
        return try {
            block()
        } finally {
            temporarilyHidden = false
            if (hadAny || annotationAttached || fullscreenProjectionAttached || customCardAttached || drawClearChipAttached) {
                runCatching {
                    val mainDisp = uiDispatcher ?: Dispatchers.Main.immediate
                    withContext(mainDisp) {
                        if (annotationAttached) annotationView?.visibility = View.VISIBLE
                        if (fullscreenProjectionAttached) fullscreenProjectionView?.visibility = View.VISIBLE
                        if (customCardAttached) customCardView?.visibility = View.VISIBLE
                        if (drawClearChipAttached) drawClearChipView?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    fun dismiss(overlayId: String? = null): Int {
        val cleanId = overlayId?.trim().orEmpty()
        if (cleanId.isEmpty()) {
            return clearAll()
        }
        synchronized(lock) {
            expiryJobs.remove(cleanId)?.cancel()
            cancelBackgroundRefineLocked(cleanId)
            val before = _activeOverlays.value
            val removedItems = before.filter { it.id == cleanId }
            val after = before.filterNot { it.id == cleanId }
            val removed = before.size - after.size
            if (removed > 0) {
                archiveDrawOverlayLocked(removedItems)
                if (removedItems.any { it.kind == VisualOverlayKind.DRAW }) {
                    pushUndoSnapshotLocked(before)
                    redoStack.clear()
                }
                _activeOverlays.value = after
                if (after.none { it.kind == VisualOverlayKind.DRAW }) {
                    _whiteboardMode.value = false
                    cachedCleanScreenJpeg = null
                    cachedCleanCapturedAtMs = 0L
                    cachedCleanForegroundPkg = ""
                }
            }
            return removed
        }
    }

    fun dismissAll(): Int = clearAll()

    fun clearAll(): Int {
        synchronized(lock) {
            val before = _activeOverlays.value
            val count = before.size
            expiryJobs.values.forEach { it.cancel() }
            expiryJobs.clear()
            cancelBackgroundRefineLocked(null)
            _whiteboardMode.value = false
            cachedCleanScreenJpeg = null
            cachedCleanCapturedAtMs = 0L
            cachedCleanForegroundPkg = ""
            if (count > 0) {
                archiveDrawOverlayLocked(before)
                if (before.any { it.kind == VisualOverlayKind.DRAW }) {
                    pushUndoSnapshotLocked(before)
                    redoStack.clear()
                }
                _activeOverlays.value = emptyList()
            }
            return count
        }
    }

    fun clearDrawOverlays(): Int {
        synchronized(lock) {
            val before = _activeOverlays.value
            val removedItems = before.filter { it.kind == VisualOverlayKind.DRAW }
            val after = before.filterNot { item ->
                val isDraw = item.kind == VisualOverlayKind.DRAW
                if (isDraw) {
                    expiryJobs.remove(item.id)?.cancel()
                    cancelBackgroundRefineLocked(item.id)
                }
                isDraw
            }
            val removed = before.size - after.size
            _whiteboardMode.value = false
            cachedCleanScreenJpeg = null
            cachedCleanCapturedAtMs = 0L
            cachedCleanForegroundPkg = ""
            if (removed > 0) {
                archiveDrawOverlayLocked(removedItems)
                pushUndoSnapshotLocked(before)
                redoStack.clear()
                _activeOverlays.value = after
            }
            return removed
        }
    }

    fun clearProjections(): Int {
        synchronized(lock) {
            val before = _activeOverlays.value
            val after = before.filterNot { item ->
                val isProj = item.kind == VisualOverlayKind.PROJECT
                if (isProj) expiryJobs.remove(item.id)?.cancel()
                isProj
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
            val expiredItems = mutableListOf<VisualOverlayItem>()
            val after = before.filter { item ->
                val expired = !item.pinned && item.streamingStatus.isEmpty() && item.expiresAtMs in 1..nowMs
                if (expired) {
                    expiryJobs.remove(item.id)?.cancel()
                    cancelBackgroundRefineLocked(item.id)
                    expiredItems.add(item)
                }
                !expired
            }
            val removed = before.size - after.size
            if (removed > 0) {
                archiveDrawOverlayLocked(expiredItems)
                _activeOverlays.value = after
                if (after.none { it.kind == VisualOverlayKind.DRAW }) {
                    cachedCleanScreenJpeg = null
                    cachedCleanCapturedAtMs = 0L
                    cachedCleanForegroundPkg = ""
                }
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
                combine(activeOverlays, whiteboardMode, themeFlow, hyperIslandPrimaryFlow) { items, wb, settings, islandPrimary ->
                    arrayOf(items, wb, settings.hudColorTheme, islandPrimary)
                }.collectLatest { pack ->
                    @Suppress("UNCHECKED_CAST")
                    renderWindows(
                        items = pack[0] as List<VisualOverlayItem>,
                        isWhiteboard = pack[1] as Boolean,
                        theme = pack[2] as HudColorTheme,
                        hyperIslandPrimary = pack[3] as Boolean
                    )
                }
            } else {
                combine(activeOverlays, whiteboardMode, hyperIslandPrimaryFlow) { items, wb, islandPrimary ->
                    Triple(items, wb, islandPrimary)
                }.collectLatest { (items, wb, islandPrimary) ->
                    renderWindows(items, wb, HudColorTheme.JARVIS_AMBER, hyperIslandPrimary = islandPrimary)
                }
            }
        }
    }

    private fun renderWindows(
        items: List<VisualOverlayItem>,
        isWhiteboard: Boolean,
        theme: HudColorTheme,
        hyperIslandPrimary: Boolean = false
    ) {
        val ctx = hostContext ?: return
        val wm = windowManager ?: return

        val drawItems = items.filter { it.kind == VisualOverlayKind.DRAW && it.shapes.isNotEmpty() }
        val streamingDrawItems = items.filter { it.kind == VisualOverlayKind.DRAW && it.streamingStatus.isNotEmpty() }
        val activeStreamingStatus = streamingDrawItems.lastOrNull()?.streamingStatus.orEmpty()
        val fullscreenProjections = items.filter {
            it.kind == VisualOverlayKind.PROJECT &&
                it.projectionMode == ProjectionMode.FULLSCREEN &&
                it.html.isNotBlank()
        }
        val cardProjections = items.filter {
            it.kind == VisualOverlayKind.PROJECT &&
                it.projectionMode == ProjectionMode.CARD &&
                it.html.isNotBlank()
        }

        // 1. Full-screen 100% click-through transparent WebView scene projection (bottom layer)
        val topFullscreen = fullscreenProjections.lastOrNull()
        if (topFullscreen != null) {
            val view = ensureFullscreenProjectionAttached(ctx, wm)
            if (view != null) {
                Log.i(
                    TAG,
                    "Showing JarvisFullscreenProjectionView id=${topFullscreen.id} htmlLen=${topFullscreen.html.length} model=${topFullscreen.modelUsed}"
                )
                view.updateProjection(topFullscreen, theme)
            }
        } else {
            detachFullscreenProjectionWindow()
        }

        // 2. Full-screen marker/highlighter/pen/neon/studio canvas (click-through OR interactive touch whiteboard!)
        if (drawItems.isNotEmpty() || isWhiteboard) {
            val view = ensureAnnotationAttached(ctx, wm, touchable = isWhiteboard)
            if (view != null) {
                if (annotationAttached && annotationTouchable != isWhiteboard) {
                    annotationTouchable = isWhiteboard
                    runCatching {
                        wm.updateViewLayout(
                            view,
                            buildFullscreenOverlayLayoutParams("JarvisVisualMarkerLayer", touchable = isWhiteboard)
                        )
                    }
                }
                val wbInk = VisualOverlayColors.resolvePalette(currentWhiteboardColor(), theme).primaryArgb
                view.setWhiteboardMode(isWhiteboard, wbInk)
                val totalShapes = drawItems.sumOf { it.shapes.size }
                Log.i(
                    TAG,
                    "Showing JarvisAnnotationCanvasView layers=${drawItems.size} totalShapes=$totalShapes whiteboard=$isWhiteboard"
                )
                view.updateAnnotations(drawItems, theme)
            }
        } else {
            detachAnnotationWindow()
        }

        // 3. Floating Stark glass interactive HUD card (`mode == CARD`)
        val topCard = cardProjections.lastOrNull()
        if (topCard != null) {
            val customView = ensureCustomCardAttached(ctx, wm, topCard.position)
            if (customView != null) {
                if (customCardAttached && lastCustomCardPosition != topCard.position) {
                    lastCustomCardPosition = topCard.position
                    runCatching {
                        wm.updateViewLayout(
                            customView,
                            buildCardLayoutParams(ctx, wm, topCard.position, "JarvisCustomHudCard")
                        )
                    }
                }
                customView.updateCard(
                    item = topCard,
                    stackIndex = cardProjections.size,
                    stackTotal = cardProjections.size,
                    theme = theme
                )
            }
        } else {
            detachCustomCardWindow()
        }

        // 4. Compact Stark Marker Control Pill — hidden when HyperIsland is primary (except during
        // interactive Whiteboard finger-drawing mode where the ink-color selector lives on canvas).
        val showFloatingControlChip = (drawItems.isNotEmpty() || streamingDrawItems.isNotEmpty() || topFullscreen != null || isWhiteboard) &&
            (isWhiteboard || !hyperIslandPrimary)
        if (showFloatingControlChip) {
            val chipPos = if (topCard != null && topCard.position == "top_right") "top_left" else "top_right"
            val chip = ensureDrawClearChipAttached(ctx, wm, chipPos)
            if (chip != null) {
                if (drawClearChipAttached && lastClearChipPosition != chipPos) {
                    lastClearChipPosition = chipPos
                    runCatching {
                        wm.updateViewLayout(chip, buildCardLayoutParams(ctx, wm, chipPos, "JarvisDrawClearChip"))
                    }
                }
                val latestPassThrough = (fullscreenProjections + drawItems + streamingDrawItems).maxByOrNull { it.createdAtMs }
                val allTextBoxes = drawItems.isNotEmpty() &&
                    drawItems.all { item -> item.shapes.all { it.type == "textbox" } }
                val modePrefix = when {
                    isWhiteboard -> "Whiteboard"
                    topFullscreen != null -> "Projection"
                    allTextBoxes -> "Text Box"
                    else -> "Marker"
                }
                val modelTag = VisualOverlayParser.shortModelBadge(latestPassThrough?.modelUsed.orEmpty())
                val anyPinned = drawItems.any { it.pinned }
                val wbInk = VisualOverlayColors.resolvePalette(currentWhiteboardColor(), theme).primaryArgb
                chip.updateStyle(
                    accentColor = latestPassThrough?.accentColor ?: "theme",
                    theme = theme,
                    modeLabel = modePrefix,
                    modelTag = modelTag,
                    pinned = anyPinned,
                    canUndo = canUndo,
                    whiteboardActive = isWhiteboard,
                    showDrawControls = drawItems.isNotEmpty() || isWhiteboard,
                    whiteboardInkArgb = wbInk,
                    streamingStatus = activeStreamingStatus
                )
            }
        } else {
            detachDrawClearChipWindow()
        }

        if (temporarilyHidden) {
            annotationView?.visibility = View.INVISIBLE
            fullscreenProjectionView?.visibility = View.INVISIBLE
            customCardView?.visibility = View.INVISIBLE
            drawClearChipView?.visibility = View.INVISIBLE
        }
    }

    private fun ensureAnnotationAttached(
        ctx: Context,
        wm: WindowManager,
        touchable: Boolean = false
    ): JarvisAnnotationCanvasView? {
        val existing = annotationView
        if (existing != null && annotationAttached) return existing
        val view = existing ?: JarvisAnnotationCanvasView(ctx).apply {
            onUserStrokeCompleted = { normPts ->
                addUserStroke(normPts, color = currentWhiteboardColor(), brush = DrawBrush.MARKER)
            }
        }.also { annotationView = it }
        val params = buildFullscreenOverlayLayoutParams("JarvisVisualMarkerLayer", touchable = touchable)
        return runCatching {
            wm.addView(view, params)
            annotationAttached = true
            annotationTouchable = touchable
            Log.i(TAG, "Attached JarvisAnnotationCanvasView window (touchable=$touchable)")
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach marker canvas overlay window: ${err.message}")
        }.getOrNull()
    }

    private fun detachAnnotationWindow() {
        val view = annotationView ?: return
        view.stopAnimation()
        if (annotationAttached) {
            runCatching { windowManager?.removeViewImmediate(view) }
            annotationAttached = false
            annotationTouchable = false
        }
    }

    private fun ensureFullscreenProjectionAttached(
        ctx: Context,
        wm: WindowManager
    ): JarvisFullscreenProjectionView? {
        val existing = fullscreenProjectionView
        if (existing != null && fullscreenProjectionAttached) return existing
        val view = existing ?: JarvisFullscreenProjectionView(ctx).also { fullscreenProjectionView = it }
        val params = buildFullscreenPassthroughLayoutParams("JarvisFullscreenProjection")
        return runCatching {
            wm.addView(view, params)
            fullscreenProjectionAttached = true
            Log.i(TAG, "Attached JarvisFullscreenProjectionView window")
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach fullscreen projection WebView window: ${err.message}")
        }.getOrNull()
    }

    private fun detachFullscreenProjectionWindow() {
        val view = fullscreenProjectionView ?: return
        if (fullscreenProjectionAttached) {
            runCatching { windowManager?.removeViewImmediate(view) }
            fullscreenProjectionAttached = false
        }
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
        wm: WindowManager,
        position: String
    ): JarvisDrawClearChipView? {
        val existing = drawClearChipView
        if (existing != null && drawClearChipAttached) return existing
        val view = existing ?: JarvisDrawClearChipView(
            context = ctx,
            onClearRequested = { clearAll() },
            onPinToggled = {
                val anyPinned = _activeOverlays.value.any { it.kind == VisualOverlayKind.DRAW && it.pinned }
                setPinned(overlayId = null, pinned = !anyPinned)
            },
            onUndoRequested = { undo() },
            onWhiteboardToggled = { toggleWhiteboardMode() },
            onColorCycleRequested = { cycleWhiteboardColor() },
            onPromoteToWindowRequested = {
                timerScope.launch {
                    runCatching { onPromoteToWindowRequested?.invoke() }
                }
            }
        ).also { drawClearChipView = it }
        val params = buildCardLayoutParams(ctx, wm, position, "JarvisDrawClearChip")
        return runCatching {
            wm.addView(view, params)
            drawClearChipAttached = true
            lastClearChipPosition = position
            view
        }.onFailure { err ->
            Log.w(TAG, "Unable to attach Clear chip window: ${err.message}")
        }.getOrNull()
    }

    private fun detachDrawClearChipWindow() {
        val view = drawClearChipView ?: return
        if (drawClearChipAttached) {
            runCatching { windowManager?.removeViewImmediate(view) }
            drawClearChipAttached = false
        }
        lastClearChipPosition = ""
    }

    private fun detachHostInternal() {
        renderJob?.cancel()
        renderJob = null
        detachAnnotationWindow()
        detachFullscreenProjectionWindow()
        detachCustomCardWindow()
        detachDrawClearChipWindow()
        fullscreenProjectionView?.destroyWebView()
        customCardView?.destroyWebView()
        annotationView = null
        fullscreenProjectionView = null
        customCardView = null
        drawClearChipView = null
        windowManager = null
        hostContext = null
    }

    private fun buildFullscreenPassthroughLayoutParams(windowTitle: String): WindowManager.LayoutParams =
        buildFullscreenOverlayLayoutParams(windowTitle, touchable = false)

    private fun buildFullscreenOverlayLayoutParams(
        windowTitle: String,
        touchable: Boolean
    ): WindowManager.LayoutParams {
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val flags = if (touchable) baseFlags else (baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = windowTitle
        }
    }

    private fun buildCardLayoutParams(
        ctx: Context,
        wm: WindowManager,
        position: String,
        windowTitle: String = "JarvisCustomHudCard"
    ): WindowManager.LayoutParams {
        val density = ctx.resources.displayMetrics.density
        val topInset = resolveTopSafeInsetPx(ctx, wm, density)
        val bottomInset = resolveBottomSafeInsetPx(ctx, wm, density)
        val edgeMargin = (12f * density).toInt()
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
        const val MAX_HISTORY_DEPTH = 20
        const val DEFAULT_DRAW_DURATION_SEC = 60f
        const val MIN_DURATION_SEC = 0f
        const val MAX_DURATION_SEC = 180f
        const val AUTO_RESTORE_WINDOW_MS = 300_000L
        const val CLEAN_SCREEN_CACHE_TTL_MS = 45_000L
    }
}

/**
 * Full-screen 100% click-through Preset-Free Screen Marker canvas (`kind == VisualOverlayKind.DRAW`).
 * Supports true brush-specific painting (`MARKER`, `HIGHLIGHTER`, `PEN`, `NEON`) and staggered
 * sequential stroke-draw reveal (`delayMs` + 500ms `PathMeasure.getSegment` animation).
 */
class JarvisAnnotationCanvasView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private var annotations: List<VisualOverlayItem> = emptyList()
    private var theme: HudColorTheme = HudColorTheme.JARVIS_AMBER

    private var animator: ValueAnimator? = null
    private var animStartUptimeMs: Long = SystemClock.uptimeMillis()
    private var lastAnimatorTickUptimeMs: Long = 0L
    private var elapsedSec: Float = 0f
    private val itemEntranceUptime = mutableMapOf<String, Long>()
    private val shapeEntranceUptime = mutableMapOf<String, Long>()

    private val boxRect = RectF()
    private val textBoxRect = RectF()
    private val chipRect = RectF()
    private val ovalRect = RectF()
    private val arrowHeadPath = Path()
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
        color = Color.argb(205, 6, 8, 12)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shadowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val chipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val chipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f * density
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = 13f * density
        color = Color.rgb(245, 247, 250)
    }
    private val textBoxBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textBoxBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textBoxDividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textBoxHeaderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val textBoxBodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val textBoxHaloPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }

    private var cachedBlurRadius: Float = -1f
    private var cachedBlurFilter: BlurMaskFilter? = null

    // Interactive whiteboard touch co-drawing state (v6.0.0 Phase 5)
    private var whiteboardEnabled: Boolean = false
    private var whiteboardInkArgb: Int = 0xFFF0B44C.toInt()
    private val liveStrokePoints = mutableListOf<Pair<Float, Float>>()
    private val liveStrokePath = Path()
    private val liveStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 6.5f * density
        color = 0xFFF0B44C.toInt()
    }
    var onUserStrokeCompleted: ((List<Pair<Float, Float>>) -> Unit)? = null

    init {
        setWillNotDraw(false)
    }

    fun setWhiteboardMode(enabled: Boolean, inkArgb: Int) {
        whiteboardEnabled = enabled
        whiteboardInkArgb = inkArgb
        liveStrokePaint.color = inkArgb
        if (!enabled && liveStrokePoints.isNotEmpty()) {
            liveStrokePoints.clear()
        }
        invalidate()
    }

    fun setWhiteboardInkColor(inkArgb: Int) {
        whiteboardInkArgb = inkArgb
        liveStrokePaint.color = inkArgb
        invalidate()
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!whiteboardEnabled || width <= 0 || height <= 0) return false
        val nx = (event.x / width.toFloat()).coerceIn(0f, 1f)
        val ny = (event.y / height.toFloat()).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                liveStrokePoints.clear()
                liveStrokePoints.add(nx to ny)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val last = liveStrokePoints.lastOrNull()
                if (last == null || abs(last.first - nx) > 0.004f || abs(last.second - ny) > 0.004f) {
                    if (liveStrokePoints.size < VisualOverlayParser.MAX_DRAW_POINTS) {
                        liveStrokePoints.add(nx to ny)
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                liveStrokePoints.add(nx to ny)
                val committed = liveStrokePoints.toList()
                liveStrokePoints.clear()
                invalidate()
                onUserStrokeCompleted?.invoke(committed)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                liveStrokePoints.clear()
                invalidate()
                return true
            }
        }
        return true
    }

    fun updateAnnotations(items: List<VisualOverlayItem>, newTheme: HudColorTheme) {
        val nowUptime = SystemClock.uptimeMillis()
        val liveIds = items.map { it.id }.toSet()
        itemEntranceUptime.keys.retainAll(liveIds)
        val liveShapeKeys = HashSet<String>()
        for (it in items) {
            val isNewItem = !itemEntranceUptime.containsKey(it.id)
            val baseUptime = itemEntranceUptime.getOrPut(it.id) { nowUptime }
            it.shapes.forEachIndexed { idx, shape ->
                val sKey = "${it.id}#${shape.id.ifBlank { idx.toString() }}"
                liveShapeKeys.add(sKey)
                // Preserve original entrance uptime for existing shapes so streamed appends never re-animate them!
                shapeEntranceUptime.putIfAbsent(sKey, if (isNewItem) baseUptime else nowUptime)
            }
        }
        shapeEntranceUptime.keys.retainAll(liveShapeKeys)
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

    private fun isSystemAnimationEnabled(): Boolean {
        val animatorsOn = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
        if (!animatorsOn) return false
        val scale = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
        return scale > 0f
    }

    private fun startAnimation() {
        if (!isSystemAnimationEnabled()) {
            stopAnimation()
            return
        }
        if (animator?.isRunning == true) return
        animStartUptimeMs = SystemClock.uptimeMillis()
        lastAnimatorTickUptimeMs = animStartUptimeMs
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 4_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                lastAnimatorTickUptimeMs = now
                elapsedSec = (now - animStartUptimeMs) / 1000f
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (annotations.isEmpty() && liveStrokePoints.isEmpty()) return

        val nowUptime = SystemClock.uptimeMillis()
        val animateReveal = isSystemAnimationEnabled()
        var needsNextFrame = false
        for (item in annotations) {
            if (item.kind != VisualOverlayKind.DRAW || item.shapes.isEmpty()) continue
            val itemStartUptime = itemEntranceUptime[item.id] ?: nowUptime
            val palette = VisualOverlayColors.resolvePalette(item.accentColor, theme)
            if (drawVectorShapes(canvas, w, h, item, palette, nowUptime, itemStartUptime, animateReveal)) {
                needsNextFrame = true
            }
        }
        // Live finger whiteboard stroke preview
        if (whiteboardEnabled && liveStrokePoints.size >= 2) {
            liveStrokePath.reset()
            liveStrokePath.moveTo(liveStrokePoints[0].first * w, liveStrokePoints[0].second * h)
            for (i in 1 until liveStrokePoints.size) {
                liveStrokePath.lineTo(liveStrokePoints[i].first * w, liveStrokePoints[i].second * h)
            }
            liveStrokePaint.color = whiteboardInkArgb
            canvas.drawPath(liveStrokePath, liveStrokePaint)
        }
        if (needsNextFrame && (animator?.isRunning != true || nowUptime - lastAnimatorTickUptimeMs > 40L)) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawVectorShapes(
        canvas: Canvas,
        w: Float,
        h: Float,
        item: VisualOverlayItem,
        basePalette: VisualAccentPalette,
        nowUptime: Long,
        itemStartUptime: Long,
        animateReveal: Boolean
    ): Boolean {
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.5f)
        var stillRevealing = false

        for ((shapeIdx, shape) in item.shapes.withIndex()) {
            val revealT: Float
            val fadeT: Float
            if (!animateReveal) {
                revealT = 1f
                fadeT = 1f
            } else {
                val sKey = "${item.id}#${shape.id.ifBlank { shapeIdx.toString() }}"
                val shapeStart = if (shape.delayMs == 0L) {
                    shapeEntranceUptime[sKey] ?: itemStartUptime
                } else {
                    itemStartUptime
                }
                val drawElapsedMs = (nowUptime - shapeStart).coerceAtLeast(0L)
                if (drawElapsedMs < shape.delayMs) {
                    stillRevealing = true
                    continue
                }
                val shapeElapsedMs = (drawElapsedMs - shape.delayMs).coerceAtLeast(0L)
                val rawT = (shapeElapsedMs / STROKE_REVEAL_DURATION_MS).coerceIn(0f, 1f)
                if (rawT < 1f) stillRevealing = true
                revealT = easeOutCubic(rawT)
                fadeT = (revealT * 2.2f).coerceIn(0f, 1f)
            }

            val shapePalette = if (shape.color.isBlank() || shape.color.equals("theme", ignoreCase = true)) {
                basePalette
            } else {
                VisualOverlayColors.resolvePalette(shape.color, theme)
            }
            val effectiveStrokeDp = if (shape.brush == DrawBrush.HIGHLIGHTER) {
                shape.strokeWidth.coerceIn(10f, 44f)
            } else {
                shape.strokeWidth.coerceIn(1f, 36f)
            }
            val strokePx = effectiveStrokeDp * density
            val shapeOpacity = shape.opacity.coerceIn(0.05f, 1f)
            val effFadeT = fadeT * shapeOpacity
            val dashEffect = if (shape.dashed) {
                DashPathEffect(floatArrayOf(strokePx * 3.0f, strokePx * 2.2f), 0f)
            } else {
                null
            }

            val b01 = DrawingStudioHelper.computeDrawShapeBounds01(shape)
            val pivotX = ((b01[0] + b01[2]) * 0.5f) * w
            val pivotY = ((b01[1] + b01[3]) * 0.5f) * h
            val rotated = abs(shape.rotation) > 0.01f
            if (rotated) {
                canvas.save()
                canvas.rotate(shape.rotation, pivotX, pivotY)
            }

            when (shape.type) {
                "freehand", "polygon", "star" -> {
                    val pts = shape.points
                    if (pts.size < 2) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    drawShapePath.reset()
                    drawShapePath.moveTo(pts[0].first * w, pts[0].second * h)
                    if (shape.smooth && shape.type == "freehand" && pts.size >= 3) {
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
                    val isClosed = shape.closed || shape.type == "polygon" || shape.type == "star"
                    if (isClosed) drawShapePath.close()

                    drawShapePath.computeBounds(drawBoundsRect, true)
                    if (shape.fill || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        configureOverlayFillPaint(shape, drawBoundsRect, shapePalette, revealT * shapeOpacity, if (shape.brush == DrawBrush.HIGHLIGHTER) 54 else 58)
                        canvas.drawPath(drawShapePath, fillPaint)
                        fillPaint.shader = null
                    }
                    val useTaper = shape.type == "freehand" && !isClosed && pts.size >= 3 &&
                        shape.brush in setOf(DrawBrush.MARKER, DrawBrush.PEN, DrawBrush.PENCIL, DrawBrush.CALLIGRAPHY) &&
                        dashEffect == null && revealT >= 0.99f
                    if (useTaper) {
                        strokeTaperedOverlayPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, shapeOpacity, pulse, shape.shadow)
                    } else {
                        strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect, shapeOpacity, shape.shadow)
                    }

                    if (shape.label.isNotBlank()) {
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, effFadeT)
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
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect, shapeOpacity, shape.shadow)

                    if (shape.label.isNotBlank()) {
                        val mx = (sx + ex) * 0.5f
                        val my = (sy + ey) * 0.5f
                        drawBoundsRect.set(mx - 4f, my - 4f, mx + 4f, my + 4f)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, effFadeT)
                    }
                }

                "arrow" -> {
                    val sx = shape.x1 * w
                    val sy = shape.y1 * h
                    val ex = shape.x2 * w
                    val ey = shape.y2 * h
                    val dx = ex - sx
                    val dy = ey - sy
                    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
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
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect, shapeOpacity, shape.shadow)

                    if (revealT > 0.14f) {
                        pathMeasure.setPath(drawShapePath, false)
                        val len = pathMeasure.length
                        if (len > 2f && pathMeasure.getPosTan((len * revealT).coerceIn(0f, len), tipPos, tipTan)) {
                            val tipX = tipPos[0]
                            val tipY = tipPos[1]
                            val angle = atan2(tipTan[1].toDouble(), tipTan[0].toDouble())
                            val headLen = max(13f * density, strokePx * 2.8f).coerceAtMost(38f * density)
                            drawStyledArrowhead(canvas, tipX, tipY, angle, headLen, shape.arrowHead, shape.brush, strokePx, shapePalette, effFadeT, pulse)
                        }
                        if (shape.arrowHead == "double" && len > 2f && pathMeasure.getPosTan(0f, tipPos, tipTan)) {
                            val startAngle = atan2(-tipTan[1].toDouble(), -tipTan[0].toDouble())
                            val headLen = max(13f * density, strokePx * 2.8f).coerceAtMost(38f * density)
                            drawStyledArrowhead(canvas, sx, sy, startAngle, headLen, "single", shape.brush, strokePx, shapePalette, effFadeT, pulse)
                        }
                    }

                    if (shape.label.isNotBlank()) {
                        val lx = if (abs(shape.curve) > 0.001f) (mx + ctrlX) * 0.5f else mx
                        val ly = if (abs(shape.curve) > 0.001f) (my + ctrlY) * 0.5f else my
                        drawBoundsRect.set(lx - 4f, ly - 4f, lx + 4f, ly + 4f)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, effFadeT)
                    }
                }

                "bracket", "brace" -> {
                    val sx = shape.x1 * w; val sy = shape.y1 * h
                    val ex = shape.x2 * w; val ey = shape.y2 * h
                    val bPath = ImageCanvasEngine.buildBracketPath(sx, sy, ex, ey, shape.bracketStyle, shape.bracketSide, density)
                    strokeBrushPath(canvas, bPath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect, shapeOpacity, shape.shadow)
                    if (shape.label.isNotBlank()) {
                        bPath.computeBounds(drawBoundsRect, true)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, effFadeT)
                    }
                }

                "badge_icon" -> {
                    drawOverlayBadgeIcon(canvas, w, h, shape, shapePalette, effFadeT)
                }

                "rect" -> {
                    val left = min(shape.x1, shape.x2) * w
                    val right = max(shape.x1, shape.x2) * w
                    val top = min(shape.y1, shape.y2) * h
                    val bottom = max(shape.y1, shape.y2) * h
                    if (right - left < 2f || bottom - top < 2f) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    boxRect.set(left, top, right, bottom)
                    val cr = min(shape.cornerRadius * density, min(boxRect.width(), boxRect.height()) * 0.45f)

                    drawShapePath.reset()
                    drawShapePath.addRoundRect(boxRect, cr, cr, Path.Direction.CW)
                    if (shape.fill || shape.brush == DrawBrush.HIGHLIGHTER || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        configureOverlayFillPaint(shape, boxRect, shapePalette, revealT * shapeOpacity, if (shape.brush == DrawBrush.HIGHLIGHTER) 88 else 48)
                        canvas.drawRoundRect(boxRect, cr, cr, fillPaint)
                        fillPaint.shader = null
                    }
                    if (shape.brush != DrawBrush.HIGHLIGHTER || !shape.fill) {
                        strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect, shapeOpacity, shape.shadow)
                    }

                    if (shape.label.isNotBlank()) {
                        drawFloatingLabelChip(canvas, w, h, boxRect, shape.label, shapePalette, effFadeT)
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
                    if (shape.fill || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        configureOverlayFillPaint(shape, ovalRect, shapePalette, revealT * shapeOpacity, if (shape.brush == DrawBrush.HIGHLIGHTER) 62 else 44)
                        canvas.drawOval(ovalRect, fillPaint)
                        fillPaint.shader = null
                    }
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect, shapeOpacity, shape.shadow)

                    if (shape.label.isNotBlank()) {
                        drawFloatingLabelChip(canvas, w, h, ovalRect, shape.label, shapePalette, effFadeT)
                    }
                }

                "svg_path" -> {
                    if (shape.svgPath.isBlank()) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    drawShapePath.reset()
                    SvgPathHelper.buildAndroidPath(shape.svgPath, w, h, drawShapePath)
                    drawShapePath.computeBounds(drawBoundsRect, true)
                    if (shape.fill || (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank())) {
                        configureOverlayFillPaint(shape, drawBoundsRect, shapePalette, revealT * shapeOpacity, if (shape.brush == DrawBrush.HIGHLIGHTER) 62 else 48)
                        canvas.drawPath(drawShapePath, fillPaint)
                        fillPaint.shader = null
                    }
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect, shapeOpacity, shape.shadow)

                    if (shape.label.isNotBlank() && !drawBoundsRect.isEmpty) {
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, effFadeT)
                    }
                }

                "text" -> {
                    val txt = shape.text.ifBlank { shape.label }.trim()
                    if (txt.isEmpty()) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    drawVectorTextBadge(canvas, w, h, shape, txt, shapePalette, effFadeT)
                }

                "textbox" -> {
                    if (shape.text.isBlank() && shape.title.isBlank()) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    drawTextBox(canvas, w, h, shape, shapePalette, effFadeT)
                }

                "callout" -> {
                    if (shape.text.isBlank() && shape.title.isBlank()) {
                        if (rotated) canvas.restore()
                        continue
                    }
                    drawOverlayCallout(canvas, w, h, shape, shapePalette, effFadeT)
                }
            }
            if (rotated) {
                canvas.restore()
            }
        }
        return stillRevealing
    }

    private fun configureOverlayFillPaint(
        shape: DrawShape,
        bounds: RectF,
        palette: VisualAccentPalette,
        alphaScale: Float,
        defaultAlpha: Int
    ) {
        val a = alphaScale.coerceIn(0f, 1f)
        if (shape.fillGradientStart.isNotBlank() && shape.fillGradientEnd.isNotBlank()) {
            val sArgb = withAlpha(ImageCanvasEngine.parseColorArgb(shape.fillGradientStart, palette.primaryArgb), (215 * a).toInt())
            val eArgb = withAlpha(ImageCanvasEngine.parseColorArgb(shape.fillGradientEnd, palette.secondaryArgb), (215 * a).toInt())
            fillPaint.shader = if (shape.gradientType == "radial") {
                val r = max(bounds.width(), bounds.height()).coerceAtLeast(16f) * 0.65f
                RadialGradient(bounds.centerX(), bounds.centerY(), r, sArgb, eArgb, Shader.TileMode.CLAMP)
            } else {
                LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom, sArgb, eArgb, Shader.TileMode.CLAMP)
            }
        } else {
            fillPaint.shader = null
            fillPaint.color = withAlpha(palette.primaryArgb, (defaultAlpha * a).toInt())
        }
    }

    private fun strokeTaperedOverlayPath(
        canvas: Canvas,
        sourcePath: Path,
        brush: DrawBrush,
        strokePx: Float,
        palette: VisualAccentPalette,
        opacity: Float,
        pulse: Float,
        dropShadow: Boolean
    ) {
        pathMeasure.setPath(sourcePath, false)
        val totalLen = pathMeasure.length
        if (totalLen < strokePx * 2.5f) {
            strokeBrushPath(canvas, sourcePath, brush, strokePx, palette, 1f, pulse, null, opacity, dropShadow)
            return
        }
        val taperLen = totalLen * 0.12f
        partialShapePath.reset()
        pathMeasure.getSegment(taperLen, totalLen - taperLen, partialShapePath, true)
        strokeBrushPath(canvas, partialShapePath, brush, strokePx, palette, 1f, pulse, null, opacity, dropShadow)

        val steps = 4
        val seg = Path()
        for (i in 0 until steps) {
            val f0 = i.toFloat() / steps
            val f1 = (i + 1).toFloat() / steps
            val widthFactor = 0.35f + 0.65f * ((f0 + f1) * 0.5f)
            seg.reset()
            pathMeasure.getSegment(taperLen * f0, taperLen * f1, seg, true)
            strokeBrushPath(canvas, seg, brush, (strokePx * widthFactor).coerceAtLeast(1.4f), palette, 1f, pulse, null, opacity, false)

            seg.reset()
            pathMeasure.getSegment(totalLen - taperLen * f1, totalLen - taperLen * f0, seg, true)
            strokeBrushPath(canvas, seg, brush, (strokePx * widthFactor).coerceAtLeast(1.4f), palette, 1f, pulse, null, opacity, false)
        }
    }

    private fun drawStyledArrowhead(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        angle: Double,
        headLen: Float,
        headStyle: String,
        brush: DrawBrush,
        strokePx: Float,
        palette: VisualAccentPalette,
        fadeT: Float,
        pulse: Float
    ) {
        when (headStyle) {
            "dot" -> {
                fillPaint.shader = null
                fillPaint.color = withAlpha(palette.primaryArgb, (242 * fadeT).toInt())
                canvas.drawCircle(tipX, tipY, max(strokePx * 1.15f, headLen * 0.34f), fillPaint)
            }
            "hollow" -> {
                val spread = 0.48
                arrowHeadPath.reset()
                arrowHeadPath.moveTo(tipX, tipY)
                arrowHeadPath.lineTo(tipX - headLen * cos(angle - spread).toFloat(), tipY - headLen * sin(angle - spread).toFloat())
                arrowHeadPath.lineTo(tipX - headLen * cos(angle + spread).toFloat(), tipY - headLen * sin(angle + spread).toFloat())
                arrowHeadPath.close()
                fillPaint.shader = null
                fillPaint.color = Color.argb((175 * fadeT).toInt(), 8, 12, 20)
                canvas.drawPath(arrowHeadPath, fillPaint)
                strokePaint.strokeWidth = max(2f, strokePx * 0.72f)
                strokePaint.color = withAlpha(palette.primaryArgb, (242 * fadeT).toInt())
                canvas.drawPath(arrowHeadPath, strokePaint)
            }
            else -> {
                val headSpread = 0.48
                val ax1 = tipX - headLen * cos(angle - headSpread).toFloat()
                val ay1 = tipY - headLen * sin(angle - headSpread).toFloat()
                val ax2 = tipX - headLen * cos(angle + headSpread).toFloat()
                val ay2 = tipY - headLen * sin(angle + headSpread).toFloat()
                arrowHeadPath.reset()
                arrowHeadPath.moveTo(tipX, tipY)
                arrowHeadPath.lineTo(ax1, ay1)
                arrowHeadPath.lineTo(ax2, ay2)
                arrowHeadPath.close()
                drawArrowheadForBrush(canvas, arrowHeadPath, brush, strokePx, palette, fadeT, pulse)
            }
        }
    }

    private fun drawOverlayBadgeIcon(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        shape: DrawShape,
        palette: VisualAccentPalette,
        alphaT: Float
    ) {
        val a = alphaT.coerceIn(0f, 1f)
        if (a <= 0.01f) return
        val cx = shape.x1 * screenW
        val cy = shape.y1 * screenH
        val rad = (shape.rx * min(screenW, screenH)).coerceIn(14f * density, 56f * density)
        ovalRect.set(cx - rad, cy - rad, cx + rad, cy + rad)

        if (shape.shadow) {
            fillPaint.shader = null
            fillPaint.color = Color.argb((84 * a).toInt(), 0, 0, 0)
            canvas.drawCircle(cx, cy + 2.5f * density, rad * 1.05f, fillPaint)
        }
        configureOverlayFillPaint(shape, ovalRect, palette, a, 232)
        strokePaint.strokeWidth = max(1.8f * density, rad * 0.12f)
        strokePaint.color = withAlpha(palette.highlightArgb, (232 * a).toInt())

        val fgColor = if (isDarkColor(palette.primaryArgb)) 0xFFF8FAFC.toInt() else 0xFF0F172A.toInt()
        val symPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = max(2.2f * density, rad * 0.22f)
            color = withAlpha(fgColor, (248 * a).toInt())
        }

        when (shape.icon) {
            "warning" -> {
                drawShapePath.reset()
                drawShapePath.moveTo(cx, cy - rad)
                drawShapePath.lineTo(cx + rad * 0.96f, cy + rad * 0.82f)
                drawShapePath.lineTo(cx - rad * 0.96f, cy + rad * 0.82f)
                drawShapePath.close()
                canvas.drawPath(drawShapePath, fillPaint)
                fillPaint.shader = null
                canvas.drawPath(drawShapePath, strokePaint)
                canvas.drawLine(cx, cy - rad * 0.34f, cx, cy + rad * 0.22f, symPaint)
                fillPaint.color = symPaint.color
                canvas.drawCircle(cx, cy + rad * 0.50f, rad * 0.13f, fillPaint)
            }
            "pin" -> {
                drawShapePath.reset()
                drawShapePath.addCircle(cx, cy - rad * 0.22f, rad * 0.72f, Path.Direction.CW)
                drawShapePath.moveTo(cx - rad * 0.52f, cy + rad * 0.18f)
                drawShapePath.lineTo(cx, cy + rad * 1.10f)
                drawShapePath.lineTo(cx + rad * 0.52f, cy + rad * 0.18f)
                drawShapePath.close()
                canvas.drawPath(drawShapePath, fillPaint)
                fillPaint.shader = null
                canvas.drawPath(drawShapePath, strokePaint)
                fillPaint.color = symPaint.color
                canvas.drawCircle(cx, cy - rad * 0.22f, rad * 0.26f, fillPaint)
            }
            else -> {
                canvas.drawCircle(cx, cy, rad, fillPaint)
                fillPaint.shader = null
                canvas.drawCircle(cx, cy, rad, strokePaint)
                when (shape.icon) {
                    "check" -> {
                        drawShapePath.reset()
                        drawShapePath.moveTo(cx - rad * 0.44f, cy + rad * 0.02f)
                        drawShapePath.lineTo(cx - rad * 0.12f, cy + rad * 0.36f)
                        drawShapePath.lineTo(cx + rad * 0.48f, cy - rad * 0.34f)
                        canvas.drawPath(drawShapePath, symPaint)
                    }
                    "cross" -> {
                        val d = rad * 0.38f
                        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, symPaint)
                        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, symPaint)
                    }
                    "star" -> {
                        val sp = DrawingStudioHelper.computeRegularPolygonPoints(0.5f, 0.5f, 0.5f, 0.5f, 5, 0f, 0.44f)
                        drawShapePath.reset()
                        sp.forEachIndexed { i, (px, py) ->
                            val sx = cx + (px - 0.5f) * rad * 1.32f
                            val sy = cy + (py - 0.5f) * rad * 1.32f
                            if (i == 0) drawShapePath.moveTo(sx, sy) else drawShapePath.lineTo(sx, sy)
                        }
                        drawShapePath.close()
                        fillPaint.color = symPaint.color
                        canvas.drawPath(drawShapePath, fillPaint)
                    }
                    else -> {
                        drawTextPaint.textSize = rad * 1.15f
                        drawTextPaint.color = symPaint.color
                        val txt = shape.icon.uppercase().take(2)
                        val tw = drawTextPaint.measureText(txt)
                        val fm = drawTextPaint.fontMetrics
                        canvas.drawText(txt, cx - tw * 0.5f, cy - (fm.descent + fm.ascent) * 0.5f, drawTextPaint)
                    }
                }
            }
        }
        if (shape.label.isNotBlank()) {
            drawFloatingLabelChip(canvas, screenW, screenH, ovalRect, shape.label, palette, a)
        }
    }

    private fun drawOverlayCallout(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        shape: DrawShape,
        palette: VisualAccentPalette,
        alphaT: Float
    ) {
        val a = alphaT.coerceIn(0f, 1f)
        if (a <= 0.01f) return
        // Draw speech tail or thought dots pointing to (tailX, tailY) behind the rounded text box
        if (!shape.tailX.isNaN() && !shape.tailY.isNaN()) {
            val widthFrac = if (shape.x2 > shape.x1) (shape.x2 - shape.x1) else 0.38f
            val boxW = (widthFrac * screenW).coerceIn(110f * density, (screenW - 20f * density).coerceAtLeast(110f * density))
            val estH = if (shape.y2 > shape.y1) (shape.y2 - shape.y1) * screenH else 72f * density
            val left = (shape.x1 * screenW).coerceIn(10f * density, (screenW - boxW - 10f * density).coerceAtLeast(10f * density))
            val top = (shape.y1 * screenH).coerceIn(32f * density, (screenH - estH - 24f * density).coerceAtLeast(32f * density))
            val rect = RectF(left, top, left + boxW, top + estH)
            val tx = shape.tailX * screenW
            val ty = shape.tailY * screenH
            val bgArgb = when (shape.boxStyle) {
                TextBoxStyle.PAPER -> Color.argb((0xF2 * a).toInt(), 255, 255, 255)
                TextBoxStyle.STICKY -> Color.argb((0xF0 * a).toInt(), 0xFE, 0xF3, 0xC7)
                else -> Color.argb((0xE4 * a).toInt(), 0x08, 0x0C, 0x14)
            }
            textBoxBgPaint.color = bgArgb
            textBoxBorderPaint.strokeWidth = 1.4f * density
            textBoxBorderPaint.color = withAlpha(palette.primaryArgb, (220 * a).toInt())

            val edgeX = tx.coerceIn(rect.left + 16f * density, (rect.right - 16f * density).coerceAtLeast(rect.left + 16f * density))
            val edgeY = if (ty >= rect.centerY()) rect.bottom else rect.top
            if (shape.tailStyle == "thought") {
                val d1x = edgeX + (tx - edgeX) * 0.36f; val d1y = edgeY + (ty - edgeY) * 0.36f
                val d2x = edgeX + (tx - edgeX) * 0.74f; val d2y = edgeY + (ty - edgeY) * 0.74f
                canvas.drawCircle(d1x, d1y, 6f * density, textBoxBgPaint); canvas.drawCircle(d1x, d1y, 6f * density, textBoxBorderPaint)
                canvas.drawCircle(d2x, d2y, 3.8f * density, textBoxBgPaint); canvas.drawCircle(d2x, d2y, 3.8f * density, textBoxBorderPaint)
            } else {
                val bh = 9f * density
                drawShapePath.reset()
                drawShapePath.moveTo(edgeX - bh, edgeY)
                drawShapePath.lineTo(tx, ty)
                drawShapePath.lineTo(edgeX + bh, edgeY)
                drawShapePath.close()
                canvas.drawPath(drawShapePath, textBoxBgPaint)
                canvas.drawPath(drawShapePath, textBoxBorderPaint)
            }
        }
        drawTextBox(canvas, screenW, screenH, shape, palette, a)
    }

    private fun strokeBrushPath(
        canvas: Canvas,
        sourcePath: Path,
        brush: DrawBrush,
        strokePx: Float,
        palette: VisualAccentPalette,
        revealT: Float,
        pulse: Float,
        dashEffect: DashPathEffect?,
        opacity: Float = 1f,
        dropShadow: Boolean = false
    ) {
        val op = opacity.coerceIn(0.05f, 1f)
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

        if (dropShadow && brush != DrawBrush.ERASER) {
            shadowStrokePaint.strokeCap = Paint.Cap.ROUND
            shadowStrokePaint.strokeJoin = Paint.Join.ROUND
            shadowStrokePaint.pathEffect = dashEffect
            shadowStrokePaint.strokeWidth = strokePx * 1.28f
            shadowStrokePaint.color = Color.argb((84 * op).toInt(), 0, 0, 0)
            canvas.save()
            canvas.translate(1.5f * density, 3f * density)
            canvas.drawPath(targetPath, shadowStrokePaint)
            canvas.restore()
            shadowStrokePaint.pathEffect = null
        }

        when (brush) {
            DrawBrush.MARKER -> {
                shadowStrokePaint.strokeCap = Paint.Cap.ROUND
                shadowStrokePaint.strokeJoin = Paint.Join.ROUND
                shadowStrokePaint.pathEffect = dashEffect
                shadowStrokePaint.strokeWidth = strokePx * 1.24f
                shadowStrokePaint.color = Color.argb((66 * op).toInt(), 4, 6, 10)
                canvas.save()
                canvas.translate(0f, 1.5f * density)
                canvas.drawPath(targetPath, shadowStrokePaint)
                canvas.restore()

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, (228 * op).toInt())
                canvas.drawPath(targetPath, strokePaint)

                if (strokePx >= 3.2f * density) {
                    strokePaint.strokeWidth = strokePx * 0.34f
                    strokePaint.color = withAlpha(palette.highlightArgb, (96 * op).toInt())
                    canvas.drawPath(targetPath, strokePaint)
                }
                shadowStrokePaint.pathEffect = null
                strokePaint.pathEffect = null
            }

            DrawBrush.HIGHLIGHTER -> {
                strokePaint.strokeCap = Paint.Cap.SQUARE
                strokePaint.strokeJoin = Paint.Join.MITER
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, (96 * op).toInt())
                canvas.drawPath(targetPath, strokePaint)

                strokePaint.strokeWidth = strokePx * 0.55f
                strokePaint.color = withAlpha(palette.highlightArgb, (38 * op).toInt())
                canvas.drawPath(targetPath, strokePaint)

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = null
            }

            DrawBrush.PEN -> {
                shadowStrokePaint.strokeCap = Paint.Cap.ROUND
                shadowStrokePaint.strokeJoin = Paint.Join.ROUND
                shadowStrokePaint.pathEffect = dashEffect
                shadowStrokePaint.strokeWidth = strokePx + 2.0f * density
                shadowStrokePaint.color = Color.argb((122 * op).toInt(), 6, 8, 12)
                canvas.drawPath(targetPath, shadowStrokePaint)

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, (246 * op).toInt())
                canvas.drawPath(targetPath, strokePaint)

                shadowStrokePaint.pathEffect = null
                strokePaint.pathEffect = null
            }

            DrawBrush.NEON -> {
                val blurR = (strokePx * 0.9f).coerceIn(2f * density, 18f * density)
                if (cachedBlurFilter == null || abs(cachedBlurRadius - blurR) > 0.5f) {
                    cachedBlurRadius = blurR
                    cachedBlurFilter = BlurMaskFilter(blurR, BlurMaskFilter.Blur.NORMAL)
                }
                glowPaint.strokeCap = Paint.Cap.ROUND
                glowPaint.strokeJoin = Paint.Join.ROUND
                glowPaint.pathEffect = dashEffect
                glowPaint.maskFilter = cachedBlurFilter
                glowPaint.strokeWidth = strokePx * 2.8f
                glowPaint.color = withAlpha(palette.primaryArgb, ((66 + 26 * pulse) * revealT.coerceAtLeast(0.35f) * op).toInt())
                canvas.drawPath(targetPath, glowPaint)

                glowPaint.maskFilter = null
                glowPaint.strokeWidth = strokePx * 1.75f
                glowPaint.color = withAlpha(palette.primaryArgb, ((102 + 24 * pulse) * revealT.coerceAtLeast(0.35f) * op).toInt())
                canvas.drawPath(targetPath, glowPaint)

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, (246 * op).toInt())
                canvas.drawPath(targetPath, strokePaint)

                if (strokePx >= 2.0f * density) {
                    strokePaint.strokeWidth = strokePx * 0.42f
                    strokePaint.color = withAlpha(palette.highlightArgb, (215 * op).toInt())
                    canvas.drawPath(targetPath, strokePaint)
                }

                glowPaint.pathEffect = null
                strokePaint.pathEffect = null
            }

            DrawBrush.PENCIL -> {
                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx * 0.95f
                strokePaint.color = withAlpha(palette.primaryArgb, (176 * op).toInt())
                canvas.drawPath(targetPath, strokePaint)

                shadowStrokePaint.strokeCap = Paint.Cap.ROUND
                shadowStrokePaint.pathEffect = dashEffect ?: DashPathEffect(floatArrayOf(max(2f, strokePx * 1.1f), max(1.2f, strokePx * 0.6f)), 0f)
                shadowStrokePaint.strokeWidth = strokePx * 0.78f
                shadowStrokePaint.color = withAlpha(palette.secondaryArgb, (148 * op).toInt())
                canvas.save()
                canvas.translate(0.7f * density, 0.5f * density)
                canvas.drawPath(targetPath, shadowStrokePaint)
                canvas.restore()

                shadowStrokePaint.pathEffect = null
                strokePaint.pathEffect = null
            }

            DrawBrush.AIRBRUSH -> {
                val blurR = (strokePx * 0.9f).coerceIn(4f * density, 28f * density)
                val airBlur = BlurMaskFilter(blurR, BlurMaskFilter.Blur.NORMAL)
                glowPaint.strokeCap = Paint.Cap.ROUND
                glowPaint.strokeJoin = Paint.Join.ROUND
                glowPaint.pathEffect = dashEffect
                glowPaint.maskFilter = airBlur
                glowPaint.strokeWidth = strokePx * 1.45f
                glowPaint.color = withAlpha(palette.primaryArgb, (88 * op).toInt())
                canvas.drawPath(targetPath, glowPaint)

                glowPaint.strokeWidth = strokePx * 0.76f
                glowPaint.color = withAlpha(palette.primaryArgb, (142 * op).toInt())
                canvas.drawPath(targetPath, glowPaint)
                glowPaint.maskFilter = null
                glowPaint.pathEffect = null
            }

            DrawBrush.CALLIGRAPHY -> {
                val pm = PathMeasure(targetPath, false)
                val nibHalf = strokePx * 0.58f
                val nibDx = nibHalf * 0.7071f
                val nibDy = -nibHalf * 0.7071f
                strokePaint.strokeCap = Paint.Cap.BUTT
                strokePaint.pathEffect = null
                strokePaint.strokeWidth = max(2.0f * density, strokePx * 0.26f)
                strokePaint.color = withAlpha(palette.primaryArgb, (238 * op).toInt())
                val pArr = FloatArray(2)
                var drew = false
                while (true) {
                    val len = pm.length
                    if (len > 0f) {
                        drew = true
                        val step = max(1.5f * density, strokePx * 0.18f)
                        var d = 0f
                        while (d <= len) {
                            if (pm.getPosTan(d, pArr, null)) {
                                canvas.drawLine(pArr[0] - nibDx, pArr[1] - nibDy, pArr[0] + nibDx, pArr[1] + nibDy, strokePaint)
                            }
                            d += step
                        }
                    }
                    if (!pm.nextContour()) break
                }
                if (!drew) {
                    strokePaint.strokeWidth = strokePx
                    canvas.drawPath(targetPath, strokePaint)
                }
                strokePaint.strokeCap = Paint.Cap.ROUND
            }

            DrawBrush.ERASER -> {
                // Eraser shapes act as vector removals; no visible ink drawn on screen overlay
            }
        }
    }

    private fun drawArrowheadForBrush(
        canvas: Canvas,
        headPath: Path,
        brush: DrawBrush,
        strokePx: Float,
        palette: VisualAccentPalette,
        fadeT: Float,
        pulse: Float
    ) {
        fillPaint.shader = null
        when (brush) {
            DrawBrush.HIGHLIGHTER -> {
                fillPaint.color = withAlpha(palette.primaryArgb, (116 * fadeT).toInt())
                canvas.drawPath(headPath, fillPaint)
            }
            DrawBrush.PEN -> {
                shadowStrokePaint.strokeWidth = 2.0f * density
                shadowStrokePaint.color = Color.argb((122 * fadeT).toInt(), 6, 8, 12)
                canvas.drawPath(headPath, shadowStrokePaint)
                fillPaint.color = withAlpha(palette.primaryArgb, (246 * fadeT).toInt())
                canvas.drawPath(headPath, fillPaint)
            }
            DrawBrush.MARKER, DrawBrush.PENCIL, DrawBrush.AIRBRUSH, DrawBrush.CALLIGRAPHY -> {
                fillPaint.color = Color.argb((68 * fadeT).toInt(), 4, 6, 10)
                canvas.save()
                canvas.translate(0f, 1.5f * density)
                canvas.drawPath(headPath, fillPaint)
                canvas.restore()
                fillPaint.color = withAlpha(palette.primaryArgb, (232 * fadeT).toInt())
                canvas.drawPath(headPath, fillPaint)
            }
            DrawBrush.NEON -> {
                glowPaint.pathEffect = null
                glowPaint.maskFilter = cachedBlurFilter
                glowPaint.strokeWidth = strokePx * 1.9f
                glowPaint.color = withAlpha(palette.primaryArgb, ((78 + 24 * pulse) * fadeT).toInt())
                canvas.drawPath(headPath, glowPaint)
                glowPaint.maskFilter = null

                fillPaint.color = withAlpha(palette.primaryArgb, (246 * fadeT).toInt())
                canvas.drawPath(headPath, fillPaint)
                fillPaint.color = withAlpha(palette.highlightArgb, (195 * fadeT).toInt())
                canvas.drawPath(headPath, fillPaint)
            }
            DrawBrush.ERASER -> Unit
        }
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
            chipBgPaint.color = withAlpha(0xFF080A0E.toInt(), (226 * alphaT).toInt())
            canvas.drawRoundRect(chipRect, radius, radius, chipBgPaint)
            chipBorderPaint.color = withAlpha(palette.primaryArgb, (200 * alphaT).toInt())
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

            val pR = Color.red(palette.primaryArgb)
            val pG = Color.green(palette.primaryArgb)
            val pB = Color.blue(palette.primaryArgb)
            val luma = (0.299f * pR + 0.587f * pG + 0.114f * pB) / 255f
            val isDarkInk = luma < 0.48f

            drawTextHaloPaint.textSize = drawTextPaint.textSize
            drawTextHaloPaint.strokeWidth = if (isDarkInk) 3.2f * density else 4.5f * density
            drawTextHaloPaint.color = if (isDarkInk) {
                Color.argb((220 * alphaT).toInt(), 255, 255, 255)
            } else {
                Color.argb((215 * alphaT).toInt(), 6, 8, 12)
            }
            canvas.drawText(ellipsized, drawX, baseline, drawTextHaloPaint)

            val fillInkArgb = if (isDarkInk) palette.primaryArgb else palette.highlightArgb
            drawTextPaint.color = withAlpha(fillInkArgb, (250 * alphaT).toInt())
            canvas.drawText(ellipsized, drawX, baseline, drawTextPaint)
        }
    }

    private fun isDarkColor(argb: Int): Boolean {
        val r = Color.red(argb)
        val g = Color.green(argb)
        val b = Color.blue(argb)
        val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        return luma < 0.52f
    }

    private fun drawTextBox(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        shape: DrawShape,
        palette: VisualAccentPalette,
        alphaT: Float
    ) {
        val a = alphaT.coerceIn(0f, 1f)
        if (a <= 0.01f) return

        val style = shape.boxStyle
        val marginH = 10f * density
        val topSafe = 32f * density
        val bottomSafe = 24f * density
        val maxBoxW = (screenW - marginH * 2f).coerceAtLeast(100f * density)
        val minBoxW = min(110f * density, maxBoxW)

        val widthFrac = if (shape.x2 > shape.x1) (shape.x2 - shape.x1) else 0.38f
        val boxW = (widthFrac * screenW).coerceIn(minBoxW, maxBoxW)

        val padH = if (style == TextBoxStyle.TRANSPARENT) 6f * density else 12f * density
        val padV = if (style == TextBoxStyle.TRANSPARENT) 4f * density else 10f * density
        val contentW = (boxW - padH * 2f).toInt().coerceAtLeast((48f * density).toInt())

        val alignment = when (shape.textAlign.lowercase()) {
            "center" -> Layout.Alignment.ALIGN_CENTER
            "right" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_NORMAL
        }

        val bodySp = shape.textSizeSp.coerceIn(10f, 44f)
        val bodyTypeface = when (style) {
            TextBoxStyle.TRANSPARENT, TextBoxStyle.OUTLINE -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
            else -> Typeface.create("sans-serif", Typeface.NORMAL)
        }
        textBoxBodyPaint.typeface = bodyTypeface
        textBoxBodyPaint.textSize = bodySp * density

        val headerText = shape.title.trim().take(90)
        val headerSp = (bodySp * 0.88f).coerceIn(10.5f, 26f)
        textBoxHeaderPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textBoxHeaderPaint.textSize = headerSp * density

        val hasAccentDarkInk = !shape.color.equals("theme", ignoreCase = true) &&
            !shape.color.equals("white", ignoreCase = true) &&
            isDarkColor(palette.primaryArgb)
        val accentIsDark = isDarkColor(palette.primaryArgb)

        val bodyColorArgb: Int
        val headerColorArgb: Int
        val dividerColorArgb: Int
        var useHalo = false
        var haloColorArgb = 0
        var haloStrokePx = 3.2f * density

        when (style) {
            TextBoxStyle.GLASS -> {
                bodyColorArgb = 0xFFF4F7FB.toInt()
                headerColorArgb = if (accentIsDark) theme.accentArgb else palette.highlightArgb
                dividerColorArgb = if (accentIsDark) theme.primaryArgb else palette.primaryArgb
            }
            TextBoxStyle.PAPER -> {
                bodyColorArgb = if (hasAccentDarkInk) palette.primaryArgb else 0xFF0F172A.toInt()
                headerColorArgb = if (hasAccentDarkInk) palette.primaryArgb else 0xFF1E3A8A.toInt()
                dividerColorArgb = 0xFF94A3B8.toInt()
            }
            TextBoxStyle.STICKY -> {
                bodyColorArgb = 0xFF1F2937.toInt()
                headerColorArgb = if (hasAccentDarkInk) palette.primaryArgb else 0xFF92400E.toInt()
                dividerColorArgb = 0xFFD97706.toInt()
            }
            TextBoxStyle.TRANSPARENT -> {
                useHalo = true
                if (accentIsDark) {
                    bodyColorArgb = palette.primaryArgb
                    headerColorArgb = palette.primaryArgb
                    dividerColorArgb = palette.primaryArgb
                    haloColorArgb = Color.argb((224 * a).toInt(), 255, 255, 255)
                    haloStrokePx = 3.2f * density
                } else {
                    bodyColorArgb = if (shape.color.equals("theme", ignoreCase = true)) {
                        palette.highlightArgb
                    } else {
                        palette.primaryArgb
                    }
                    headerColorArgb = palette.highlightArgb
                    dividerColorArgb = palette.primaryArgb
                    haloColorArgb = Color.argb((218 * a).toInt(), 6, 8, 12)
                    haloStrokePx = 4.2f * density
                }
            }
            TextBoxStyle.OUTLINE -> {
                useHalo = true
                if (hasAccentDarkInk) {
                    bodyColorArgb = palette.primaryArgb
                    headerColorArgb = palette.primaryArgb
                    dividerColorArgb = palette.primaryArgb
                    haloColorArgb = Color.argb((210 * a).toInt(), 255, 255, 255)
                    haloStrokePx = 2.6f * density
                } else {
                    bodyColorArgb = 0xFFF4F7FB.toInt()
                    headerColorArgb = palette.highlightArgb
                    dividerColorArgb = palette.primaryArgb
                    haloColorArgb = Color.argb((175 * a).toInt(), 6, 8, 12)
                    haloStrokePx = 2.6f * density
                }
            }
        }

        textBoxHeaderPaint.color = withAlpha(headerColorArgb, (250 * a).toInt())
        textBoxBodyPaint.color = withAlpha(bodyColorArgb, (250 * a).toInt())

        val headerLayout: StaticLayout? = if (headerText.isNotEmpty()) {
            StaticLayout.Builder.obtain(headerText, 0, headerText.length, textBoxHeaderPaint, contentW)
                .setAlignment(alignment)
                .setLineSpacing(1.5f * density, 1.08f)
                .setIncludePad(false)
                .build()
        } else {
            null
        }
        val dividerGapPx = if (headerLayout != null && shape.text.isNotBlank()) 8f * density else 0f
        val headerBlockH = (headerLayout?.height?.toFloat() ?: 0f) + dividerGapPx

        val bodyText = shape.text
        val bodyLayout: StaticLayout? = if (bodyText.isNotBlank()) {
            StaticLayout.Builder.obtain(bodyText, 0, bodyText.length, textBoxBodyPaint, contentW)
                .setAlignment(alignment)
                .setLineSpacing(2.5f * density, 1.12f)
                .setIncludePad(false)
                .build()
        } else {
            null
        }

        val explicitH = if (shape.y2 > shape.y1) (shape.y2 - shape.y1) * screenH else 0f
        val contentH = padV * 2f + headerBlockH + (bodyLayout?.height?.toFloat() ?: 0f)
        val boxH = max(explicitH, contentH)

        val left = (shape.x1 * screenW).coerceIn(marginH, (screenW - boxW - marginH).coerceAtLeast(marginH))
        val top = (shape.y1 * screenH).coerceIn(topSafe, (screenH - boxH - bottomSafe).coerceAtLeast(topSafe))
        textBoxRect.set(left, top, left + boxW, top + boxH)
        val radius = min(shape.cornerRadius * density, min(boxW, boxH) * 0.45f)

        // 1. Background + shadow + border per TextBoxStyle
        when (style) {
            TextBoxStyle.GLASS -> {
                fillPaint.color = Color.argb((92 * a).toInt(), 0, 0, 0)
                canvas.drawRoundRect(
                    textBoxRect.left - 1.5f * density,
                    textBoxRect.top + 2.5f * density,
                    textBoxRect.right + 1.5f * density,
                    textBoxRect.bottom + 5f * density,
                    radius,
                    radius,
                    fillPaint
                )
                textBoxBgPaint.color = Color.argb((0xE0 * a).toInt(), 0x08, 0x0C, 0x14)
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBgPaint)

                val borderBase = if (accentIsDark) theme.primaryArgb else palette.primaryArgb
                textBoxBorderPaint.strokeWidth = 1.25f * density
                textBoxBorderPaint.color = withAlpha(borderBase, (205 * a).toInt())
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBorderPaint)
            }

            TextBoxStyle.PAPER -> {
                fillPaint.color = Color.argb((42 * a).toInt(), 15, 23, 42)
                canvas.drawRoundRect(
                    textBoxRect.left - 1f * density,
                    textBoxRect.top + 1.5f * density,
                    textBoxRect.right + 1f * density,
                    textBoxRect.bottom + 3.5f * density,
                    radius,
                    radius,
                    fillPaint
                )
                textBoxBgPaint.color = Color.argb((0xF2 * a).toInt(), 255, 255, 255)
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBgPaint)

                textBoxBorderPaint.strokeWidth = 1.15f * density
                textBoxBorderPaint.color = Color.argb((235 * a).toInt(), 0xCB, 0xD5, 0xE1)
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBorderPaint)
            }

            TextBoxStyle.STICKY -> {
                fillPaint.color = Color.argb((64 * a).toInt(), 120, 53, 15)
                canvas.drawRoundRect(
                    textBoxRect.left - 1.5f * density,
                    textBoxRect.top + 2f * density,
                    textBoxRect.right + 1.5f * density,
                    textBoxRect.bottom + 4.5f * density,
                    radius,
                    radius,
                    fillPaint
                )
                textBoxBgPaint.color = Color.argb((0xF0 * a).toInt(), 0xFE, 0xF3, 0xC7)
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBgPaint)

                textBoxBorderPaint.strokeWidth = 1.25f * density
                textBoxBorderPaint.color = Color.argb((225 * a).toInt(), 0xF5, 0x9E, 0x0B)
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBorderPaint)
            }

            TextBoxStyle.TRANSPARENT -> {
                // Bare wrapped ink text directly on the screen/worksheet — no box fill or border
            }

            TextBoxStyle.OUTLINE -> {
                textBoxBgPaint.color = Color.argb((0x22 * a).toInt(), 0x08, 0x0C, 0x14)
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBgPaint)

                textBoxBorderPaint.strokeWidth = 1.6f * density
                textBoxBorderPaint.color = withAlpha(palette.primaryArgb, (235 * a).toInt())
                canvas.drawRoundRect(textBoxRect, radius, radius, textBoxBorderPaint)
            }
        }

        // 2. Header + subtle divider + multi-line StaticLayout body
        val textLeft = textBoxRect.left + padH
        var cursorY = textBoxRect.top + padV

        if (headerLayout != null) {
            if (useHalo) {
                textBoxHaloPaint.typeface = textBoxHeaderPaint.typeface
                textBoxHaloPaint.textSize = textBoxHeaderPaint.textSize
                textBoxHaloPaint.strokeWidth = haloStrokePx
                textBoxHaloPaint.color = haloColorArgb
                val haloHeader = StaticLayout.Builder.obtain(headerText, 0, headerText.length, textBoxHaloPaint, contentW)
                    .setAlignment(alignment)
                    .setLineSpacing(1.5f * density, 1.08f)
                    .setIncludePad(false)
                    .build()
                canvas.save()
                canvas.translate(textLeft, cursorY)
                haloHeader.draw(canvas)
                canvas.restore()
            }
            canvas.save()
            canvas.translate(textLeft, cursorY)
            headerLayout.draw(canvas)
            canvas.restore()
            cursorY += headerLayout.height

            if (bodyLayout != null) {
                if (style != TextBoxStyle.TRANSPARENT) {
                    val divY = cursorY + dividerGapPx * 0.45f
                    textBoxDividerPaint.color = withAlpha(dividerColorArgb, (88 * a).toInt())
                    canvas.drawRect(textLeft, divY, textLeft + contentW, divY + 1f * density, textBoxDividerPaint)
                }
                cursorY += dividerGapPx
            }
        }

        if (bodyLayout != null) {
            if (useHalo) {
                textBoxHaloPaint.typeface = textBoxBodyPaint.typeface
                textBoxHaloPaint.textSize = textBoxBodyPaint.textSize
                textBoxHaloPaint.strokeWidth = haloStrokePx
                textBoxHaloPaint.color = haloColorArgb
                val haloBody = StaticLayout.Builder.obtain(bodyText, 0, bodyText.length, textBoxHaloPaint, contentW)
                    .setAlignment(alignment)
                    .setLineSpacing(2.5f * density, 1.12f)
                    .setIncludePad(false)
                    .build()
                canvas.save()
                canvas.translate(textLeft, cursorY)
                haloBody.draw(canvas)
                canvas.restore()
            }
            canvas.save()
            canvas.translate(textLeft, cursorY)
            bodyLayout.draw(canvas)
            canvas.restore()
        }
    }

    private fun drawFloatingLabelChip(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        anchorRect: RectF,
        title: String,
        palette: VisualAccentPalette,
        enterT: Float
    ) {
        val labelText = title.trim().take(64)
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
        chipBgPaint.color = withAlpha(0xFF080A0E.toInt(), (224 * enterT).toInt())
        canvas.drawRoundRect(chipRect, radius, radius, chipBgPaint)
        chipBorderPaint.color = withAlpha(palette.primaryArgb, (185 * enterT).toInt())
        canvas.drawRoundRect(chipRect, radius, radius, chipBorderPaint)

        fillPaint.color = withAlpha(palette.highlightArgb, (245 * enterT).toInt())
        canvas.drawCircle(chipRect.left + 12f * density, chipRect.centerY(), 3.2f * density, fillPaint)

        val availTextW = (chipW - 28f * density).coerceAtLeast(24f * density)
        val ellipsized = TextUtils.ellipsize(labelText, titlePaint, availTextW, TextUtils.TruncateAt.END).toString()
        val baseline = chipRect.centerY() - (titlePaint.descent() + titlePaint.ascent()) * 0.5f
        canvas.drawText(ellipsized, chipRect.left + 21f * density, baseline, titlePaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv * inv * inv
    }

    companion object {
        const val STROKE_REVEAL_DURATION_MS = 320f
    }
}

/**
 * Full-screen 100% click-through transparent WebView projection window
 * (`kind == VisualOverlayKind.PROJECT && projectionMode == ProjectionMode.FULLSCREEN`).
 *
 * Hosted in `TYPE_ACCESSIBILITY_OVERLAY` with `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`
 * and strictly offline CSP so animated SVG/HTML/Canvas scene projections (such as the water
 * cycle overlaid directly onto a live photo of the sea and clouds) remain 100% touch pass-through.
 */
class JarvisFullscreenProjectionView(context: Context) : FrameLayout(context) {

    private val webView: WebView
    private var lastLoadedKey: String = ""

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false

        webView = WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_NEVER
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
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

        addView(
            webView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }

    fun updateProjection(item: VisualOverlayItem, theme: HudColorTheme) {
        val palette = VisualOverlayColors.resolvePalette(item.accentColor, theme)
        val accentHex = VisualOverlayColors.toHexRgb(palette.primaryArgb)
        val loadKey = "${item.id}|$accentHex|${item.html.hashCode()}"
        if (lastLoadedKey != loadKey) {
            lastLoadedKey = loadKey
            val doc = VisualOverlayHtmlBuilder.wrapFullscreenProjectionHtml(item.html, accentHex)
            webView.loadDataWithBaseURL(null, doc, "text/html", "UTF-8", null)
        }
    }

    fun destroyWebView() {
        runCatching {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
    }
}

/**
 * Floating Stark glass container hosting a strictly offline, transparent sandboxed Android WebView
 * for bespoke self-made HUD cards (`kind == VisualOverlayKind.PROJECT && projectionMode == ProjectionMode.CARD`).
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
    private val modelPillView: TextView
    private val modelPillBg: GradientDrawable
    private val titleTextView: TextView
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
            text = "PROJECTION"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.14f
            setTextColor(0xE6F0B44C.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        modelPillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setColor(0x2CF0B44C)
            setStroke((0.8f * density).toInt().coerceAtLeast(1), 0x80F0B44C.toInt())
        }
        modelPillView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(0xFFFFF3D6.toInt())
            background = modelPillBg
            setPadding((6f * density).toInt(), (1.5f * density).toInt(), (6f * density).toInt(), (1.5f * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (7f * density).toInt()
            }
            visibility = View.GONE
        }

        tagRow.addView(dotView)
        tagRow.addView(badgeTextView)
        tagRow.addView(modelPillView)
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

        val closeBtnSize = (30f * density).toInt()
        closeButton = TextView(context).apply {
            text = "×"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(236, 240, 246))
            contentDescription = "Dismiss projection"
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

        cardBgDrawable.setStroke(
            (1.25f * density).toInt().coerceAtLeast(1),
            Color.argb(155, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
        )
        (dotView.background as? GradientDrawable)?.setColor(palette.highlightArgb)
        badgeTextView.setTextColor(
            Color.argb(232, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
        )
        badgeTextView.text = if (stackTotal > 1) "PROJECTION  ·  $stackIndex/$stackTotal" else "PROJECTION"

        val modelBadge = VisualOverlayParser.shortModelBadge(item.modelUsed)
        if (modelBadge.isNotEmpty()) {
            modelPillView.text = modelBadge
            modelPillView.setTextColor(palette.highlightArgb)
            modelPillBg.setColor(
                Color.argb(44, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
            )
            modelPillBg.setStroke(
                (0.8f * density).toInt().coerceAtLeast(1),
                Color.argb(135, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
            )
            modelPillView.visibility = View.VISIBLE
        } else {
            modelPillView.visibility = View.GONE
        }

        dividerView.setBackgroundColor(
            Color.argb(95, Color.red(palette.primaryArgb), Color.green(palette.primaryArgb), Color.blue(palette.primaryArgb))
        )
        titleTextView.text = item.title.trim().ifBlank { "Holographic Projection" }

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

        val loadKey = "${item.id}|$accentHex|${item.html.hashCode()}"
        if (lastLoadedKey != loadKey) {
            lastLoadedKey = loadKey
            val doc = VisualOverlayHtmlBuilder.wrapCustomHtml(item.html, accentHex)
            webView.loadDataWithBaseURL(null, doc, "text/html", "UTF-8", null)
        }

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
 * Upgraded Stark Live Screen Marker Control Pill (v6.0.0 Phase 5):
 * Compact floating glass pill with Pin 📌, Undo ↩, Draw ✏️ (interactive screen whiteboard + ink cycle),
 * Window 🖼 (promote live screen + drawing into editable Image Canvas window), and Clear ×.
 */
class JarvisDrawClearChipView(
    context: Context,
    private val onClearRequested: () -> Unit,
    private val onPinToggled: () -> Unit = {},
    private val onUndoRequested: () -> Unit = {},
    private val onWhiteboardToggled: () -> Unit = {},
    private val onColorCycleRequested: () -> Unit = {},
    private val onPromoteToWindowRequested: () -> Unit = {}
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val pillBg: GradientDrawable
    private val dotView: View
    private val labelView: TextView
    private val pinBtn: TextView
    private val pinBg: GradientDrawable
    private val undoBtn: TextView
    private val drawBtn: TextView
    private val drawBg: GradientDrawable
    private val inkDotBtn: View
    private val inkDotBg: GradientDrawable
    private val windowBtn: TextView
    private val clearBtn: TextView
    private var pulseAnimator: ValueAnimator? = null

    init {
        val pad = (4f * density).toInt()
        setPadding(pad, pad, pad, pad)

        pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f * density
            setColor(0xE2080A0E.toInt())
            setStroke((1.2f * density).toInt().coerceAtLeast(1), 0xB8F0B44C.toInt())
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = 8f * density
            setPadding(
                (9f * density).toInt(),
                (4.5f * density).toInt(),
                (7f * density).toInt(),
                (4.5f * density).toInt()
            )
        }

        dotView = View(context).apply {
            val sz = (6.5f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginEnd = (6f * density).toInt()
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFF3D6.toInt())
            }
        }

        labelView = TextView(context).apply {
            text = "Marker"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(245, 247, 250))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (6f * density).toInt()
            }
        }

        pinBg = createActionBtnBg(active = false)
        pinBtn = createActionBtn("📌", "Pin drawing", pinBg) { onPinToggled() }

        undoBtn = createActionBtn("↩", "Undo last drawing", createActionBtnBg(false)) { onUndoRequested() }

        drawBg = createActionBtnBg(active = false)
        drawBtn = createActionBtn("✏️", "Toggle interactive whiteboard drawing", drawBg) { onWhiteboardToggled() }

        inkDotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFFF0B44C.toInt())
            setStroke((1.3f * density).toInt().coerceAtLeast(1), 0xFFFFFFFF.toInt())
        }
        inkDotBtn = View(context).apply {
            val sz = (18f * density).toInt()
            contentDescription = "Cycle whiteboard ink color"
            background = inkDotBg
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                marginStart = (2f * density).toInt()
                marginEnd = (4f * density).toInt()
            }
            visibility = View.GONE
            setOnClickListener { onColorCycleRequested() }
        }

        windowBtn = createActionBtn("🖼", "Promote drawing to floating Image Canvas window", createActionBtnBg(false)) {
            onPromoteToWindowRequested()
        }

        clearBtn = createActionBtn("×", "Clear all screen overlays", createActionBtnBg(false)) {
            onClearRequested()
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFFFCA5A5.toInt())
        }

        row.addView(dotView)
        row.addView(labelView)
        row.addView(pinBtn)
        row.addView(undoBtn)
        row.addView(drawBtn)
        row.addView(inkDotBtn)
        row.addView(windowBtn)
        row.addView(clearBtn)
        addView(
            row,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun createActionBtnBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 11f * density
        setColor(if (active) 0xCCF0B44C.toInt() else 0x24FFFFFF)
    }

    private fun createActionBtn(label: String, desc: String, bg: GradientDrawable, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            contentDescription = desc
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(245, 247, 250))
            background = bg
            minWidth = (24f * density).toInt()
            minHeight = (24f * density).toInt()
            setPadding((5f * density).toInt(), (2f * density).toInt(), (5f * density).toInt(), (2f * density).toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (3.5f * density).toInt()
            }
            setOnClickListener { onClick() }
        }

    fun updateWhiteboardColorDot(inkArgb: Int) {
        inkDotBg.setColor(inkArgb)
    }

    fun updateStyle(
        accentColor: String,
        theme: HudColorTheme,
        modeLabel: String = "Marker",
        modelTag: String = "",
        pinned: Boolean = false,
        canUndo: Boolean = false,
        whiteboardActive: Boolean = false,
        showDrawControls: Boolean = true,
        whiteboardInkArgb: Int = theme.primaryArgb,
        streamingStatus: String = ""
    ) {
        val palette = VisualOverlayColors.resolvePalette(accentColor, theme)
        val cleanStatus = streamingStatus.trim().lowercase()
        val isStreaming = cleanStatus.isNotEmpty()
        pillBg.setStroke(
            (1.2f * density).toInt().coerceAtLeast(1),
            Color.argb(
                if (whiteboardActive || isStreaming) 240 else 190,
                Color.red(palette.primaryArgb),
                Color.green(palette.primaryArgb),
                Color.blue(palette.primaryArgb)
            )
        )
        (dotView.background as? GradientDrawable)?.setColor(
            if (isStreaming) palette.primaryArgb else palette.highlightArgb
        )
        val statusLabel = when (cleanStatus) {
            "scanning" -> "Scanning…"
            "drawing" -> "Drawing…"
            "refining" -> "Refining…"
            else -> ""
        }
        val effectiveLabel = statusLabel.ifBlank { modeLabel }
        val cleanModel = modelTag.trim()
        labelView.text = if (cleanModel.isNotEmpty()) "$effectiveLabel · $cleanModel" else effectiveLabel
        if (isStreaming) {
            startStatusPulse()
        } else {
            stopStatusPulse()
        }

        val drawVis = if (showDrawControls) View.VISIBLE else View.GONE
        pinBtn.visibility = drawVis
        undoBtn.visibility = drawVis
        drawBtn.visibility = drawVis
        windowBtn.visibility = drawVis
        inkDotBtn.visibility = if (showDrawControls && whiteboardActive) View.VISIBLE else View.GONE
        inkDotBg.setColor(whiteboardInkArgb)

        pinBg.setColor(if (pinned) ImageCanvasEngine.withAlpha(palette.primaryArgb, 185) else 0x24FFFFFF)
        undoBtn.alpha = if (canUndo) 1f else 0.36f
        undoBtn.isEnabled = canUndo
        drawBg.setColor(if (whiteboardActive) ImageCanvasEngine.withAlpha(palette.primaryArgb, 210) else 0x24FFFFFF)
    }

    private fun startStatusPulse() {
        val animatorsOn = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
        if (!animatorsOn) {
            dotView.alpha = 1f
            return
        }
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(0.30f, 1.0f).apply {
            duration = 620L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val a = anim.animatedValue as Float
                dotView.alpha = a
                labelView.alpha = 0.72f + 0.28f * a
            }
            start()
        }
    }

    private fun stopStatusPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        dotView.alpha = 1f
        labelView.alpha = 1f
    }

    override fun onDetachedFromWindow() {
        stopStatusPulse()
        super.onDetachedFromWindow()
    }
}
