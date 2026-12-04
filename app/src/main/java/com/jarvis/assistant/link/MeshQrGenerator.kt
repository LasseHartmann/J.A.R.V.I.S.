package com.jarvis.assistant.link

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.jarvis.assistant.agent.MeshDeviceType
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Generates v5.0.0 `jarvis-mesh://v2` onboarding URIs and crisp QR code Bitmaps
 * using the already-bundled `com.google.zxing:core` library (zero new Gradle deps).
 */
object MeshQrGenerator {

    fun buildMeshQrUri(
        host: String,
        port: Int,
        token: String,
        ephemeralKeyB64: String,
        meshId: String,
        hostDeviceId: String,
        displayName: String,
        deviceType: String,
        platform: String = "android",
        vpnHost: String = "",
        mdnsHost: String = ""
    ): String {
        val params = buildList {
            add("host=${encodeParam(host.trim())}")
            if (vpnHost.trim().isNotEmpty()) {
                add("vpn=${encodeParam(vpnHost.trim())}")
            }
            add("port=$port")
            if (mdnsHost.trim().isNotEmpty()) {
                add("mdns=${encodeParam(mdnsHost.trim())}")
            }
            add("tok=${encodeParam(token.trim())}")
            add("ek=${encodeParam(ephemeralKeyB64.trim())}")
            add("mid=${encodeParam(meshId.trim())}")
            add("id=${encodeParam(hostDeviceId.trim())}")
            add("name=${encodeParam(displayName.trim().ifBlank { "Android Device" })}")
            add("type=${encodeParam(MeshDeviceType.normalizeWire(deviceType))}")
            add("plat=${encodeParam(platform.trim().lowercase().ifBlank { "android" })}")
        }
        return "jarvis-mesh://v2?${params.joinToString("&")}"
    }

    fun renderQrBitmap(
        content: String,
        sizePx: Int = 512,
        foregroundColor: Int = Color.BLACK,
        backgroundColor: Int = Color.WHITE
    ): Bitmap? {
        if (content.isBlank() || sizePx <= 0) return null
        return runCatching {
            val hints = mapOf(
                EncodeHintType.CHARACTER_SET to "UTF-8",
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 2
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val width = matrix.width
            val height = matrix.height
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val offset = y * width
                for (x in 0 until width) {
                    pixels[offset + x] = if (matrix.get(x, y)) foregroundColor else backgroundColor
                }
            }
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, width, 0, 0, width, height)
            }
        }.getOrNull()
    }

    private fun encodeParam(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
}
