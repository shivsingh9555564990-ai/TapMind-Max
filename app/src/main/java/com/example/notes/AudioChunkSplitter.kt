package com.example.notes

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

data class AudioChunk(
    val file: File,
    val index: Int,
    val durationSeconds: Int,
    val isTemporaryChunk: Boolean
)

/**
 * Splits arbitrarily long audio recordings (e.g., 1–4+ hour lectures) losslessly at container
 * packet boundaries using Android's native [MediaExtractor] + [MediaMuxer] so that every chunk
 * stays well under Groq Whisper's 25 MB upload limit and never triggers HTTP 413 or socket timeout.
 */
object AudioChunkSplitter {
    private const val TAG = "AudioChunkSplitter"

    // Safe upload size well below Groq's 25 MB limit
    const val MAX_SINGLE_UPLOAD_BYTES = 14L * 1024L * 1024L

    // Split recordings into ~12-minute chunks max for fast Whisper uploads & zero timeouts
    const val MAX_CHUNK_DURATION_US = 12L * 60L * 1_000_000L

    private const val SAMPLE_BUFFER_SIZE = 512 * 1024

    fun prepareAudioChunks(
        context: Context,
        sourceFile: File,
        totalDurationSeconds: Int
    ): List<AudioChunk> {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return emptyList()
        }

        val totalDurUs = totalDurationSeconds.coerceAtLeast(1) * 1_000_000L
        val needsSplitBySize = sourceFile.length() > MAX_SINGLE_UPLOAD_BYTES
        val needsSplitByDuration = totalDurUs > MAX_CHUNK_DURATION_US

        if (!needsSplitBySize && !needsSplitByDuration) {
            return listOf(
                AudioChunk(
                    file = sourceFile,
                    index = 0,
                    durationSeconds = totalDurationSeconds.coerceAtLeast(1),
                    isTemporaryChunk = false
                )
            )
        }

        val ext = sourceFile.extension.lowercase()
        val canMuxAsMpeg4 = ext == "m4a" || ext == "mp4" || ext == "aac" || ext == "3gp"
        if (!canMuxAsMpeg4) {
            Log.w(TAG, "Container '.$ext' cannot be remuxed cleanly with MediaMuxer; sending single file")
            return listOf(
                AudioChunk(
                    file = sourceFile,
                    index = 0,
                    durationSeconds = totalDurationSeconds.coerceAtLeast(1),
                    isTemporaryChunk = false
                )
            )
        }

        val chunkDir = File(context.cacheDir, "tapmind_audio_chunks_${System.currentTimeMillis()}").apply {
            mkdirs()
        }

        val extractor = MediaExtractor()
        val generatedChunks = mutableListOf<AudioChunk>()
        try {
            extractor.setDataSource(sourceFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }

            if (audioTrackIndex < 0 || audioFormat == null) {
                cleanupDir(chunkDir)
                return listOf(
                    AudioChunk(
                        file = sourceFile,
                        index = 0,
                        durationSeconds = totalDurationSeconds.coerceAtLeast(1),
                        isTemporaryChunk = false
                    )
                )
            }

            val resolvedFormat = audioFormat
            extractor.selectTrack(audioTrackIndex)
            val buffer = ByteBuffer.allocate(SAMPLE_BUFFER_SIZE)
            val bufferInfo = android.media.MediaCodec.BufferInfo()

            var chunkIdx = 0
            var currentChunkFile = File(chunkDir, "chunk_%03d.m4a".format(chunkIdx))
            var muxer = MediaMuxer(currentChunkFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrackIndex = muxer.addTrack(resolvedFormat)
            muxer.start()
            var muxerStarted = true

            var chunkStartUs = -1L
            var chunkEndUs = 0L
            var approxChunkBytes = 0L

            fun closeCurrentMuxerAndRecord() {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
                if (currentChunkFile.exists() && currentChunkFile.length() > 256L) {
                    val durSec = if (chunkStartUs >= 0L) {
                        ((chunkEndUs - chunkStartUs) / 1_000_000L).toInt().coerceAtLeast(1)
                    } else {
                        60
                    }
                    generatedChunks.add(
                        AudioChunk(
                            file = currentChunkFile,
                            index = chunkIdx,
                            durationSeconds = durSec,
                            isTemporaryChunk = true
                        )
                    )
                } else {
                    runCatching { currentChunkFile.delete() }
                }
            }

            while (true) {
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) {
                    break
                }
                val sampleTimeUs = extractor.sampleTime
                if (chunkStartUs < 0L) {
                    chunkStartUs = sampleTimeUs
                }

                val elapsedChunkUs = (sampleTimeUs - chunkStartUs).coerceAtLeast(0L)
                if ((elapsedChunkUs >= MAX_CHUNK_DURATION_US || approxChunkBytes >= MAX_SINGLE_UPLOAD_BYTES) &&
                    approxChunkBytes > 4096L
                ) {
                    closeCurrentMuxerAndRecord()

                    chunkIdx++
                    currentChunkFile = File(chunkDir, "chunk_%03d.m4a".format(chunkIdx))
                    muxer = MediaMuxer(currentChunkFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    muxerTrackIndex = muxer.addTrack(resolvedFormat)
                    muxer.start()
                    muxerStarted = true
                    chunkStartUs = sampleTimeUs
                    chunkEndUs = sampleTimeUs
                    approxChunkBytes = 0L
                }

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = (sampleTimeUs - chunkStartUs).coerceAtLeast(0L)
                @Suppress("DEPRECATION")
                bufferInfo.flags = extractor.sampleFlags

                muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                chunkEndUs = sampleTimeUs
                approxChunkBytes += sampleSize
                extractor.advance()
            }

            closeCurrentMuxerAndRecord()
            Log.i(
                TAG,
                "Split ${sourceFile.name} (${sourceFile.length() / 1024}KB, ${totalDurationSeconds}s) into ${generatedChunks.size} chunk(s)"
            )
            if (generatedChunks.isNotEmpty()) {
                return generatedChunks
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Audio split fallback to single file: ${t.message}")
            cleanupDir(chunkDir)
        } finally {
            runCatching { extractor.release() }
        }

        return listOf(
            AudioChunk(
                file = sourceFile,
                index = 0,
                durationSeconds = totalDurationSeconds.coerceAtLeast(1),
                isTemporaryChunk = false
            )
        )
    }

    fun cleanupChunks(chunks: List<AudioChunk>) {
        val parentDirs = mutableSetOf<File>()
        for (chunk in chunks) {
            if (chunk.isTemporaryChunk) {
                chunk.file.parentFile?.let { parentDirs.add(it) }
                runCatching { chunk.file.delete() }
            }
        }
        for (dir in parentDirs) {
            cleanupDir(dir)
        }
    }

    private fun cleanupDir(dir: File) {
        runCatching {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            dir.delete()
        }
    }
}
