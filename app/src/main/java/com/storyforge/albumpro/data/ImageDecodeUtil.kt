package com.storyforge.albumpro.data

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 统一用 ImageDecoder 解码，自动应用 EXIF 方向并限制解码尺寸，避免大图 OOM。 */
object ImageDecodeUtil {
    fun decodeScaled(file: File, maxLongSide: Int): Bitmap? {
        val source = ImageDecoder.createSource(file)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setOnPartialImageListener { false }
            val w = info.size.width
            val h = info.size.height
            if (w > 0 && h > 0) {
                val scale = min(1f, maxLongSide.toFloat() / max(w, h).toFloat())
                if (scale < 1f) {
                    decoder.setTargetSize(max(1, (w * scale).roundToInt()), max(1, (h * scale).roundToInt()))
                }
            }
        }
    }
}
