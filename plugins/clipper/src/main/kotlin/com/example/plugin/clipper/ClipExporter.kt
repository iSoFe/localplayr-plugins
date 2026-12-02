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

/** Where the clip was saved and, if something had to be given up to make it work, a short note about it. */
data class ExportOutcome(val path: String, val note: String?)

/**
 * Cuts a clip out of its video into a new file in Movies/<folder> WITHOUT re-encoding (fast, no quality loss).
 * Because nothing is re-encoded, the cut starts at the nearest key frame at or before the clip's start,
 * which can be a few seconds earlier.
 *
 * It tries several ways before giving up: MP4 first (or WebM first for VP8/VP9 videos), then the other
 * container, then MP4 without audio. Every failure is kept so the final error says exactly what went wrong.
 *
 * The cut is written to a temporary file in the app's cache first (fast local storage) and then copied into
 * the gallery in one pass.
 */
object ClipExporter {
    private enum class Container(val format: Int, val extension: String, val mime: String, val label: String) {
        MP4(MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, "mp4", "video/mp4", "MP4"),
        WEBM(MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, "webm", "video/webm", "WebM")
    }

    private class Attempt(val container: Container, val includeAudio: Boolean)

    private class CutReport(val skipped: List<String>)

    /** [onProgress] receives 0f..1f from a background thread. */
    suspend fun export(
        context: Context,
        clip: Clip,
        folder: String = "Clipper",
        onProgress: (Float) -> Unit = {}
    ): Result<ExportOutcome> = withContext(Dispatchers.IO) {
        runCatching { exportInternal(context, clip, folder, onProgress) }
    }

    private fun exportInternal(context: Context, clip: Clip, folder: String, onProgress: (Float) -> Unit): ExportOutcome {
        val resolver = context.contentResolver
        val safeFolder = folder.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").trim().ifBlank { "Clipper" }
        val safeName = clip.name.replace(Regex("[^\\p{L}\\p{N} _.-]"), "_").trim().ifBlank { "clip" }
        if (clip.endMs <= clip.startMs) error("The clip is empty (the end is not after the start).")
        if (context.cacheDir.usableSpace < 64L * 1024 * 1024) {
            error("Not enough free storage space (at least 64 MB is needed).")
        }
        val source = Uri.parse(clip.videoUri)
        val mimes = readTrackMimes(context, source)
        val vpVideo = mimes.any { it == "video/x-vnd.on2.vp9" || it == "video/x-vnd.on2.vp8" }
        val attempts = buildList {
            if (vpVideo) {
                add(Attempt(Container.WEBM, true))
                add(Attempt(Container.MP4, true))
            } else {
                add(Attempt(Container.MP4, true))
                add(Attempt(Container.WEBM, true))
            }
            if (mimes.any { it.startsWith("audio/") }) {
                add(Attempt(Container.MP4, false))
            }
        }

        val errors = mutableListOf<String>()
        var report: CutReport? = null
        var temp: File? = null
        var used: Attempt? = null
        for (attempt in attempts) {
            val file = File(context.cacheDir, "clipper-${clip.id}.${attempt.container.extension}")
            try {
                report = cut(context, source, clip.startMs, clip.endMs, file, attempt) { p -> onProgress(p * 0.85f) }
                temp = file
                used = attempt
                break
            } catch (t: Throwable) {
                file.delete()
                errors += "${attempt.container.label}${if (attempt.includeAudio) "" else " (no audio)"}: " +
                    "${t.javaClass.simpleName}: ${t.message ?: "no details"}"
            }
        }
        if (report == null || temp == null || used == null) {
            error("Source tracks: ${mimes.joinToString().ifBlank { "unknown" }}\n" + errors.joinToString("\n"))
        }
        val cutReport: CutReport = report
        val tempFile: File = temp
        val chosen: Attempt = used

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$safeName.${chosen.container.extension}")
            put(MediaStore.Video.Media.MIME_TYPE, chosen.container.mime)
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$safeFolder")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val target = resolver.insert(collection, values) ?: run {
            tempFile.delete()
            error("Could not create the output file in the gallery.")
        }
        try {
            val total = tempFile.length().coerceAtLeast(1L)
            var copied = 0L
            resolver.openOutputStream(target)?.use { out ->
                tempFile.inputStream().use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        onProgress(0.85f + 0.15f * (copied.toFloat() / total))
                    }
                }
            } ?: error("Could not open the output file.")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(target, values, null, null)
        } catch (t: Throwable) {
            resolver.delete(target, null, null)
            throw t
        } finally {
            tempFile.delete()
        }
        onProgress(1f)

        val droppedAudio = mimes.any { it.startsWith("audio/") } && (!chosen.includeAudio || cutReport.skipped.any { it.startsWith("audio/") })
        val note = if (droppedAudio) {
            tr(
                "The audio format can't be stored in the new file, so it was saved without sound.",
                "صيغة الصوت لا تُحفظ في الملف الجديد، لذلك حُفظ المقطع بدون صوت."
            )
        } else {
            null
        }
        return ExportOutcome("Movies/$safeFolder/$safeName.${chosen.container.extension}", note)
    }

    private fun readTrackMimes(context: Context, source: Uri): List<String> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, source, null)
            (0 until extractor.trackCount).mapNotNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }
        } catch (t: Throwable) {
            throw IllegalStateException("Could not open the video for cutting: ${t.message}", t)
        } finally {
            extractor.release()
        }
    }

    private fun cut(
        context: Context,
        source: Uri,
        startMs: Long,
        endMs: Long,
        out: File,
        attempt: Attempt,
        onProgress: (Float) -> Unit
    ): CutReport {
        out.delete()
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            extractor.setDataSource(context, source, null)
            val m = MediaMuxer(out.absolutePath, attempt.container.format)
            muxer = m

            val trackMap = HashMap<Int, Int>()
            val videoTracks = HashSet<Int>()
            val skipped = mutableListOf<String>()
            var bufferSize = 4 * 1024 * 1024
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                val isVideo = mime.startsWith("video/")
                val isAudio = mime.startsWith("audio/")
                if (!isVideo && !isAudio) continue
                if (isAudio && !attempt.includeAudio) {
                    skipped += mime
                    continue
                }
                val index = try {
                    m.addTrack(format)
                } catch (e: Exception) {
                    skipped += mime // this container cannot hold that track
                    continue
                }
                extractor.selectTrack(i)
                trackMap[i] = index
                if (isVideo) videoTracks += i
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    bufferSize = maxOf(bufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                }
            }
            if (videoTracks.isEmpty()) {
                error("This video format can't be copied into ${attempt.container.label} (${skipped.joinToString().ifBlank { "no video track" }}).")
            }

            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, source)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()?.let { m.setOrientationHint(it) }
            } catch (e: Throwable) {
                // The rotation is a nicety; carry on without it.
            } finally {
                retriever.release()
            }

            val startUs = startMs * 1000L
            val endUs = endMs * 1000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            m.start()
            started = true

            var buffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()
            var baseUs = -1L
            var wroteAny = false
            var lastPercent = -1
            val spanUs = (endUs - startUs).coerceAtLeast(1L).toFloat()
            while (true) {
                buffer.clear()
                val size = try {
                    extractor.readSampleData(buffer, 0)
                } catch (e: IllegalArgumentException) {
                    // A frame bigger than the buffer: enlarge it and read the same frame again.
                    if (buffer.capacity() >= 64 * 1024 * 1024) throw e
                    buffer = ByteBuffer.allocate(buffer.capacity() * 2)
                    continue
                }
                if (size < 0) break
                val timeUs = extractor.sampleTime
                if (timeUs < 0 || timeUs > endUs) break
                val trackIndex = extractor.sampleTrackIndex
                val muxTrack = trackMap[trackIndex]
                val isKey = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                if (muxTrack != null) {
                    if (baseUs < 0 && trackIndex in videoTracks && isKey) baseUs = timeUs
                    // Nothing is written before the first video key frame (it defines time zero).
                    if (baseUs >= 0 && timeUs >= baseUs) {
                        val flags = if (isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        info.set(0, size, timeUs - baseUs, flags)
                        m.writeSampleData(muxTrack, buffer, info)
                        wroteAny = true
                    }
                }
                val percent = (((timeUs - startUs) / spanUs) * 100f).toInt().coerceIn(0, 100)
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(percent / 100f)
                }
                if (!extractor.advance()) break
            }
            if (!wroteAny) error("Nothing could be cut: the selected range has no video frames.")
            m.stop()
            started = false
            return CutReport(skipped)
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            extractor.release()
        }
    }
}
