package com.erenakgul02.mobilmediatoolkit.nativemodules

import android.media.MediaMetadataRetriever
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class CarMediaItem(
    val file: File,
    val title: String,
    val artist: String,
    val isVideo: Boolean,
    val durationMs: Long,
) {
    val artKey: String get() = CarArtwork.keyFor(file.name)

    fun toTrack() = PlaylistTrack(
        id = "car_${file.name}",
        title = title,
        uploader = artist,
        filePath = file.absolutePath,
        filename = file.name,
    )
}

/** Araç ekranı için indirilen dosyaları doğrudan Download/MediaToolkit klasöründen listeler. */
object CarMediaLibrary {
    private val mediaExtensions = setOf("m4a", "mp4a", "aac", "mp3", "ogg", "opus", "mp4", "m4v", "webm")
    private val videoExtensions = setOf("mp4", "m4v", "webm")
    private val hashSuffix = Regex("_[0-9a-fA-F]{6}$")
    private val cache = ConcurrentHashMap<String, Pair<Long, CarMediaItem>>()

    fun songs(): List<CarMediaItem> = all().filter { !it.isVideo }
    fun videos(): List<CarMediaItem> = all().filter { it.isVideo }

    fun all(): List<CarMediaItem> {
        val files = runCatching { SharedMediaStorage.directory().listFiles() }.getOrNull().orEmpty()
            .filter { !it.name.startsWith(".") && it.isFile && it.length() > 0 && it.extension.lowercase() in mediaExtensions }
            .sortedByDescending { it.lastModified() }
        return files.map { file ->
            val cached = cache[file.absolutePath]
            if (cached != null && cached.first == file.lastModified()) cached.second
            else describe(file).also { cache[file.absolutePath] = file.lastModified() to it }
        }
    }

    fun find(path: String): CarMediaItem? = all().firstOrNull { it.file.absolutePath == path }

    /** "Şarkı Adı_9c2227.mp3" gibi indirme adlarından okunur başlık çıkarır. */
    fun cleanTitle(file: File): String = file.nameWithoutExtension.replace(hashSuffix, "").replace('_', ' ').trim()
        .ifBlank { file.nameWithoutExtension }

    private fun describe(file: File): CarMediaItem {
        var title = cleanTitle(file)
        var artist = "Media Toolkit"
        var duration = 0L
        var isVideo = file.extension.lowercase() in videoExtensions
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)?.let { isVideo = it == "yes" }
        } catch (_: Exception) {
            // Etiketsiz dosyalar dosya adıyla listelenir.
        } finally {
            runCatching { retriever.release() }
        }
        return CarMediaItem(file, title, artist, isVideo, duration)
    }

    fun formatDuration(ms: Long): String {
        if (ms <= 0) return ""
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
