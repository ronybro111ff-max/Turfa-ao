package com.example.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

private const val PCM_TAG = "PcmVoiceCapture"
const val VOICE_SAMPLE_RATE = 16_000
private const val FRAME_SAMPLES = 640 // 40ms @ 16kHz
private const val FRAME_BYTES = FRAME_SAMPLES * 2 // 16-bit mono
private const val PRE_ROLL_FRAMES = 9 // 360ms pre-roll keeps the first syllable intact

sealed interface PcmCaptureResult {
    data class Speech(val wavBytes: ByteArray, val avgRmsDb: Float) : PcmCaptureResult
    data object Silence : PcmCaptureResult
    data object Cancelled : PcmCaptureResult
    data class Failed(val reason: String) : PcmCaptureResult
}

/**
 * Low-latency, off-main-thread 16kHz mono PCM16 voice capture powered by AudioRecord.
 * Never blocks the UI thread, adapts continuously to room noise (fans/traffic),
 * preserves a 360ms pre-roll buffer so initial Bengali syllables are never cut off,
 * and returns a clean RIFF WAVE payload ready for Gemini multimodal transcription.
 */
class PcmVoiceCapture {

    @Volatile private var finishRequested = false
    @Volatile private var cancelRequested = false
    @Volatile private var activeToken = 0L

    fun requestFinishAndSend() {
        finishRequested = true
    }

    fun requestCancel() {
        cancelRequested = true
        finishRequested = false
        activeToken++
    }

    @SuppressLint("MissingPermission")
    suspend fun captureUtterance(
        autoStopOnSilence: Boolean,
        maxDurationMs: Long = if (autoStopOnSilence) 18_000L else 35_000L,
        silenceWaitMs: Long = 6_500L,
        endOfSpeechSilenceMs: Long = 1_250L,
        onRmsNormalized: (Float) -> Unit,
        onSpeechStarted: () -> Unit
    ): PcmCaptureResult = withContext(Dispatchers.IO) {
        val myToken = ++activeToken
        finishRequested = false
        cancelRequested = false

        val minBuf = AudioRecord.getMinBufferSize(
            VOICE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            return@withContext PcmCaptureResult.Failed("মাইক্রোফোন বাফার তৈরি করা যায়নি।")
        }
        val bufferSize = maxOf(minBuf * 2, FRAME_BYTES * 6)

        val record = openBestAudioRecord(bufferSize)
            ?: return@withContext PcmCaptureResult.Failed("মাইক্রোফোন চালু করা যায়নি — Permission Allow আছে কিনা দেখো।")

        val frameBytes = ByteArray(FRAME_BYTES)
        val preRoll = ArrayDeque<ByteArray>(PRE_ROLL_FRAMES + 1)
        val capturedPcm = ByteArrayOutputStream(VOICE_SAMPLE_RATE * 2 * 4)
        val rmsDbHistory = mutableListOf<Float>()

        var ambientRms = 180f
        var peakSpeechRms = 0f
        var consecutiveSpeechFrames = 0
        var activeSpeechFrames = 0
        var speechStarted = false
        var speechCallbackFired = false
        var trailingSilenceMs = 0L
        var elapsedMs = 0L

        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return@withContext PcmCaptureResult.Failed("মাইক্রোফোন রেকর্ডিং শুরু হয়নি।")
            }

            while (myToken == activeToken && !cancelRequested) {
                currentCoroutineContext().ensureActive()

                val bytesRead = record.read(frameBytes, 0, FRAME_BYTES)
                if (bytesRead <= 0) {
                    if (bytesRead == AudioRecord.ERROR_INVALID_OPERATION ||
                        bytesRead == AudioRecord.ERROR_BAD_VALUE ||
                        bytesRead == AudioRecord.ERROR_DEAD_OBJECT
                    ) {
                        return@withContext PcmCaptureResult.Failed("মাইক্রোফোন সংযোগ বিচ্ছিন্ন হয়েছে।")
                    }
                    continue
                }

                val sampleCount = bytesRead / 2
                if (sampleCount <= 0) continue
                val frameDurationMs = (sampleCount * 1000L) / VOICE_SAMPLE_RATE
                elapsedMs += frameDurationMs

                val rms = computePcm16Rms(frameBytes, sampleCount)
                val normalized = ((rms - ambientRms).coerceAtLeast(0f) / 3600f).coerceIn(0f, 1f)
                onRmsNormalized(normalized)
                rmsDbHistory.add((normalized * 10f) - 2f)

                // Calibrate initial ambient floor during the first 200ms
                if (elapsedMs <= 200L) {
                    ambientRms = if (elapsedMs <= frameDurationMs) {
                        rms.coerceIn(60f, 650f)
                    } else {
                        ((ambientRms * 0.6f) + (rms * 0.4f)).coerceIn(60f, 650f)
                    }
                    enqueuePreRoll(preRoll, frameBytes, bytesRead)
                    if (finishRequested) break
                    continue
                }

                if (!speechStarted) {
                    val startThreshold = computePcmSpeechStartThreshold(ambientRms)
                    if (rms >= startThreshold) {
                        consecutiveSpeechFrames++
                        enqueuePreRoll(preRoll, frameBytes, bytesRead)
                        if (consecutiveSpeechFrames >= 2 || !autoStopOnSilence) {
                            speechStarted = true
                            activeSpeechFrames = consecutiveSpeechFrames
                            peakSpeechRms = maxOf(peakSpeechRms, rms)
                            // Flush pre-roll so the first Bengali/English syllable is intact
                            while (preRoll.isNotEmpty()) {
                                capturedPcm.write(preRoll.removeFirst())
                            }
                            if (!speechCallbackFired) {
                                speechCallbackFired = true
                                onSpeechStarted()
                            }
                        }
                    } else {
                        consecutiveSpeechFrames = 0
                        // Track room noise slowly so fans/AC never lock the mic open
                        ambientRms = ((ambientRms * 0.94f) + (rms * 0.06f)).coerceIn(60f, 900f)
                        enqueuePreRoll(preRoll, frameBytes, bytesRead)
                    }
                } else {
                    capturedPcm.write(frameBytes, 0, sampleCount * 2)
                    val continueThreshold = computePcmSpeechContinueThreshold(ambientRms, peakSpeechRms)
                    if (rms >= continueThreshold) {
                        trailingSilenceMs = 0L
                        activeSpeechFrames++
                        if (rms > peakSpeechRms) peakSpeechRms = rms
                    } else {
                        trailingSilenceMs += frameDurationMs
                    }
                }

                if (finishRequested) break

                if (autoStopOnSilence && speechStarted && trailingSilenceMs >= endOfSpeechSilenceMs) {
                    break
                }
                if (autoStopOnSilence && !speechStarted && elapsedMs >= silenceWaitMs) {
                    return@withContext PcmCaptureResult.Silence
                }
                if (elapsedMs >= maxDurationMs) {
                    break
                }
            }

            if (myToken != activeToken || cancelRequested) {
                return@withContext PcmCaptureResult.Cancelled
            }

            // If user manually tapped Send before speech detection crossed threshold, still flush pre-roll
            if (!speechStarted && finishRequested) {
                while (preRoll.isNotEmpty()) {
                    capturedPcm.write(preRoll.removeFirst())
                }
            }

            val pcmBytes = capturedPcm.toByteArray()
            val minBytes = if (finishRequested) {
                VOICE_SAMPLE_RATE * 2 / 5 // >= 0.2s if user explicitly tapped Send
            } else {
                VOICE_SAMPLE_RATE * 2 * 3 / 10 // >= 0.3s in auto mode
            }
            if (pcmBytes.size < minBytes || (!finishRequested && activeSpeechFrames < 4)) {
                return@withContext PcmCaptureResult.Silence
            }

            val wavBytes = createWavBytesFromPcm(pcmBytes, sampleRate = VOICE_SAMPLE_RATE)
            val avgRms = if (rmsDbHistory.isNotEmpty()) rmsDbHistory.average().toFloat() else 1.5f
            PcmCaptureResult.Speech(wavBytes = wavBytes, avgRmsDb = avgRms)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(PCM_TAG, "AudioRecord capture error", e)
            PcmCaptureResult.Failed("মাইক্রোফোন এরর: ${e.localizedMessage ?: "আবার চেষ্টা করো"}")
        } finally {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }
            runCatching { record.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openBestAudioRecord(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    VOICE_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }.onFailure {
                Log.w(PCM_TAG, "AudioRecord init failed for source=$source: ${it.message}")
            }.getOrNull()
            if (candidate != null) {
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate
                }
                runCatching { candidate.release() }
            }
        }
        return null
    }

    private fun enqueuePreRoll(preRoll: ArrayDeque<ByteArray>, buffer: ByteArray, length: Int) {
        val copy = buffer.copyOf(length - (length % 2))
        if (copy.isEmpty()) return
        if (preRoll.size >= PRE_ROLL_FRAMES) {
            preRoll.removeFirst()
        }
        preRoll.addLast(copy)
    }
}

internal fun computePcm16Rms(pcmBytes: ByteArray, sampleCount: Int): Float {
    if (sampleCount <= 0) return 0f
    val buf = ByteBuffer.wrap(pcmBytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
    var sumSq = 0.0
    for (i in 0 until sampleCount) {
        val s = buf.short.toDouble()
        sumSq += s * s
    }
    return sqrt(sumSq / sampleCount).toFloat()
}

internal fun computePcmSpeechStartThreshold(ambientRms: Float): Float {
    val safeAmbient = ambientRms.coerceIn(60f, 900f)
    return maxOf(340f, safeAmbient * 2.15f)
}

internal fun computePcmSpeechContinueThreshold(ambientRms: Float, peakSpeechRms: Float): Float {
    val safeAmbient = ambientRms.coerceIn(60f, 900f)
    val peakRelative = minOf(peakSpeechRms * 0.24f, 650f)
    return maxOf(220f, safeAmbient * 1.45f, peakRelative)
}
