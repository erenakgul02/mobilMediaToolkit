package com.erenakgul02.mobilmediatoolkit.nativemodules

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/**
 * Kare kapak önbelleği. Araç ekranı (Android Auto) kapakları internetsiz de gösterebilsin diye
 * her medya dosyası için bir JPEG saklar: YouTube kapağı, gömülü albüm resmi ya da videodan bir kare.
 */
object CarArtwork {
    const val SIZE = 512
    private const val DIR = "car_art"

    fun authority(context: Context) = "${context.packageName}.carart"

    private fun dir(context: Context) = File(context.filesDir, DIR).apply { mkdirs() }

    fun keyFor(mediaName: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(mediaName.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun fileFor(context: Context, key: String) = File(dir(context), "$key.jpg")

    fun existing(context: Context, key: String): File? =
        fileFor(context, key).takeIf { it.isFile && it.length() > 0 }

    /** content:// adresi; sürüm parametresi değişen kapakların araçta eski kalmasını önler. */
    fun uri(context: Context, key: String): Uri? {
        val file = existing(context, key) ?: return null
        return Uri.Builder().scheme("content").authority(authority(context))
            .appendPath(file.name).appendQueryParameter("v", file.lastModified().toString()).build()
    }

    @Synchronized
    fun store(context: Context, key: String, source: Bitmap): File? = runCatching {
        val square = squareCrop(source, SIZE)
        val target = fileFor(context, key)
        val temp = File(target.parentFile, "$key.tmp")
        temp.outputStream().use { square.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        if (square !== source) square.recycle()
        if (!temp.renameTo(target)) { target.delete(); temp.renameTo(target) }
        target.takeIf { it.isFile && it.length() > 0 }
    }.getOrNull()

    /** Gömülü kapak, yoksa videodan bir kare çıkarır. Ağır iş: ana iş parçacığında çağırma. */
    fun extractFromMedia(context: Context, media: File, key: String = keyFor(media.name)): File? {
        existing(context, key)?.let { return it }
        if (!media.isFile || !media.canRead()) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(media.absolutePath)
            val embedded = retriever.embeddedPicture?.let { decodeBytes(it, SIZE) }
            val frame = embedded ?: run {
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
                if (!hasVideo) return@run null
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                // Siyah açılış karesinden kaçınmak için videonun üçte birinden bir anahtar kare.
                val atUs = (durationMs / 3L).coerceAtLeast(1000L) * 1000L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE * 2, SIZE * 2)
                } else {
                    retriever.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            }
            frame?.let { bmp -> store(context, key, bmp).also { bmp.recycle() } }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun decode(file: File, maxSize: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSize) }
        BitmapFactory.decodeFile(file.absolutePath, options)?.let { scaleDown(it, maxSize) }
    }.getOrNull()

    private fun decodeBytes(bytes: ByteArray, maxSize: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSize) }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }.getOrNull()

    private fun sampleSize(width: Int, height: Int, maxSize: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= maxSize && height / (sample * 2) >= maxSize) sample *= 2
        return sample
    }

    private fun scaleDown(bitmap: Bitmap, maxSize: Int): Bitmap {
        val largest = maxOf(bitmap.width, bitmap.height)
        if (largest <= maxSize) return bitmap
        val scale = maxSize.toFloat() / largest
        val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    /** Ortadan kare kırpma: YouTube kapaklarındaki siyah şeritleri de büyük ölçüde atar. */
    fun squareCrop(source: Bitmap, size: Int): Bitmap {
        val side = minOf(source.width, source.height)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        Canvas(output).drawBitmap(source, Rect(left, top, left + side, top + side), Rect(0, 0, size, size),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return output
    }
}

/** Kapakları yalnızca okunabilir JPEG olarak araç ekranına sunar; başka hiçbir dosyaya erişim vermez. */
class CarArtProvider : ContentProvider() {
    private val namePattern = Regex("^[0-9a-f]{1,40}\\.jpg$")

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Yalnızca okuma desteklenir")
        val ctx = context ?: throw FileNotFoundException()
        val name = uri.lastPathSegment ?: throw FileNotFoundException()
        if (!namePattern.matches(name)) throw FileNotFoundException()
        val file = CarArtwork.fileFor(ctx, name.removeSuffix(".jpg"))
        if (!file.isFile) throw FileNotFoundException()
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "image/jpeg"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
