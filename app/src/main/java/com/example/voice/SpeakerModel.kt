package com.example.voice

import com.example.data.local.SpeakerSampleEntity
import com.example.data.local.VoiceProfileEntity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

const val SPEAKER_EMBEDDING_DIM = 32
private const val NUM_MEL_BANDS = 16
private const val NUM_CEPSTRAL = 12
private const val ANALYSIS_FRAME_SIZE = 512
private const val ANALYSIS_HOP_SIZE = 256
private const val MIN_ACTIVE_FRAMES = 4
private const val DEFAULT_SAMPLE_RATE = 16_000

enum class SpeakerVerificationStatus {
    OWNER_VERIFIED,
    KNOWN_SPEAKER,
    UNKNOWN_SPEAKER,
    NO_PROFILE_ENROLLED,
    INSUFFICIENT_AUDIO
}

data class SpeakerSampleFeatures(
    val embedding: FloatArray,
    val pitchMeanHz: Float,
    val energyDb: Float,
    val durationSec: Float,
    val activeSpeechSec: Float,
    val qualityScore: Int,
    val sampleRate: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SpeakerSampleFeatures) return false
        return embedding.contentEquals(other.embedding) &&
            pitchMeanHz == other.pitchMeanHz &&
            energyDb == other.energyDb &&
            durationSec == other.durationSec &&
            activeSpeechSec == other.activeSpeechSec &&
            qualityScore == other.qualityScore &&
            sampleRate == other.sampleRate
    }

    override fun hashCode(): Int {
        var result = embedding.contentHashCode()
        result = 31 * result + pitchMeanHz.hashCode()
        result = 31 * result + energyDb.hashCode()
        result = 31 * result + durationSec.hashCode()
        result = 31 * result + activeSpeechSec.hashCode()
        result = 31 * result + qualityScore
        result = 31 * result + sampleRate
        return result
    }
}

data class SpeakerVerificationResult(
    val status: SpeakerVerificationStatus,
    val matchedProfileId: Long = 0L,
    val matchedName: String = "",
    val matchedRole: String = "",
    val similarity: Float = 0f,
    val threshold: Float = 0.78f,
    val secondBestSimilarity: Float = 0f,
    val samplePitchHz: Float = 0f,
    val sampleEnergyDb: Float = 0f,
    val messageBn: String = "",
    val timestampMs: Long = System.currentTimeMillis()
) {
    val confidencePercent: Int get() = (similarity.coerceIn(0f, 1f) * 100f).toInt()
    val isTrusted: Boolean
        get() = status == SpeakerVerificationStatus.OWNER_VERIFIED ||
            status == SpeakerVerificationStatus.KNOWN_SPEAKER
    val isOwner: Boolean get() = status == SpeakerVerificationStatus.OWNER_VERIFIED

    fun toAiContextNote(): String = when (status) {
        SpeakerVerificationStatus.OWNER_VERIFIED ->
            "Verified speaker: OWNER ($matchedName, match ${confidencePercent}%). Respond personally and warmly as the owner's trusted companion."
        SpeakerVerificationStatus.KNOWN_SPEAKER ->
            "Verified speaker: KNOWN SPEAKER ($matchedName, role=$matchedRole, match ${confidencePercent}%). Be polite and friendly, note this is not the primary owner."
        SpeakerVerificationStatus.UNKNOWN_SPEAKER ->
            "Speaker warning: UNKNOWN / UNRECOGNIZED VOICE (best similarity ${confidencePercent}%, below threshold ${(threshold * 100).toInt()}%). Be polite but cautious; do not reveal private owner memories or execute sensitive device actions."
        SpeakerVerificationStatus.NO_PROFILE_ENROLLED -> ""
        SpeakerVerificationStatus.INSUFFICIENT_AUDIO -> ""
    }
}

data class SpeakerGateDecision(
    val allowed: Boolean,
    val verifiedOwner: Boolean = false,
    val denialMessageBn: String = "",
    val contextNote: String = ""
)

/**
 * Enforces Rule 2 (Owner Voice Lock & Recognition):
 * - Prioritizes and stays locked onto the verified owner's voice across the session.
 * - Blocks/refuses unrecognized or non-owner voices whenever speaker verification is active
 *   or an owner profile is enrolled and the voice does not match the owner.
 * - In text-only mode (`voiceRmsDb == null`), preserves strict owner-context continuity.
 */
fun evaluateSpeakerGate(
    voiceRmsDb: Float?,
    verification: SpeakerVerificationResult?,
    voiceRecognitionEnabled: Boolean,
    hasEnrolledOwnerProfile: Boolean,
    blockUnknownVoiceActions: Boolean,
    isDeviceCommand: Boolean,
    sessionOwnerLocked: Boolean
): SpeakerGateDecision {
    // Text-only turn: preserve strict owner continuity without blocking typed owner requests
    if (voiceRmsDb == null) {
        val note = if (sessionOwnerLocked) {
            "Session owner lock active (text mode): maintain strict verified-owner continuity and rules."
        } else {
            "Text mode: maintain strict owner-context continuity and respect owner-only rules."
        }
        return SpeakerGateDecision(
            allowed = true,
            verifiedOwner = sessionOwnerLocked,
            contextNote = note
        )
    }

    if (!voiceRecognitionEnabled && !hasEnrolledOwnerProfile) {
        return SpeakerGateDecision(allowed = true)
    }

    if (!hasEnrolledOwnerProfile) {
        return SpeakerGateDecision(
            allowed = true,
            contextNote = verification?.toAiContextNote().orEmpty()
        )
    }

    return when (verification?.status) {
        SpeakerVerificationStatus.OWNER_VERIFIED -> SpeakerGateDecision(
            allowed = true,
            verifiedOwner = true,
            contextNote = verification.toAiContextNote()
        )
        SpeakerVerificationStatus.KNOWN_SPEAKER -> {
            val pct = verification.confidencePercent
            SpeakerGateDecision(
                allowed = false,
                verifiedOwner = false,
                denialMessageBn = "⚠ অননুমোদিত কণ্ঠ: মালিক নন (${verification.matchedName}, $pct% মিল)। শুধু মালিকের কণ্ঠেই এই সেশনটি লক করা আছে।"
            )
        }
        SpeakerVerificationStatus.UNKNOWN_SPEAKER -> {
            val pct = verification.confidencePercent
            SpeakerGateDecision(
                allowed = false,
                verifiedOwner = false,
                denialMessageBn = "⚠ অপরিচিত কণ্ঠ শনাক্ত হয়েছে ($pct% মিল)। নিরাপত্তার জন্য অনুরোধটি ব্লক করা হলো — মালিকের কণ্ঠ দিয়ে আবার বলো।"
            )
        }
        SpeakerVerificationStatus.INSUFFICIENT_AUDIO -> SpeakerGateDecision(
            allowed = true,
            verifiedOwner = false,
            contextNote = verification.toAiContextNote()
        )
        SpeakerVerificationStatus.NO_PROFILE_ENROLLED -> SpeakerGateDecision(allowed = true)
        null -> SpeakerGateDecision(allowed = true)
    }
}

/**
 * Pure-Kotlin on-device acoustic SpeakerModel for TURFA AI.
 * Extracts a 32-dimensional L2-normalized speaker voiceprint from 16kHz PCM16 audio:
 * - [0..15]:  16 log-Mel spectral envelope bands (80 Hz - 7600 Hz)
 * - [16..27]: 12 DCT cepstral coefficients (MFCC-like vocal tract resonance)
 * - [28]:     Normalized mean pitch (F0 via autocorrelation)
 * - [29]:     Normalized pitch variance (intonation spread)
 * - [30]:     Normalized zero-crossing rate (articulation/fricative texture)
 * - [31]:     Normalized spectral centroid (voice brightness/timbre)
 */
object SpeakerModel {

    private val melFilters: Array<FloatArray> by lazy {
        buildMelFilterBank(
            fftSize = ANALYSIS_FRAME_SIZE,
            sampleRate = DEFAULT_SAMPLE_RATE,
            numBands = NUM_MEL_BANDS,
            minHz = 80.0,
            maxHz = 7600.0
        )
    }

    private val hannWindow: FloatArray by lazy {
        FloatArray(ANALYSIS_FRAME_SIZE) { n ->
            (0.5 - 0.5 * cos(2.0 * PI * n / (ANALYSIS_FRAME_SIZE - 1))).toFloat()
        }
    }

    fun analyzeWavBytes(wavBytes: ByteArray): SpeakerSampleFeatures? {
        val (samples, sampleRate) = extractPcm16FromWav(wavBytes) ?: return null
        return analyzeSamples(samples, sampleRate)
    }

    fun analyzeSamples(rawSamples: ShortArray, sampleRate: Int = DEFAULT_SAMPLE_RATE): SpeakerSampleFeatures? {
        if (rawSamples.size < sampleRate / 4) return null // Need at least 0.25s audio
        val durationSec = rawSamples.size.toFloat() / sampleRate.toFloat()

        // Resample linearly to 16kHz if source differs (e.g. 24kHz or 44.1kHz imports)
        val samples16k = if (sampleRate == DEFAULT_SAMPLE_RATE) {
            rawSamples
        } else {
            resampleLinear(rawSamples, sampleRate, DEFAULT_SAMPLE_RATE)
        }
        if (samples16k.size < ANALYSIS_FRAME_SIZE * 2) return null

        // Convert to normalized float [-1, 1] and compute global RMS/peak for quality
        val normalized = FloatArray(samples16k.size)
        var peakAbs = 0f
        var clippedCount = 0
        var sumSqAll = 0.0
        for (i in samples16k.indices) {
            val s = samples16k[i].toFloat() / 32768f
            normalized[i] = s
            val a = abs(s)
            if (a > peakAbs) peakAbs = a
            if (a >= 0.985f) clippedCount++
            sumSqAll += s * s
        }
        if (peakAbs < 0.01f) return null // Practically dead silence

        // Apply pre-emphasis (boosts vocal formants & speaker-identifying consonants)
        val pre = FloatArray(normalized.size)
        pre[0] = normalized[0]
        for (i in 1 until normalized.size) {
            pre[i] = normalized[i] - 0.97f * normalized[i - 1]
        }

        // First pass: measure frame energies to pick active speech frames (ignoring silence)
        val frameEnergies = mutableListOf<Float>()
        var pos = 0
        while (pos + ANALYSIS_FRAME_SIZE <= normalized.size) {
            var e = 0.0
            for (n in 0 until ANALYSIS_FRAME_SIZE) {
                val v = normalized[pos + n]
                e += v * v
            }
            frameEnergies.add(sqrt(e / ANALYSIS_FRAME_SIZE).toFloat())
            pos += ANALYSIS_HOP_SIZE
        }
        if (frameEnergies.size < MIN_ACTIVE_FRAMES) return null

        val sortedE = frameEnergies.sorted()
        val floorE = sortedE[(sortedE.size * 0.15f).toInt().coerceIn(0, sortedE.lastIndex)]
        val peakE = sortedE[(sortedE.size * 0.95f).toInt().coerceIn(0, sortedE.lastIndex)]
        val baseThreshold = max(0.010f, peakE * 0.20f)
        val noiseAwareThreshold = if (floorE < peakE * 0.35f) {
            max(baseThreshold, floorE * 1.8f)
        } else {
            baseThreshold
        }
        val activeThreshold = noiseAwareThreshold.coerceAtMost(peakE * 0.85f)

        // Accumulate acoustic features across active speech frames
        val melSum = DoubleArray(NUM_MEL_BANDS)
        val mfccSum = DoubleArray(NUM_CEPSTRAL)
        val pitchValues = mutableListOf<Float>()
        var zcrSum = 0.0
        var centroidSum = 0.0
        var activeFrames = 0
        var activeRmsSum = 0.0

        val real = DoubleArray(ANALYSIS_FRAME_SIZE)
        val imag = DoubleArray(ANALYSIS_FRAME_SIZE)
        val power = DoubleArray(ANALYSIS_FRAME_SIZE / 2 + 1)
        val logMel = DoubleArray(NUM_MEL_BANDS)

        val frameCount = frameEnergies.size
        for (f in 0 until frameCount) {
            val fEnergy = frameEnergies[f]
            if (fEnergy < activeThreshold) continue
            val start = f * ANALYSIS_HOP_SIZE
            if (start + ANALYSIS_FRAME_SIZE > pre.size) break

            activeFrames++
            activeRmsSum += fEnergy

            // Zero-crossing rate on raw normalized frame
            var zc = 0
            for (n in 1 until ANALYSIS_FRAME_SIZE) {
                val a = normalized[start + n - 1]
                val b = normalized[start + n]
                if ((a >= 0f && b < 0f) || (a < 0f && b >= 0f)) zc++
            }
            zcrSum += zc.toDouble() / ANALYSIS_FRAME_SIZE

            // Windowed FFT on pre-emphasized frame
            for (n in 0 until ANALYSIS_FRAME_SIZE) {
                real[n] = pre[start + n].toDouble() * hannWindow[n]
                imag[n] = 0.0
            }
            fftRadix2(real, imag)

            var magSum = 0.0
            var weightedFreqSum = 0.0
            val binHz = DEFAULT_SAMPLE_RATE.toDouble() / ANALYSIS_FRAME_SIZE
            for (k in 0..ANALYSIS_FRAME_SIZE / 2) {
                val p = real[k] * real[k] + imag[k] * imag[k]
                power[k] = p
                val mag = sqrt(p)
                magSum += mag
                weightedFreqSum += mag * (k * binHz)
            }
            if (magSum > 1e-9) {
                centroidSum += (weightedFreqSum / magSum) / (DEFAULT_SAMPLE_RATE / 2.0)
            }

            // Log-Mel bands
            for (b in 0 until NUM_MEL_BANDS) {
                val filter = melFilters[b]
                var bandEnergy = 0.0
                for (k in 0..ANALYSIS_FRAME_SIZE / 2) {
                    val w = filter[k]
                    if (w > 0f) bandEnergy += power[k] * w
                }
                val lm = ln(max(bandEnergy, 1e-8))
                logMel[b] = lm
                melSum[b] += lm
            }

            // Cepstral (DCT-II) coefficients — skip c0 (pure loudness) and use c1..c12
            for (c in 1..NUM_CEPSTRAL) {
                var sum = 0.0
                for (b in 0 until NUM_MEL_BANDS) {
                    sum += logMel[b] * cos(PI * c * (b + 0.5) / NUM_MEL_BANDS)
                }
                mfccSum[c - 1] += sum
            }

            // Estimate pitch every 2nd active frame for speed & smoothness
            if (activeFrames % 2 == 1) {
                val fPitch = estimateFramePitchHz(normalized, start, ANALYSIS_FRAME_SIZE, DEFAULT_SAMPLE_RATE)
                if (fPitch in 70f..360f) pitchValues.add(fPitch)
            }
        }

        if (activeFrames < MIN_ACTIVE_FRAMES) return null

        // Mean-normalize log-Mel envelope so microphone distance/gain does not skew identity
        val meanMel = melSum.sum() / (activeFrames * NUM_MEL_BANDS)
        val rawVec = FloatArray(SPEAKER_EMBEDDING_DIM)
        for (b in 0 until NUM_MEL_BANDS) {
            rawVec[b] = ((melSum[b] / activeFrames) - meanMel).toFloat()
        }
        // MFCC-like features weighted slightly higher for speaker discriminability
        for (c in 0 until NUM_CEPSTRAL) {
            rawVec[NUM_MEL_BANDS + c] = ((mfccSum[c] / activeFrames) * 0.45).toFloat()
        }

        val pitchMean = if (pitchValues.isNotEmpty()) pitchValues.average().toFloat() else 155f
        val pitchStd = if (pitchValues.size >= 2) {
            var v = 0.0
            for (p in pitchValues) {
                val d = p - pitchMean
                v += d * d
            }
            sqrt(v / pitchValues.size).toFloat()
        } else 22f

        val meanZcr = (zcrSum / activeFrames).toFloat()
        val meanCentroid = (centroidSum / activeFrames).toFloat()

        rawVec[28] = ((pitchMean - 160f) / 70f).coerceIn(-2.5f, 2.5f) * 1.4f
        rawVec[29] = ((pitchStd - 28f) / 22f).coerceIn(-2.0f, 2.0f) * 0.6f
        rawVec[30] = ((meanZcr - 0.12f) / 0.08f).coerceIn(-2.0f, 2.0f) * 0.8f
        rawVec[31] = ((meanCentroid - 0.25f) / 0.12f).coerceIn(-2.0f, 2.0f) * 0.9f

        val embedding = l2Normalize(rawVec)
        val meanActiveRms = (activeRmsSum / activeFrames).toFloat().coerceAtLeast(1e-5f)
        val energyDb = (20.0 * log10(meanActiveRms.toDouble())).toFloat() // negative dBFS, typically -35..-6
        val activeSpeechSec = (activeFrames * ANALYSIS_HOP_SIZE).toFloat() / DEFAULT_SAMPLE_RATE.toFloat()

        // Honest recording quality score (0..100)
        val durationScore = (activeSpeechSec / 2.2f).coerceIn(0f, 1f) * 45f
        val snrRatio = (peakE / max(floorE, 0.004f)).coerceIn(1f, 25f)
        val snrScore = ((snrRatio - 1f) / 10f).coerceIn(0f, 1f) * 35f
        val clipPenalty = ((clippedCount.toFloat() / samples16k.size) * 400f).coerceIn(0f, 20f)
        val levelScore = if (energyDb in -34f..-4f) 20f else if (energyDb in -42f..-34f) 10f else 6f
        val qualityScore = (durationScore + snrScore + levelScore - clipPenalty).toInt().coerceIn(5, 100)

        return SpeakerSampleFeatures(
            embedding = embedding,
            pitchMeanHz = pitchMean,
            energyDb = energyDb,
            durationSec = durationSec,
            activeSpeechSec = activeSpeechSec,
            qualityScore = qualityScore,
            sampleRate = DEFAULT_SAMPLE_RATE
        )
    }

    fun buildCentroidEmbedding(embeddings: List<FloatArray>): FloatArray {
        val valid = embeddings.filter { it.size == SPEAKER_EMBEDDING_DIM }
        if (valid.isEmpty()) return FloatArray(0)
        val sum = FloatArray(SPEAKER_EMBEDDING_DIM)
        for (vec in valid) {
            val norm = l2Normalize(vec)
            for (i in 0 until SPEAKER_EMBEDDING_DIM) {
                sum[i] += norm[i]
            }
        }
        return l2Normalize(sum)
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != SPEAKER_EMBEDDING_DIM || b.size != SPEAKER_EMBEDDING_DIM) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until SPEAKER_EMBEDDING_DIM) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            dot += va * vb
            normA += va * va
            normB += vb * vb
        }
        val denom = sqrt(normA) * sqrt(normB)
        if (denom <= 1e-9) return 0f
        return (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    fun encodeEmbedding(vec: FloatArray): String =
        vec.joinToString(",") { "%.5f".format(java.util.Locale.US, it) }

    fun decodeEmbedding(csv: String): FloatArray {
        val trimmed = csv.trim()
        if (trimmed.isEmpty()) return FloatArray(0)
        val parsed = trimmed.split(",").mapNotNull { it.trim().toFloatOrNull() }
        return if (parsed.size == SPEAKER_EMBEDDING_DIM) parsed.toFloatArray() else FloatArray(0)
    }

    fun rebuildProfileFromSamples(
        profile: VoiceProfileEntity,
        samples: List<SpeakerSampleEntity>
    ): VoiceProfileEntity {
        val validSamples = samples.mapNotNull { s ->
            val vec = decodeEmbedding(s.embeddingCsv)
            if (vec.size == SPEAKER_EMBEDDING_DIM) s to vec else null
        }
        if (validSamples.isEmpty()) {
            return profile.copy(
                sampleCount = 0,
                embeddingCsv = ""
            )
        }
        val centroid = buildCentroidEmbedding(validSamples.map { it.second })
        val avgPitch = validSamples.map { it.first.pitchHz }.average().toFloat()
        val avgEnergy = validSamples.map { it.first.energyDb }.average().toFloat()
        return profile.copy(
            embeddingCsv = encodeEmbedding(centroid),
            pitchMeanHz = avgPitch,
            energyDb = avgEnergy,
            sampleCount = validSamples.size
        )
    }

    fun verifyWav(
        wavBytes: ByteArray,
        profiles: List<VoiceProfileEntity>,
        defaultThreshold: Float = 0.78f
    ): SpeakerVerificationResult {
        val authorized = profiles.filter { it.isAuthorized }
        if (authorized.isEmpty()) {
            return SpeakerVerificationResult(
                status = SpeakerVerificationStatus.NO_PROFILE_ENROLLED,
                threshold = defaultThreshold,
                messageBn = "এখনো কোনো মালিক বা পরিচিত কণ্ঠ এনরোল করা হয়নি।"
            )
        }
        val features = analyzeWavBytes(wavBytes) ?: return SpeakerVerificationResult(
            status = SpeakerVerificationStatus.INSUFFICIENT_AUDIO,
            threshold = defaultThreshold,
            messageBn = "কণ্ঠ যাচাইয়ের জন্য পর্যাপ্ত স্পষ্ট শব্দ পাওয়া যায়নি — আরেকবার ২ সেকেন্ড বলো।"
        )
        return verifyFeatures(features, authorized, defaultThreshold)
    }

    fun verifyFeatures(
        features: SpeakerSampleFeatures,
        profiles: List<VoiceProfileEntity>,
        defaultThreshold: Float = 0.78f
    ): SpeakerVerificationResult {
        val usable = profiles.filter { it.isAuthorized }
        if (usable.isEmpty()) {
            return SpeakerVerificationResult(
                status = SpeakerVerificationStatus.NO_PROFILE_ENROLLED,
                threshold = defaultThreshold,
                samplePitchHz = features.pitchMeanHz,
                sampleEnergyDb = features.energyDb,
                messageBn = "এখনো কোনো পরিচিত কণ্ঠ এনরোল করা হয়নি।"
            )
        }

        val scored = usable.map { profile ->
            val modelVec = decodeEmbedding(profile.embeddingCsv)
            val score = if (modelVec.size == SPEAKER_EMBEDDING_DIM) {
                cosineSimilarity(features.embedding, modelVec).coerceIn(0f, 1f)
            } else {
                // Legacy profile fallback based strictly on pitch proximity (conservative)
                val pitchGap = abs(features.pitchMeanHz - profile.pitchMeanHz)
                (1f - (pitchGap / 140f)).coerceIn(0f, 0.72f)
            }
            profile to score
        }.sortedByDescending { it.second }

        val (bestProfile, bestScore) = scored.first()
        val secondBestScore = scored.getOrNull(1)?.second ?: 0f
        val effectiveThreshold = defaultThreshold.coerceIn(0.55f, 0.94f)
        val pct = (bestScore * 100f).toInt()

        return if (bestScore >= effectiveThreshold) {
            val isOwner = bestProfile.role.equals("OWNER", ignoreCase = true)
            SpeakerVerificationResult(
                status = if (isOwner) SpeakerVerificationStatus.OWNER_VERIFIED else SpeakerVerificationStatus.KNOWN_SPEAKER,
                matchedProfileId = bestProfile.id,
                matchedName = bestProfile.name,
                matchedRole = bestProfile.role,
                similarity = bestScore,
                threshold = effectiveThreshold,
                secondBestSimilarity = secondBestScore,
                samplePitchHz = features.pitchMeanHz,
                sampleEnergyDb = features.energyDb,
                messageBn = if (isOwner) {
                    "✓ মালিকের কণ্ঠ শনাক্ত: ${bestProfile.name} ($pct% মিল)"
                } else {
                    "✓ পরিচিত কণ্ঠ শনাক্ত: ${bestProfile.name} ($pct% মিল)"
                }
            )
        } else {
            SpeakerVerificationResult(
                status = SpeakerVerificationStatus.UNKNOWN_SPEAKER,
                matchedProfileId = 0L,
                matchedName = bestProfile.name,
                matchedRole = "UNKNOWN",
                similarity = bestScore,
                threshold = effectiveThreshold,
                secondBestSimilarity = secondBestScore,
                samplePitchHz = features.pitchMeanHz,
                sampleEnergyDb = features.energyDb,
                messageBn = "⚠ অপরিচিত কণ্ঠ! (সর্বোচ্চ মিল $pct%, প্রয়োজন ${(effectiveThreshold * 100).toInt()}%)"
            )
        }
    }

    internal fun extractPcm16FromWav(wavBytes: ByteArray): Pair<ShortArray, Int>? {
        if (wavBytes.size < 16) return null
        if (!isWavContainer(wavBytes)) {
            // Treat as raw 16kHz mono PCM16
            val count = wavBytes.size / 2
            val out = ShortArray(count)
            val buf = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) out[i] = buf.short
            return out to DEFAULT_SAMPLE_RATE
        }
        if (wavBytes.size < 44) return null
        val header = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = DEFAULT_SAMPLE_RATE
        var channels = 1
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0
        while (offset + 8 <= wavBytes.size) {
            val chunkId = String(wavBytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = header.getInt(offset + 4).coerceAtLeast(0)
            offset += 8
            if (chunkId == "fmt " && offset + 16 <= wavBytes.size) {
                channels = header.getShort(offset + 2).toInt().coerceAtLeast(1)
                sampleRate = header.getInt(offset + 4).coerceIn(8000, 96000)
                bitsPerSample = header.getShort(offset + 14).toInt().coerceAtLeast(8)
            } else if (chunkId == "data") {
                dataOffset = offset
                dataSize = min(chunkSize, wavBytes.size - offset)
                break
            }
            offset += chunkSize + (chunkSize and 1)
        }
        if (dataOffset < 0 || dataSize <= 0 || bitsPerSample != 16) return null
        val totalFrames = dataSize / (2 * channels)
        if (totalFrames <= 0) return null
        val mono = ShortArray(totalFrames)
        for (i in 0 until totalFrames) {
            var sum = 0
            val base = dataOffset + i * 2 * channels
            for (ch in 0 until channels) {
                val sampleIdx = base + ch * 2
                sum += header.getShort(sampleIdx).toInt()
            }
            mono[i] = (sum / channels).toShort()
        }
        return mono to sampleRate
    }

    private fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = max(1, (input.size / ratio).toInt())
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, input.lastIndex)
            val frac = srcPos - idx0
            out[i] = (input[idx0] + (input[idx1] - input[idx0]) * frac).toInt().toShort()
        }
        return out
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vec) sumSq += v * v
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 1e-6f) return vec.copyOf()
        return FloatArray(vec.size) { vec[it] / norm }
    }

    private fun estimateFramePitchHz(samples: FloatArray, start: Int, len: Int, sampleRate: Int): Float {
        val minLag = (sampleRate / 360).coerceAtLeast(20)
        val maxLag = (sampleRate / 70).coerceAtMost(len / 2)
        val window = len - maxLag
        if (window <= 32) return 0f
        var energy = 0.0
        for (i in 0 until window) {
            val s = samples[start + i]
            energy += s * s
        }
        if (energy < 1e-4) return 0f
        var bestLag = -1
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var corr = 0.0
            var i = 0
            while (i < window) {
                corr += samples[start + i] * samples[start + i + lag]
                i += 2
            }
            if (corr > bestCorr) {
                bestCorr = corr
                bestLag = lag
            }
        }
        val normalizedPeak = (bestCorr * 2.0) / energy
        if (bestLag <= 0 || normalizedPeak < 0.25) return 0f
        return sampleRate.toFloat() / bestLag.toFloat()
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
    private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    private fun buildMelFilterBank(
        fftSize: Int,
        sampleRate: Int,
        numBands: Int,
        minHz: Double,
        maxHz: Double
    ): Array<FloatArray> {
        val minMel = hzToMel(minHz)
        val maxMel = hzToMel(maxHz)
        val melStep = (maxMel - minMel) / (numBands + 1)
        val binPoints = IntArray(numBands + 2) { i ->
            val hz = melToHz(minMel + i * melStep)
            (((fftSize + 1) * hz) / sampleRate).toInt().coerceIn(0, fftSize / 2)
        }
        return Array(numBands) { b ->
            val filter = FloatArray(fftSize / 2 + 1)
            val left = binPoints[b]
            val center = max(left + 1, binPoints[b + 1])
            val right = max(center + 1, binPoints[b + 2])
            for (k in left until center) {
                if (k in filter.indices) filter[k] = (k - left).toFloat() / (center - left).toFloat()
            }
            for (k in center..min(right, fftSize / 2)) {
                if (k in filter.indices) filter[k] = (right - k).toFloat() / (right - center).toFloat()
            }
            filter
        }
    }

    private fun fftRadix2(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wLenR = cos(angle)
            val wLenI = sin(angle)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val vI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }
}
