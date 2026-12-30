package com.example.notes

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import com.example.agent.AgentRuntimeState
import com.example.agent.LectureMicSource
import com.example.agent.PermissionUtils
import com.example.band.TapMindBluetoothBandManager
import java.io.File

data class RecordedLectureAudio(
    val audioFile: File,
    val durationSeconds: Int,
    val micSource: LectureMicSource
)

data class LectureStartResult(
    val started: Boolean,
    val errorMessage: String = ""
)

/**
 * Continuous background Classroom / Meeting Audio Recorder with resilient OEM hardware fallbacks.
 * Tries 44.1kHz AAC -> 16kHz AAC -> 3GP AMR_NB so every real Android device records reliably
 * even if a specific codec/sample-rate or Bluetooth SCO profile is unsupported.
 */
class LectureRecorderManager(
    private val context: Context,
    private val bandManager: TapMindBluetoothBandManager
) {
    private var mediaRecorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var startedAtMs: Long = 0L
    private var activeMicSource: LectureMicSource = LectureMicSource.PHONE_MIC

    @Volatile
    var isRecording: Boolean = false
        private set

    private data class RecordingProfile(
        val label: String,
        val audioSource: Int,
        val outputFormat: Int,
        val audioEncoder: Int,
        val sampleRate: Int,
        val bitRate: Int,
        val fileExt: String
    )

    fun startRecording(micSource: LectureMicSource): Boolean {
        return startRecordingWithDiagnostics(micSource).started
    }

    fun startRecordingWithDiagnostics(micSource: LectureMicSource): LectureStartResult {
        if (isRecording) return LectureStartResult(started = true)
        if (!PermissionUtils.isMicrophonePermissionGranted(context)) {
            val msg = "Microphone permission नहीं मिली है — कृपया RECORD_AUDIO Allow करें।"
            Log.w(TAG, "Cannot start lecture recording: RECORD_AUDIO permission missing")
            return LectureStartResult(started = false, errorMessage = msg)
        }

        val dir = File(context.filesDir, "tapmind_recordings").apply { mkdirs() }
        val useBandSco = micSource == LectureMicSource.BAND_MIC &&
            bandManager.state.value.isAuthorizedBandConnected
        activeMicSource = if (useBandSco) LectureMicSource.BAND_MIC else LectureMicSource.PHONE_MIC

        if (useBandSco) {
            runCatching { bandManager.startBandScoMic() }
        } else {
            runCatching { bandManager.stopBandScoMic() }
        }

        val primarySource = if (useBandSco) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }

        val profiles = buildList {
            if (useBandSco) {
                add(
                    RecordingProfile(
                        label = "Band SCO 16kHz AAC",
                        audioSource = primarySource,
                        outputFormat = MediaRecorder.OutputFormat.MPEG_4,
                        audioEncoder = MediaRecorder.AudioEncoder.AAC,
                        sampleRate = 16_000,
                        bitRate = 32_000,
                        fileExt = "m4a"
                    )
                )
            }
            add(
                RecordingProfile(
                    label = "Phone MIC 16kHz AAC (Compact Speech)",
                    audioSource = MediaRecorder.AudioSource.MIC,
                    outputFormat = MediaRecorder.OutputFormat.MPEG_4,
                    audioEncoder = MediaRecorder.AudioEncoder.AAC,
                    sampleRate = 16_000,
                    bitRate = 24_000,
                    fileExt = "m4a"
                )
            )
            add(
                RecordingProfile(
                    label = "Phone MIC 44.1kHz AAC",
                    audioSource = MediaRecorder.AudioSource.MIC,
                    outputFormat = MediaRecorder.OutputFormat.MPEG_4,
                    audioEncoder = MediaRecorder.AudioEncoder.AAC,
                    sampleRate = 44_100,
                    bitRate = 64_000,
                    fileExt = "m4a"
                )
            )
            add(
                RecordingProfile(
                    label = "Fallback 3GP AMR",
                    audioSource = MediaRecorder.AudioSource.DEFAULT,
                    outputFormat = MediaRecorder.OutputFormat.THREE_GPP,
                    audioEncoder = MediaRecorder.AudioEncoder.AMR_NB,
                    sampleRate = 8_000,
                    bitRate = 12_200,
                    fileExt = "3gp"
                )
            )
        }

        var lastErrorMsg = "MediaRecorder start failed"
        for (profile in profiles) {
            val outFile = File(dir, "lecture_${System.currentTimeMillis()}.${profile.fileExt}")
            val recorder = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context.applicationContext)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
            }.getOrNull()

            if (recorder == null) {
                lastErrorMsg = "Could not create MediaRecorder instance"
                continue
            }

            try {
                if (profile.audioSource == MediaRecorder.AudioSource.MIC ||
                    profile.audioSource == MediaRecorder.AudioSource.DEFAULT
                ) {
                    runCatching { bandManager.stopBandScoMic() }
                }
                recorder.setAudioSource(profile.audioSource)
                recorder.setOutputFormat(profile.outputFormat)
                recorder.setAudioEncoder(profile.audioEncoder)
                if (profile.outputFormat == MediaRecorder.OutputFormat.MPEG_4) {
                    recorder.setAudioChannels(1)
                    recorder.setAudioSamplingRate(profile.sampleRate)
                    recorder.setAudioEncodingBitRate(profile.bitRate)
                }
                recorder.setOutputFile(outFile.absolutePath)
                recorder.prepare()
                recorder.start()

                mediaRecorder = recorder
                currentFile = outFile
                startedAtMs = System.currentTimeMillis()
                isRecording = true
                val resolvedSource = if (profile.audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                    LectureMicSource.BAND_MIC
                } else {
                    LectureMicSource.PHONE_MIC
                }
                activeMicSource = resolvedSource
                AgentRuntimeState.update {
                    it.copy(
                        isRecordingLecture = true,
                        lectureRecordingSeconds = 0,
                        lectureMicSource = resolvedSource
                    )
                }
                Log.i(TAG, "Lecture recording started using profile '${profile.label}' -> ${outFile.name}")
                return LectureStartResult(started = true)
            } catch (e: Throwable) {
                lastErrorMsg = "${profile.label}: ${e.message ?: e.javaClass.simpleName}"
                Log.w(TAG, "Recording profile '${profile.label}' failed: ${e.message}")
                runCatching { recorder.reset() }
                runCatching { recorder.release() }
                runCatching { outFile.delete() }
            }
        }

        runCatching { bandManager.stopBandScoMic() }
        isRecording = false
        AgentRuntimeState.update { it.copy(isRecordingLecture = false, lectureRecordingSeconds = 0) }
        return LectureStartResult(
            started = false,
            errorMessage = "माइक रिकॉर्डिंग शुरू नहीं हो सकी ($lastErrorMsg)। यदि कोई अन्य ऐप माइक उपयोग कर रहा है तो उसे बंद करके पुनः प्रयास करें।"
        )
    }

    fun getElapsedSeconds(): Int {
        if (!isRecording || startedAtMs <= 0L) return 0
        return ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceAtLeast(0)
    }

    fun stopRecording(): RecordedLectureAudio? {
        if (!isRecording) return null
        val elapsedSec = getElapsedSeconds().coerceAtLeast(1)
        val file = currentFile
        val source = activeMicSource

        runCatching { mediaRecorder?.stop() }
            .onFailure { Log.w(TAG, "MediaRecorder stop warning: ${it.message}") }
        runCatching { mediaRecorder?.reset() }
        runCatching { mediaRecorder?.release() }

        mediaRecorder = null
        currentFile = null
        isRecording = false
        bandManager.stopBandScoMic()
        AgentRuntimeState.update {
            it.copy(
                isRecordingLecture = false,
                lectureRecordingSeconds = 0
            )
        }

        if (file == null || !file.exists() || file.length() < 512L) {
            runCatching { file?.delete() }
            return null
        }
        return RecordedLectureAudio(
            audioFile = file,
            durationSeconds = elapsedSec,
            micSource = source
        )
    }

    fun cancelAndCleanup() {
        val result = stopRecording()
        runCatching { result?.audioFile?.delete() }
    }

    companion object {
        private const val TAG = "TapMindLectureRec"
    }
}
