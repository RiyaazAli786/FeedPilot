package com.feedpilot.client.common

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

object GalleryImageSaver {

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    suspend fun saveImageUrlToGallery(
        context: Context,
        imageUrl: String,
        filePrefix: String = "profile"
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = imageUrl.trim()
            require(cleanUrl.isNotEmpty()) { "Profile picture URL is empty." }

            val request = Request.Builder()
                .url(cleanUrl)
                .header("User-Agent", InstagramCrypto.DEFAULT_USER_AGENT)
                .build()

            val (bytes, contentType) = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Failed to download image (HTTP ${response.code})")
                }
                val body = response.body ?: throw IOException("Empty image response")
                val data = body.bytes()
                if (data.isEmpty()) throw IOException("Downloaded image is empty")
                data to (response.header("Content-Type") ?: "")
            }

            val (mimeType, ext) = resolveMimeAndExtension(contentType, cleanUrl)
            val safePrefix = filePrefix.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "profile" }
            val fileName = "${safePrefix}_${System.currentTimeMillis()}.$ext"

            saveBytesToGallery(context, bytes, fileName, mimeType)
            fileName
        }
    }

    internal fun resolveMimeAndExtension(contentType: String, url: String): Pair<String, String> {
        val ct = contentType.lowercase()
        val path = url.substringBefore('?').lowercase()
        return when {
            ct.contains("png") || path.endsWith(".png") -> "image/png" to "png"
            ct.contains("webp") || path.endsWith(".webp") -> "image/webp" to "webp"
            else -> "image/jpeg" to "jpg"
        }
    }

    private fun saveBytesToGallery(
        context: Context,
        bytes: ByteArray,
        fileName: String,
        mimeType: String
    ) {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/FeedPilot")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Could not create gallery entry.")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IOException("Could not open gallery output stream.")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val picturesDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "FeedPilot"
            )
            if (!picturesDir.exists() && !picturesDir.mkdirs()) {
                throw IOException("Could not create Pictures/FeedPilot directory.")
            }
            val outFile = File(picturesDir, fileName)
            outFile.writeBytes(bytes)
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                @Suppress("DEPRECATION")
                put(MediaStore.Images.Media.DATA, outFile.absolutePath)
            }
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }
    }
}
