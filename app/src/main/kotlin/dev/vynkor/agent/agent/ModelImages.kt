package dev.vynkor.agent.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Attached pictures as the host's `ai` plugin takes them. A whole request has
 * to fit into one 1 MiB frame, so they are made smaller first.
 */
internal object ModelImages {
    private const val MAX_IMAGES = 8
    private const val MAX_SIDE = 1280
    private const val MIN_SIDE = 320
    private const val BUDGET_BYTES = 450_000

    /** `content` of a message: [text] and the pictures among [files]; null when none can be read. */
    fun content(context: Context, chatId: String, text: String, files: List<Attachment>): JSONArray? {
        val pictures = files.filter { it.isImage }.take(MAX_IMAGES)
        val encoded = pictures.mapNotNull { encode(AttachmentStore.fileFor(context, chatId, it), BUDGET_BYTES / pictures.size) }
        if (encoded.isEmpty()) return null
        return JSONArray().put(JSONObject().put("type", "text").put("text", text)).apply {
            encoded.forEach {
                put(
                    JSONObject().put("type", "image").put("mime_type", "image/jpeg")
                        .put("data_base64", Base64.encodeToString(it, Base64.NO_WRAP)),
                )
            }
        }
    }

    internal fun encode(file: File, maxBytes: Int): ByteArray? {
        var side = MAX_SIDE
        while (side >= MIN_SIDE) {
            val bitmap = runCatching { decode(file, side) }.getOrNull() ?: return null
            for (quality in intArrayOf(85, 70, 50)) {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (out.size() <= maxBytes) return out.toByteArray()
            }
            side = side * 2 / 3
        }
        return null
    }

    private fun decode(file: File, side: Int): Bitmap? {
        // ImageDecoder also turns the picture the way the camera was held
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val largest = maxOf(info.size.width, info.size.height)
                if (largest > side) {
                    decoder.setTargetSize(
                        maxOf(1, info.size.width * side / largest),
                        maxOf(1, info.size.height * side / largest),
                    )
                }
            }
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > side) options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(file.path, options)
    }
}
