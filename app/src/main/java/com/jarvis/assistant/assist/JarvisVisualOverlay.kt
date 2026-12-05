package com.jarvis.assistant.assist

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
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
    NEON("neon", 4.5f);

    companion object {
        fun fromWire(raw: String?, fallback: DrawBrush = MARKER): DrawBrush {
            val clean = raw?.trim()?.lowercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
            if (clean.isEmpty()) return fallback
            return entries.firstOrNull { it.wireName == clean || it.name.equals(clean, ignoreCase = true) }
                ?: when (clean) {
                    "felt", "felt_tip", "sharpie", "broad", "bold" -> MARKER
                    "highlight", "chisel", "chisel_tip", "translucent", "textmarker" -> HIGHLIGHTER
                    "ink", "fine", "fineliner", "stylus", "pencil", "thin" -> PEN
                    "laser", "glow", "holo", "hologram", "stark" -> NEON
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
    val editable: Boolean = true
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
    val durationSec: Float = 30f,
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long = 0L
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

    const val MAX_DRAW_SHAPES = 48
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
        for (obj in shapeObjects) {
            if (out.size >= MAX_DRAW_SHAPES) break
            val autoDelay = (out.size * DEFAULT_STAGGER_DELAY_MS).coerceAtMost(MAX_AUTO_STAGGER_MS)
            parseSingleDrawShape(obj, defaultBrush, autoDelay)?.let { out.add(it) }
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

    private fun parseSingleDrawShape(
        obj: JSONObject,
        defaultBrush: DrawBrush,
        defaultDelayMs: Long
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
            "freehand", "polyline", "stroke", "pen", "scribble", "curve", "polygon", "marker" -> "freehand"
            "path" -> if (pts.isNotEmpty() || explicitSvgPath.isBlank()) "freehand" else "svg_path"
            "line", "segment", "underline", "strike", "strikethrough", "highlighter" -> "line"
            "arrow", "pointer", "vector" -> "arrow"
            "rect", "box", "rectangle", "frame", "highlight", "square" -> "rect"
            "circle", "ellipse", "oval", "ring", "dot" -> "circle"
            "textbox", "text_box", "note", "callout_box", "sticky", "sticky_note" -> "textbox"
            "text", "label", "caption", "badge", "callout" -> "text"
            "svg_path", "svgpath", "svg", "d" -> "svg_path"
            "" -> when {
                explicitSvgPath.isNotBlank() -> "svg_path"
                pts.size >= 2 -> "freehand"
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

        val brushStr = if (canonicalType == "textbox") {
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
        val smooth = obj.optBoolean("smooth", true)
        val closed = obj.optBoolean("closed", rawType == "polygon")
        val fill = obj.optBoolean("fill", false)
        val dashed = obj.optBoolean("dashed", false)
        val badge = obj.optBoolean("badge", true)
        val defaultTextSizeSp = if (canonicalType == "textbox") 15.0 else 16.0
        val textSizeSp = (optNum("text_size_sp", "textSizeSp", "text_size", "font_size", "size") ?: defaultTextSizeSp)
            .toFloat().coerceIn(10f, 44f)
        val defaultCornerRadius = if (canonicalType == "textbox") 10.0 else 12.0
        val cornerRadius = (optNum("corner_radius", "cornerRadius", "radius_dp") ?: defaultCornerRadius)
            .toFloat().coerceIn(0f, 64f)
        val rawCurve = optNum("curve", "bend") ?: 0.0
        val curve = (if (abs(rawCurve) > 1.5) rawCurve / 1000.0 else rawCurve).toFloat().coerceIn(-0.8f, 0.8f)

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
                    brush = inferredBrush,
                    delayMs = delayMs,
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
                    brush = inferredBrush,
                    delayMs = delayMs,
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
                    brush = inferredBrush,
                    delayMs = delayMs,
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
                    brush = inferredBrush,
                    delayMs = delayMs,
                    fill = fill,
                    dashed = dashed,
                    target = target
                )
            }

            "textbox" -> {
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
                DrawShape(
                    type = "textbox",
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
                    editable = editable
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
                    brush = inferredBrush,
                    delayMs = delayMs,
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
                    brush = inferredBrush,
                    delayMs = delayMs,
                    fill = fill,
                    dashed = dashed,
                    target = target
                )
            }

            else -> null
        }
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

    private val expiryJobs = mutableMapOf<String, Job>()

    @Volatile
    private var hostContext: Context? = null
    private var windowManager: WindowManager? = null
    private var renderJob: Job? = null

    private var annotationView: JarvisAnnotationCanvasView? = null
    private var annotationAttached = false

    private var fullscreenProjectionView: JarvisFullscreenProjectionView? = null
    private var fullscreenProjectionAttached = false

    private var customCardView: JarvisCustomWebCardView? = null
    private var customCardAttached = false
    private var lastCustomCardPosition: String = ""

    private var drawClearChipView: JarvisDrawClearChipView? = null
    private var drawClearChipAttached = false
    private var lastClearChipPosition: String = ""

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
            val baseList = if (replace) {
                expiryJobs.values.forEach { it.cancel() }
                expiryJobs.clear()
                mutableListOf()
            } else {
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
                val isDraw = item.kind == VisualOverlayKind.DRAW
                if (isDraw) expiryJobs.remove(item.id)?.cancel()
                isDraw
            }
            val removed = before.size - after.size
            if (removed > 0) {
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
            val after = before.filter { item ->
                val expired = item.expiresAtMs in 1..nowMs
                if (expired) expiryJobs.remove(item.id)?.cancel()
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

        val drawItems = items.filter { it.kind == VisualOverlayKind.DRAW && it.shapes.isNotEmpty() }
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

        // 2. Full-screen 100% click-through marker/highlighter/pen/neon canvas (layers cleanly over projections)
        if (drawItems.isNotEmpty()) {
            val view = ensureAnnotationAttached(ctx, wm)
            if (view != null) {
                val totalShapes = drawItems.sumOf { it.shapes.size }
                Log.i(
                    TAG,
                    "Showing JarvisAnnotationCanvasView layers=${drawItems.size} totalShapes=$totalShapes latestId=${drawItems.last().id}"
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

        // 4. Compact floating 1-tap "Clear ×" pill whenever any DRAW or FULLSCREEN projection is active
        if (drawItems.isNotEmpty() || topFullscreen != null) {
            val chipPos = if (topCard != null && topCard.position == "top_right") "top_left" else "top_right"
            val chip = ensureDrawClearChipAttached(ctx, wm, chipPos)
            if (chip != null) {
                if (drawClearChipAttached && lastClearChipPosition != chipPos) {
                    lastClearChipPosition = chipPos
                    runCatching {
                        wm.updateViewLayout(chip, buildCardLayoutParams(ctx, wm, chipPos, "JarvisDrawClearChip"))
                    }
                }
                val latestPassThrough = (fullscreenProjections + drawItems).maxByOrNull { it.createdAtMs }
                val allTextBoxes = drawItems.isNotEmpty() &&
                    drawItems.all { item -> item.shapes.all { it.type == "textbox" } }
                val modePrefix = when {
                    topFullscreen != null && drawItems.isNotEmpty() -> "Projection"
                    topFullscreen != null -> "Projection"
                    allTextBoxes -> "Text Box"
                    else -> "Marker"
                }
                val modelTag = VisualOverlayParser.shortModelBadge(latestPassThrough?.modelUsed.orEmpty())
                chip.updateStyle(
                    accentColor = latestPassThrough?.accentColor ?: "theme",
                    theme = theme,
                    modeLabel = modePrefix,
                    modelTag = modelTag
                )
            }
        } else {
            detachDrawClearChipWindow()
        }
    }

    private fun ensureAnnotationAttached(ctx: Context, wm: WindowManager): JarvisAnnotationCanvasView? {
        val existing = annotationView
        if (existing != null && annotationAttached) return existing
        val view = existing ?: JarvisAnnotationCanvasView(ctx).also { annotationView = it }
        val params = buildFullscreenPassthroughLayoutParams("JarvisVisualMarkerLayer")
        return runCatching {
            wm.addView(view, params)
            annotationAttached = true
            Log.i(TAG, "Attached JarvisAnnotationCanvasView window")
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
            onClearRequested = { clearAll() }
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
            title = windowTitle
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
        const val MIN_DURATION_SEC = 0f
        const val MAX_DURATION_SEC = 180f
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
        if (w <= 0f || h <= 0f || annotations.isEmpty()) return

        val nowUptime = SystemClock.uptimeMillis()
        val animateReveal = isSystemAnimationEnabled()
        var needsNextFrame = false
        for (item in annotations) {
            if (item.kind != VisualOverlayKind.DRAW || item.shapes.isEmpty()) continue
            val itemStartUptime = itemEntranceUptime[item.id] ?: nowUptime
            val drawElapsedMs = (nowUptime - itemStartUptime).coerceAtLeast(0L)
            val palette = VisualOverlayColors.resolvePalette(item.accentColor, theme)
            if (drawVectorShapes(canvas, w, h, item, palette, drawElapsedMs, animateReveal)) {
                needsNextFrame = true
            }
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
        drawElapsedMs: Long,
        animateReveal: Boolean
    ): Boolean {
        val pulse = 0.5f + 0.5f * sin(elapsedSec * 4.5f)
        var stillRevealing = false

        for (shape in item.shapes) {
            val revealT: Float
            val fadeT: Float
            if (!animateReveal) {
                revealT = 1f
                fadeT = 1f
            } else {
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
                    drawShapePath.moveTo(pts[0].first * w, pts[0].second * h)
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
                        val fillAlpha = if (shape.brush == DrawBrush.HIGHLIGHTER) 54 else 38
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (fillAlpha * revealT).toInt())
                        canvas.drawPath(drawShapePath, fillPaint)
                    }
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        drawShapePath.computeBounds(drawBoundsRect, true)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, fadeT)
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
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        val mx = (sx + ex) * 0.5f
                        val my = (sy + ey) * 0.5f
                        drawBoundsRect.set(mx - 4f, my - 4f, mx + 4f, my + 4f)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, fadeT)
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
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (revealT > 0.14f) {
                        pathMeasure.setPath(drawShapePath, false)
                        val len = pathMeasure.length
                        if (len > 2f && pathMeasure.getPosTan((len * revealT).coerceIn(0f, len), tipPos, tipTan)) {
                            val tipX = tipPos[0]
                            val tipY = tipPos[1]
                            val angle = atan2(tipTan[1].toDouble(), tipTan[0].toDouble())
                            val headLen = max(13f * density, strokePx * 2.8f).coerceAtMost(38f * density)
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

                            drawArrowheadForBrush(canvas, arrowHeadPath, shape.brush, strokePx, shapePalette, fadeT, pulse)
                        }
                    }

                    if (shape.label.isNotBlank()) {
                        val lx = if (abs(shape.curve) > 0.001f) (mx + ctrlX) * 0.5f else mx
                        val ly = if (abs(shape.curve) > 0.001f) (my + ctrlY) * 0.5f else my
                        drawBoundsRect.set(lx - 4f, ly - 4f, lx + 4f, ly + 4f)
                        drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, fadeT)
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
                    if (shape.fill || shape.brush == DrawBrush.HIGHLIGHTER) {
                        val fillAlpha = if (shape.brush == DrawBrush.HIGHLIGHTER) 88 else 38
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (fillAlpha * revealT).toInt())
                        canvas.drawRoundRect(boxRect, cr, cr, fillPaint)
                    }
                    if (shape.brush != DrawBrush.HIGHLIGHTER || !shape.fill) {
                        strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect)
                    }

                    if (shape.label.isNotBlank()) {
                        drawFloatingLabelChip(canvas, w, h, boxRect, shape.label, shapePalette, fadeT)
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
                        val fillAlpha = if (shape.brush == DrawBrush.HIGHLIGHTER) 62 else 34
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (fillAlpha * revealT).toInt())
                        canvas.drawOval(ovalRect, fillPaint)
                    }
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        drawFloatingLabelChip(canvas, w, h, ovalRect, shape.label, shapePalette, fadeT)
                    }
                }

                "svg_path" -> {
                    if (shape.svgPath.isBlank()) continue
                    drawShapePath.reset()
                    SvgPathHelper.buildAndroidPath(shape.svgPath, w, h, drawShapePath)
                    if (shape.fill) {
                        val fillAlpha = if (shape.brush == DrawBrush.HIGHLIGHTER) 62 else 38
                        fillPaint.color = withAlpha(shapePalette.primaryArgb, (fillAlpha * revealT).toInt())
                        canvas.drawPath(drawShapePath, fillPaint)
                    }
                    strokeBrushPath(canvas, drawShapePath, shape.brush, strokePx, shapePalette, revealT, pulse, dashEffect)

                    if (shape.label.isNotBlank()) {
                        drawShapePath.computeBounds(drawBoundsRect, true)
                        if (!drawBoundsRect.isEmpty) {
                            drawFloatingLabelChip(canvas, w, h, drawBoundsRect, shape.label, shapePalette, fadeT)
                        }
                    }
                }

                "text" -> {
                    val txt = shape.text.ifBlank { shape.label }.trim()
                    if (txt.isEmpty()) continue
                    drawVectorTextBadge(canvas, w, h, shape, txt, shapePalette, fadeT)
                }

                "textbox" -> {
                    if (shape.text.isBlank() && shape.title.isBlank()) continue
                    drawTextBox(canvas, w, h, shape, shapePalette, fadeT)
                }
            }
        }
        return stillRevealing
    }

    private fun strokeBrushPath(
        canvas: Canvas,
        sourcePath: Path,
        brush: DrawBrush,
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

        when (brush) {
            DrawBrush.MARKER -> {
                // Felt-tip vibrant bold marker: soft drop shadow + solid rich ink (228) + inner highlight ridge
                shadowStrokePaint.strokeCap = Paint.Cap.ROUND
                shadowStrokePaint.strokeJoin = Paint.Join.ROUND
                shadowStrokePaint.pathEffect = dashEffect
                shadowStrokePaint.strokeWidth = strokePx * 1.24f
                shadowStrokePaint.color = Color.argb(66, 4, 6, 10)
                canvas.save()
                canvas.translate(0f, 1.5f * density)
                canvas.drawPath(targetPath, shadowStrokePaint)
                canvas.restore()

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, 228)
                canvas.drawPath(targetPath, strokePaint)

                if (strokePx >= 3.2f * density) {
                    strokePaint.strokeWidth = strokePx * 0.34f
                    strokePaint.color = withAlpha(palette.highlightArgb, 96)
                    canvas.drawPath(targetPath, strokePaint)
                }
                shadowStrokePaint.pathEffect = null
                strokePaint.pathEffect = null
            }

            DrawBrush.HIGHLIGHTER -> {
                // Wide semi-transparent chisel-tip neon highlighter: alpha 96 keeps underlying text 100% crisp
                strokePaint.strokeCap = Paint.Cap.SQUARE
                strokePaint.strokeJoin = Paint.Join.MITER
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, 96)
                canvas.drawPath(targetPath, strokePaint)

                // Soft bright center tint for luminous highlighter ink sheen without obscuring text
                strokePaint.strokeWidth = strokePx * 0.55f
                strokePaint.color = withAlpha(palette.highlightArgb, 38)
                canvas.drawPath(targetPath, strokePaint)

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = null
            }

            DrawBrush.PEN -> {
                // Crisp precision ink: hairline dark contrast outline + sharp opaque ink (246)
                shadowStrokePaint.strokeCap = Paint.Cap.ROUND
                shadowStrokePaint.strokeJoin = Paint.Join.ROUND
                shadowStrokePaint.pathEffect = dashEffect
                shadowStrokePaint.strokeWidth = strokePx + 2.0f * density
                shadowStrokePaint.color = Color.argb(122, 6, 8, 12)
                canvas.drawPath(targetPath, shadowStrokePaint)

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, 246)
                canvas.drawPath(targetPath, strokePaint)

                shadowStrokePaint.pathEffect = null
                strokePaint.pathEffect = null
            }

            DrawBrush.NEON -> {
                // Luminous Stark holographic laser: blurred outer halo + mid glow + primary + hot core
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
                glowPaint.color = withAlpha(palette.primaryArgb, ((66 + 26 * pulse) * revealT.coerceAtLeast(0.35f)).toInt())
                canvas.drawPath(targetPath, glowPaint)

                glowPaint.maskFilter = null
                glowPaint.strokeWidth = strokePx * 1.75f
                glowPaint.color = withAlpha(palette.primaryArgb, ((102 + 24 * pulse) * revealT.coerceAtLeast(0.35f)).toInt())
                canvas.drawPath(targetPath, glowPaint)

                strokePaint.strokeCap = Paint.Cap.ROUND
                strokePaint.strokeJoin = Paint.Join.ROUND
                strokePaint.pathEffect = dashEffect
                strokePaint.strokeWidth = strokePx
                strokePaint.color = withAlpha(palette.primaryArgb, 246)
                canvas.drawPath(targetPath, strokePaint)

                if (strokePx >= 2.0f * density) {
                    strokePaint.strokeWidth = strokePx * 0.42f
                    strokePaint.color = withAlpha(palette.highlightArgb, 215)
                    canvas.drawPath(targetPath, strokePaint)
                }

                glowPaint.pathEffect = null
                strokePaint.pathEffect = null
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
            DrawBrush.MARKER -> {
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
        const val STROKE_REVEAL_DURATION_MS = 500f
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
 * Compact floating 1-tap "Marker · Clear ×" / "Projection · Clear ×" pill shown whenever
 * any click-through DRAW or FULLSCREEN projection overlay is active, with optional model badge.
 */
class JarvisDrawClearChipView(
    context: Context,
    private val onClearRequested: () -> Unit
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val pillBg: GradientDrawable
    private val dotView: View
    private val labelView: TextView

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

        labelView = TextView(context).apply {
            text = "Marker · Clear ×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.rgb(245, 247, 250))
            contentDescription = "Clear active screen overlay"
        }

        row.addView(dotView)
        row.addView(labelView)
        addView(
            row,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
    }

    fun updateStyle(
        accentColor: String,
        theme: HudColorTheme,
        modeLabel: String = "Marker",
        modelTag: String = ""
    ) {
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
        val cleanModel = modelTag.trim()
        labelView.text = if (cleanModel.isNotEmpty()) {
            "$modeLabel · $cleanModel · Clear ×"
        } else {
            "$modeLabel · Clear ×"
        }
    }
}
