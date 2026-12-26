package com.example.myapplication.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * 手表端多模态图片预处理：EXIF 纠偏、透明通道白底扁平化、等比降采样、2 次幂采样率、JPEG base64 编码与历史旧图剥离。
 */
object ImageAttachmentProcessor {

    const val DEFAULT_MAX_EDGE_PX = 768
    const val DEFAULT_MAX_BYTES = 512 * 1024

    /** EXIF Orientation 常量对应的顺时针旋转角度与水平镜像标志（纯策略计算）。 */
    fun orientationDegreesAndFlip(exifOrientation: Int): Pair<Int, Boolean> = when (exifOrientation) {
        EXIF_FLIP_HORIZONTAL -> 0 to true
        EXIF_ROTATE_180 -> 180 to false
        EXIF_FLIP_VERTICAL -> 180 to true
        EXIF_TRANSPOSE -> 90 to true
        EXIF_ROTATE_90 -> 90 to false
        EXIF_TRANSVERSE -> 270 to true
        EXIF_ROTATE_270 -> 270 to false
        else -> 0 to false
    }

    private const val EXIF_FLIP_HORIZONTAL = 2
    private const val EXIF_ROTATE_180 = 3
    private const val EXIF_FLIP_VERTICAL = 4
    private const val EXIF_TRANSPOSE = 5
    private const val EXIF_ROTATE_90 = 6
    private const val EXIF_TRANSVERSE = 7
    private const val EXIF_ROTATE_270 = 8

    /** 含透明通道的图片导出为无 Alpha 的格式（如 JPEG）时需白底扁平化，避免透明变黑。 */
    fun needsAlphaWhiteFlatten(hasAlpha: Boolean, targetMimeType: String = "image/jpeg"): Boolean {
        if (!hasAlpha) return false
        val normalized = targetMimeType.trim().lowercase()
        return normalized == "image/jpeg" || normalized == "image/jpg"
    }

    /** 规范化 Vision detail 字段（low / high / auto）。 */
    fun imageDetailValue(detail: String): String = when (detail.trim().lowercase()) {
        "low" -> "low"
        "high" -> "high"
        else -> "auto"
    }

    fun computeTargetDimensions(
        srcWidth: Int,
        srcHeight: Int,
        maxEdgePx: Int = DEFAULT_MAX_EDGE_PX
    ): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0 || maxEdgePx <= 0) return 0 to 0
        val longest = maxOf(srcWidth, srcHeight)
        if (longest <= maxEdgePx) return srcWidth to srcHeight
        val scale = maxEdgePx.toFloat() / longest.toFloat()
        val w = (srcWidth * scale).toInt().coerceAtLeast(1)
        val h = (srcHeight * scale).toInt().coerceAtLeast(1)
        return w to h
    }

    /**
     * 计算 2 的幂次 BitmapFactory.inSampleSize。
     * 以 1.5x 目标边长为降采样阈值（例如 1535px -> 768px 直接按 2x 采样），避免略小于 2x 的图片按原图全尺寸解码造成内存峰值。
     */
    fun calculateInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxEdgePx: Int = DEFAULT_MAX_EDGE_PX
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxEdgePx <= 0) return 1
        val longest = maxOf(srcWidth, srcHeight).toLong()
        val threshold = maxEdgePx.toLong() * 3L
        var inSampleSize = 1L
        while (inSampleSize < (1L shl 30) && (longest * 2L) / inSampleSize >= threshold) {
            inSampleSize *= 2L
        }
        return inSampleSize.toInt()
    }

    /** 将 JPEG 字节编码为 data:image/jpeg;base64,...；空字节或超字节上限时返回 null。 */
    fun encodeJpegDataUrl(
        bytes: ByteArray,
        mimeType: String = "image/jpeg",
        maxBytes: Int = DEFAULT_MAX_BYTES
    ): String? {
        if (bytes.isEmpty() || maxBytes <= 0 || bytes.size > maxBytes) return null
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "data:$mimeType;base64,$encoded"
    }

    /**
     * 只保留最后一条附带图片的用户消息，更早历史剥离 imageDataUrls；
     * 若 [visionEnabled] 为假则剥离全部图片。
     */
    fun stripOlderHistoryImages(
        messages: List<ChatMessage>,
        visionEnabled: Boolean
    ): List<ChatMessage> {
        if (!visionEnabled) return messages.map { it.withoutImages() }
        val lastImageUserIdx = messages.indexOfLast {
            it.role == AgentRole.USER && it.imageDataUrls.isNotEmpty()
        }
        if (lastImageUserIdx < 0) return messages
        return messages.mapIndexed { idx, msg ->
            if (idx != lastImageUserIdx) msg.withoutImages() else msg
        }
    }

    /** 从 ContentResolver 异步读取图片、降采样缩放并压缩到字节预算内。 */
    suspend fun loadAndCompress(
        context: Context,
        uri: Uri,
        maxEdgePx: Int = DEFAULT_MAX_EDGE_PX,
        maxBytes: Int = DEFAULT_MAX_BYTES
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } ?: throw IllegalStateException("无法打开所选图片")

            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) throw IllegalStateException("无效的图片尺寸")

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(srcW, srcH, maxEdgePx)
            }
            val sampled = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: throw IllegalStateException("无法解码所选图片")

            val exifOrientation = runCatching {
                resolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                }
            }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

            val (targetW, targetH) = computeTargetDimensions(sampled.width, sampled.height, maxEdgePx)
            val scaled = if (targetW in 1 until sampled.width || targetH in 1 until sampled.height) {
                Bitmap.createScaledBitmap(sampled, targetW.coerceAtLeast(1), targetH.coerceAtLeast(1), true).also {
                    if (it !== sampled) sampled.recycle()
                }
            } else {
                sampled
            }

            val (degrees, flipX) = orientationDegreesAndFlip(exifOrientation)
            val oriented = if (degrees != 0 || flipX) {
                val matrix = Matrix().apply {
                    if (flipX) postScale(-1f, 1f)
                    if (degrees != 0) postRotate(degrees.toFloat())
                }
                Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, matrix, true).also {
                    if (it !== scaled && !scaled.isRecycled) scaled.recycle()
                }
            } else {
                scaled
            }

            val outputBitmap = if (needsAlphaWhiteFlatten(oriented.hasAlpha(), "image/jpeg")) {
                Bitmap.createBitmap(oriented.width, oriented.height, Bitmap.Config.ARGB_8888).also { flat ->
                    val canvas = Canvas(flat)
                    canvas.drawColor(Color.WHITE)
                    canvas.drawBitmap(oriented, 0f, 0f, null)
                    if (!oriented.isRecycled) oriented.recycle()
                }
            } else {
                oriented
            }

            try {
                var quality = 85
                var compressed: ByteArray
                do {
                    val out = ByteArrayOutputStream()
                    outputBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    compressed = out.toByteArray()
                    quality -= 15
                } while (compressed.size > maxBytes && quality >= 25)

                encodeJpegDataUrl(compressed, "image/jpeg", maxBytes)
                    ?: throw IllegalStateException("图片压缩后仍超出传输上限")
            } finally {
                if (!outputBitmap.isRecycled) outputBitmap.recycle()
            }
        }
    }
}
