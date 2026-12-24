package com.example.engine.universal

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.min

/**
 * Generates real multi-density PNG launcher icons (mdpi..xxxhdpi) and adaptive launcher XML
 * from a user-selected image, an archive icon, or a crisp generated monogram icon.
 */
object AndroidIconGenerator {

    private val DENSITY_SIZES = listOf(
        "mipmap-mdpi" to 48,
        "mipmap-hdpi" to 72,
        "mipmap-xhdpi" to 96,
        "mipmap-xxhdpi" to 144,
        "mipmap-xxxhdpi" to 192
    )

    private val PALETTE = listOf(
        intArrayOf(Color.rgb(37, 99, 235), Color.rgb(14, 165, 233)),   // Electric Blue -> Cyan
        intArrayOf(Color.rgb(16, 185, 129), Color.rgb(5, 150, 105)),   // Emerald
        intArrayOf(Color.rgb(249, 115, 22), Color.rgb(234, 88, 12)),   // Amber Orange
        intArrayOf(Color.rgb(139, 92, 246), Color.rgb(99, 102, 241)),  // Violet Indigo
        intArrayOf(Color.rgb(236, 72, 153), Color.rgb(219, 39, 119)),  // Rose Pink
        intArrayOf(Color.rgb(20, 184, 166), Color.rgb(8, 145, 178))    // Teal
    )

    fun generateLauncherIcons(
        resDir: File,
        appName: String,
        sourceImageBytes: ByteArray? = null
    ) {
        val customBitmap = sourceImageBytes?.let { decodeSquareBitmap(it) }
        val (bgStart, bgEnd) = pickPalette(appName)
        val initials = buildInitials(appName)

        for ((folder, sizePx) in DENSITY_SIZES) {
            val dir = File(resDir, folder).apply { mkdirs() }
            val squarePng = if (customBitmap != null) {
                renderScaledPng(customBitmap, sizePx, circular = false)
            } else {
                renderMonogramPng(sizePx, initials, bgStart, bgEnd, circular = false)
            }
            val roundPng = if (customBitmap != null) {
                renderScaledPng(customBitmap, sizePx, circular = true)
            } else {
                renderMonogramPng(sizePx, initials, bgStart, bgEnd, circular = true)
            }
            FileOutputStream(File(dir, "ic_launcher.png")).use { it.write(squarePng) }
            FileOutputStream(File(dir, "ic_launcher_round.png")).use { it.write(roundPng) }
        }

        // Recycle temporary decoded bitmap if present.
        runCatching { customBitmap?.recycle() }

        // Adaptive icon XML for API 26+ (clean vector foreground fallback or solid color + PNG).
        if (customBitmap == null) {
            val anydpiDir = File(resDir, "mipmap-anydpi-v26").apply { mkdirs() }
            val drawableDir = File(resDir, "drawable").apply { mkdirs() }
            val hexBg = String.format("#%06X", 0xFFFFFF and bgStart)
            File(drawableDir, "ic_launcher_background_gen.xml").writeText(
                """<?xml version="1.0" encoding="utf-8"?>
<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
    <solid android:color="$hexBg" />
</shape>
"""
            )
            File(anydpiDir, "ic_launcher.xml").writeText(
                """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background_gen" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
"""
            )
            File(anydpiDir, "ic_launcher_round.xml").writeText(
                """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background_gen" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
"""
            )
            // Generate foreground PNG layers for adaptive icon.
            for ((folder, sizePx) in DENSITY_SIZES) {
                val dir = File(resDir, folder).apply { mkdirs() }
                val fgPng = renderForegroundMonogramPng(sizePx, initials)
                FileOutputStream(File(dir, "ic_launcher_foreground.png")).use { it.write(fgPng) }
            }
        }
    }

    private fun pickPalette(seed: String): Pair<Int, Int> {
        val idx = abs(seed.hashCode()) % PALETTE.size
        return PALETTE[idx][0] to PALETTE[idx][1]
    }

    fun buildInitials(appName: String): String {
        val words = appName.trim()
            .split(Regex("""[\s._-]+"""))
            .filter { it.isNotBlank() && it[0].isLetterOrDigit() }
        return when {
            words.isEmpty() -> "A"
            words.size == 1 -> words[0].take(2).uppercase()
            else -> "${words[0][0]}${words[1][0]}".uppercase()
        }
    }

    private fun decodeSquareBitmap(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 512 && bounds.outHeight / sample > 512) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val side = min(decoded.width, decoded.height)
        val x = (decoded.width - side) / 2
        val y = (decoded.height - side) / 2
        val cropped = Bitmap.createBitmap(decoded, x, y, side, side)
        if (cropped != decoded) decoded.recycle()
        cropped
    }.getOrNull()

    private fun renderScaledPng(source: Bitmap, sizePx: Int, circular: Boolean): ByteArray = runCatching {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val dst = Rect(0, 0, sizePx, sizePx)
        if (circular) {
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, paint)
            paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        }
        canvas.drawBitmap(source, null, dst, paint)
        val bos = ByteArrayOutputStream()
        val ok = out.compress(Bitmap.CompressFormat.PNG, 100, bos)
        out.recycle()
        if (ok && bos.size() > 0) bos.toByteArray() else createSolidPngFallback(sizePx, 0x25, 0x63, 0xEB)
    }.getOrElse {
        createSolidPngFallback(sizePx, 0x25, 0x63, 0xEB)
    }

    private fun renderMonogramPng(
        sizePx: Int,
        initials: String,
        bgStart: Int,
        bgEnd: Int,
        circular: Boolean
    ): ByteArray = runCatching {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, sizePx.toFloat(), sizePx.toFloat(), bgStart, bgEnd, Shader.TileMode.CLAMP)
        }
        if (circular) {
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, bgPaint)
        } else {
            val radius = sizePx * 0.22f
            canvas.drawRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radius, radius, bgPaint)
        }
        drawCenteredInitials(canvas, sizePx, initials, scaleFactor = 0.42f)
        val bos = ByteArrayOutputStream()
        val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()
        if (ok && bos.size() > 0) bos.toByteArray() else createSolidPngFallback(sizePx, Color.red(bgStart), Color.green(bgStart), Color.blue(bgStart))
    }.getOrElse {
        createSolidPngFallback(sizePx, Color.red(bgStart), Color.green(bgStart), Color.blue(bgStart))
    }

    private fun renderForegroundMonogramPng(sizePx: Int, initials: String): ByteArray = runCatching {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawCenteredInitials(canvas, sizePx, initials, scaleFactor = 0.30f)
        val bos = ByteArrayOutputStream()
        val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        bmp.recycle()
        if (ok && bos.size() > 0) bos.toByteArray() else createSolidPngFallback(sizePx, 0xFF, 0xFF, 0xFF)
    }.getOrElse {
        createSolidPngFallback(sizePx, 0xFF, 0xFF, 0xFF)
    }

    private fun drawCenteredInitials(canvas: Canvas, sizePx: Int, initials: String, scaleFactor: Float) {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = sizePx * scaleFactor
        }
        val fm = textPaint.fontMetrics
        val centerY = (sizePx / 2f) - ((fm.ascent + fm.descent) / 2f)
        canvas.drawText(initials, sizePx / 2f, centerY, textPaint)
    }

    /**
     * Pure-JVM fallback valid RGBA PNG generator (used only if Android Bitmap compression
     * is unavailable in a bare headless JVM test).
     */
    internal fun createSolidPngFallback(sizePx: Int, r: Int, g: Int, b: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        bos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        fun writeChunk(type: String, data: ByteArray) {
            val len = data.size
            bos.write((len ushr 24) and 0xFF)
            bos.write((len ushr 16) and 0xFF)
            bos.write((len ushr 8) and 0xFF)
            bos.write(len and 0xFF)
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            bos.write(typeBytes)
            bos.write(data)
            val crc = CRC32().apply {
                update(typeBytes)
                update(data)
            }.value
            bos.write(((crc ushr 24) and 0xFF).toInt())
            bos.write(((crc ushr 16) and 0xFF).toInt())
            bos.write(((crc ushr 8) and 0xFF).toInt())
            bos.write((crc and 0xFF).toInt())
        }

        val ihdr = ByteArray(13).apply {
            this[0] = ((sizePx ushr 24) and 0xFF).toByte()
            this[1] = ((sizePx ushr 16) and 0xFF).toByte()
            this[2] = ((sizePx ushr 8) and 0xFF).toByte()
            this[3] = (sizePx and 0xFF).toByte()
            this[4] = ((sizePx ushr 24) and 0xFF).toByte()
            this[5] = ((sizePx ushr 16) and 0xFF).toByte()
            this[6] = ((sizePx ushr 8) and 0xFF).toByte()
            this[7] = (sizePx and 0xFF).toByte()
            this[8] = 8  // bit depth
            this[9] = 6  // RGBA
            this[10] = 0
            this[11] = 0
            this[12] = 0
        }
        writeChunk("IHDR", ihdr)

        val rowLen = 1 + sizePx * 4
        val raw = ByteArray(rowLen * sizePx)
        for (y in 0 until sizePx) {
            val base = y * rowLen
            raw[base] = 0 // no filter
            for (x in 0 until sizePx) {
                val p = base + 1 + x * 4
                raw[p] = r.toByte()
                raw[p + 1] = g.toByte()
                raw[p + 2] = b.toByte()
                raw[p + 3] = 0xFF.toByte()
            }
        }
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val idatBos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            idatBos.write(buf, 0, n)
        }
        deflater.end()
        writeChunk("IDAT", idatBos.toByteArray())
        writeChunk("IEND", ByteArray(0))
        return bos.toByteArray()
    }
}
