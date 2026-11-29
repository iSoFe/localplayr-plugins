package com.example.plugin.clipper

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * Cuts a clip out of its video into a new MP4 in Movies/<folder> WITHOUT re-encoding (fast, no quality loss).
 * Because nothing is re-encoded, the cut starts at the nearest key frame at or before the clip's start,
 * which can be a few seconds earlier.
 *
 * The cut is written to a temporary file in the app's cache first (fast local storage) and then copied into
 * the gallery in one pass; writing the muxer's output straight into the gallery is much slower.
 */
object ClipExporter {
    /** [onProgress] receives 0f..1f from a background thread. */
    suspend fun export(
        context: Context,
        clip: Clip,
        folder: String = "Clipper",
        onProgress: (Float) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        val temp = File(context.cacheDir, "clipper-${clip.id}.mp4")
        runCatching {
            val resolver = context.contentResolver
            val safeFolder = folder.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").trim().ifBlank { "Clipper" }
            val safeName = clip.name.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").trim().ifBlank { "clip" }

            // 1) cut (0% .. 85%)
            cut(context, Uri.parse(clip.videoUri), clip.startMs, clip.endMs, temp) { p -> onProgress(p * 0.85f) }

            // 2) copy into the gallery (85% .. 100%)
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "$safeName.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$safeFolder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val target = resolver.insert(collection, values) ?: error("Could not create the output file")
            try {
                val total = temp.length().coerceAtLeast(1L)
                var copied = 0L
                resolver.openOutputStream(target)?.use { out ->
                    temp.inputStream().use { input ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            copied += read
                            onProgress(0.85f + 0.15f * (copied.toFloat() / total))
                        }
                    }
                } ?: error("Could not open the output file")
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(target, values, null, null)
            } catch (t: Throwable) {
                resolver.delete(target, null, null)
                throw t
            }
            onProgress(1f)
            "Movies/$safeFolder/$safeName.mp4"
        }.also { temp.delete() }
    }

    private fun cut(context: Context, source: Uri, startMs: Long, endMs: Long, out: File, onProgress: (Float) -> Unit) {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, source, null)
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            val trackMap = HashMap<Int, Int>()
            var bufferSize = 2 * 1024 * 1024
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    trackMap[i] = muxer.addTrack(format)
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        bufferSize = maxOf(bufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                }
            }
            require(trackMap.isNotEmpty()) { "The video has no audio or video track to copy." }

            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, source)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()?.let { muxer.setOrientationHint(it) }
            } finally {
                retriever.release()
            }

            val startUs = startMs * 1000L
            val endUs = endMs * 1000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()
            var baseTimeUs = -1L
            var lastPercent = -1
            val spanUs = (endUs - startUs).coerceAtLeast(1L).toFloat()
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val timeUs = extractor.sampleTime
                if (timeUs < 0 || timeUs > endUs) break
                if (baseTimeUs < 0) baseTimeUs = timeUs
                info.set(0, size, (timeUs - baseTimeUs).coerceAtLeast(0L), extractor.sampleFlags)
                val track = trackMap[extractor.sampleTrackIndex]
                if (track != null) muxer.writeSampleData(track, buffer, info)
                val percent = (((timeUs - startUs) / spanUs) * 100f).toInt().coerceIn(0, 100)
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent / 100f)
                }
                extractor.advance()
            }
        } finally {
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            extractor.release()
        }
    }
}
