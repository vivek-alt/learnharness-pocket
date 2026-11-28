package ai.learnharness.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/**
 * Android decode: strip an optional `data:` prefix, base64-decode, decode with
 * BitmapFactory. Oversized images are downsampled to a sane preview width so a
 * 12 MP photo does not allocate 48 MB in the transcript.
 */
actual fun decodeBase64Image(data: String, mimeType: String?): ImageBitmap? {
    return runCatching {
        val payload = if (data.startsWith("data:")) data.substringAfter("base64,") else data
        val bytes = Base64.decode(payload, Base64.DEFAULT)
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / sample > 2048) sample *= 2

        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }.getOrNull()
}
