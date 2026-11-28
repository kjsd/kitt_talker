package org.kandj.kitt_talker

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Deterministic 32ms-window streaming VAD processor combining Silero VAD v5 neural probabilities
 * with DC-free 2-stage near-field RMS distance gating (`700.0` / `300.0`) and classroom-tuned
 * 2-stage silence tails (`608ms` short commands / `864ms` multi-clause instructions).
 */
class VadStreamProcessor(
    private val model: SpeechProbabilityModel,
    private val onSpeechStarted: () -> Unit,
    private val onSpeechChunk: (ByteArray) -> Unit = {},
    private val onSpeechEnded: (ByteArray) -> Unit = {},
    private val onSpeechAborted: () -> Unit = {},
    private val startProbThreshold: Float = VadConfig.START_PROB_THRESHOLD,
    private val endProbThreshold: Float = VadConfig.END_PROB_THRESHOLD,
    private val startRmsFloor: Double = VadConfig.START_RMS_FLOOR,
    private val continueRmsFloor: Double = VadConfig.CONTINUE_RMS_FLOOR,
    private val preRollWindows: Int = VadConfig.PRE_ROLL_WINDOWS,
    private val startTriggerWindows: Int = VadConfig.START_TRIGGER_WINDOWS,
    private val shortSilenceTailWindows: Int = VadConfig.SHORT_SILENCE_TAIL_WINDOWS,
    private val longSilenceTailWindows: Int = VadConfig.LONG_SILENCE_TAIL_WINDOWS,
    private val longUtteranceVoicedWindows: Int = VadConfig.LONG_UTTERANCE_VOICED_WINDOWS,
    private val minTotalVoicedWindows: Int = VadConfig.MIN_TOTAL_VOICED_WINDOWS,
    private val maxSpeechWindows: Int = VadConfig.MAX_SPEECH_WINDOWS,
    private val windowsPerStreamChunk: Int = VadConfig.WINDOWS_PER_STREAM_CHUNK
) {
    private val preRollQueue = ArrayDeque<ByteArray>(preRollWindows + 1)
    private val outgoingChunkBuffer = ByteArrayOutputStream(VadConfig.WINDOW_SAMPLES * 2 * windowsPerStreamChunk)
    private val fullUtterancePcm = ByteArrayOutputStream(32_000 * 4)

    private var isSpeaking = false
    private var consecutiveSpeechWindows = 0
    private var consecutiveSilenceWindows = 0
    private var totalVoicedWindows = 0
    private var activeSpeechWindows = 0
    private var pendingChunkWindows = 0

    val currentlySpeaking: Boolean
        get() = isSpeaking

    fun reset(abortActive: Boolean = true) {
        val wasSpeaking = isSpeaking
        isSpeaking = false
        consecutiveSpeechWindows = 0
        consecutiveSilenceWindows = 0
        totalVoicedWindows = 0
        activeSpeechWindows = 0
        pendingChunkWindows = 0
        preRollQueue.clear()
        outgoingChunkBuffer.reset()
        fullUtterancePcm.reset()
        model.resetState()

        if (wasSpeaking && abortActive) {
            onSpeechAborted()
        }
    }

    fun feedWindow512(windowShorts: ShortArray, offset: Int = 0): Boolean {
        val pcmBytes = shortsToLittleEndianBytes(windowShorts, offset, VadConfig.WINDOW_SAMPLES)
        val rms = calculateDcFreeRms(windowShorts, offset, VadConfig.WINDOW_SAMPLES)
        val prob = model.processWindow512(windowShorts, offset)

        val probThreshold = if (isSpeaking) endProbThreshold else startProbThreshold
        val rmsFloor = if (isSpeaking) continueRmsFloor else startRmsFloor
        val isVoice = prob >= probThreshold && rms >= rmsFloor

        if (!isSpeaking) {
            pushPreRoll(pcmBytes)

            if (isVoice) {
                consecutiveSpeechWindows++
                if (consecutiveSpeechWindows >= startTriggerWindows) {
                    isSpeaking = true
                    consecutiveSilenceWindows = 0
                    totalVoicedWindows = consecutiveSpeechWindows
                    activeSpeechWindows = preRollQueue.size
                    outgoingChunkBuffer.reset()
                    fullUtterancePcm.reset()
                    pendingChunkWindows = 0

                    onSpeechStarted()

                    // Flush the entire 384ms pre-roll (including trigger windows) immediately
                    val preRollCombined = ByteArrayOutputStream(preRollQueue.size * 1024)
                    while (preRollQueue.isNotEmpty()) {
                        val frame = preRollQueue.removeFirst()
                        preRollCombined.write(frame)
                        fullUtterancePcm.write(frame)
                    }
                    val preRollBytes = preRollCombined.toByteArray()
                    if (preRollBytes.isNotEmpty()) {
                        onSpeechChunk(preRollBytes)
                    }
                }
            } else {
                consecutiveSpeechWindows = 0
            }
            return false
        } else {
            outgoingChunkBuffer.write(pcmBytes)
            fullUtterancePcm.write(pcmBytes)
            pendingChunkWindows++
            activeSpeechWindows++

            if (pendingChunkWindows >= windowsPerStreamChunk) {
                flushPendingStreamChunk()
            }

            if (isVoice) {
                totalVoicedWindows++
                consecutiveSilenceWindows = 0
            } else {
                consecutiveSilenceWindows++
            }

            val activeSilenceTail =
                if (totalVoicedWindows >= longUtteranceVoicedWindows) {
                    longSilenceTailWindows
                } else {
                    shortSilenceTailWindows
                }

            val hitMaxDuration = activeSpeechWindows >= maxSpeechWindows
            if (consecutiveSilenceWindows >= activeSilenceTail || hitMaxDuration) {
                finalizeUtterance()
                return hitMaxDuration
            }
            return false
        }
    }

    private fun finalizeUtterance() {
        flushPendingStreamChunk()

        val voicedCount = totalVoicedWindows
        val pcmAll = fullUtterancePcm.toByteArray()

        isSpeaking = false
        consecutiveSpeechWindows = 0
        consecutiveSilenceWindows = 0
        totalVoicedWindows = 0
        activeSpeechWindows = 0
        preRollQueue.clear()
        fullUtterancePcm.reset()
        model.resetState()

        if (voicedCount >= minTotalVoicedWindows && pcmAll.isNotEmpty()) {
            onSpeechEnded(wrapPcm16AsWav(pcmAll, VadConfig.SAMPLE_RATE))
        } else {
            onSpeechAborted()
        }
    }

    private fun flushPendingStreamChunk() {
        if (outgoingChunkBuffer.size() > 0) {
            onSpeechChunk(outgoingChunkBuffer.toByteArray())
            outgoingChunkBuffer.reset()
        }
        pendingChunkWindows = 0
    }

    private fun pushPreRoll(pcmBytes: ByteArray) {
        if (preRollQueue.size >= preRollWindows) {
            preRollQueue.removeFirst()
        }
        preRollQueue.addLast(pcmBytes)
    }

    companion object {
        fun shortsToLittleEndianBytes(shorts: ShortArray, offset: Int, length: Int): ByteArray {
            val buf = ByteBuffer.allocate(length * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until length) {
                buf.putShort(shorts[offset + i])
            }
            return buf.array()
        }

        fun calculateDcFreeRms(shorts: ShortArray, offset: Int, length: Int): Double {
            if (length <= 0) return 0.0
            var meanSum = 0.0
            for (i in 0 until length) {
                meanSum += shorts[offset + i].toDouble()
            }
            val mean = meanSum / length

            var sqSum = 0.0
            for (i in 0 until length) {
                val centered = shorts[offset + i].toDouble() - mean
                sqSum += centered * centered
            }
            return sqrt(sqSum / length)
        }

        fun wrapPcm16AsWav(pcmBytes: ByteArray, sampleRate: Int = VadConfig.SAMPLE_RATE): ByteArray {
            val pcmSize = pcmBytes.size
            val out = ByteArray(44 + pcmSize)
            val totalDataLen = pcmSize + 36
            val byteRate = sampleRate * 2

            ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put('R'.code.toByte())
                put('I'.code.toByte())
                put('F'.code.toByte())
                put('F'.code.toByte())
                putInt(totalDataLen)
                put('W'.code.toByte())
                put('A'.code.toByte())
                put('V'.code.toByte())
                put('E'.code.toByte())
                put('f'.code.toByte())
                put('m'.code.toByte())
                put('t'.code.toByte())
                put(' '.code.toByte())
                putInt(16)
                putShort(1) // PCM
                putShort(1) // Mono
                putInt(sampleRate)
                putInt(byteRate)
                putShort(2) // Block align
                putShort(16) // Bits per sample
                put('d'.code.toByte())
                put('a'.code.toByte())
                put('t'.code.toByte())
                put('a'.code.toByte())
                putInt(pcmSize)
            }
            System.arraycopy(pcmBytes, 0, out, 44, pcmSize)
            return out
        }
    }
}

/**
 * Android AudioRecord + Silero VAD v5 (`assets/silero_vad.onnx`) 音声区間検出・リアルタイムPCM送出器。
 * 外部マイク接続を優先するため `MediaRecorder.AudioSource.MIC`（失敗時 `DEFAULT`）を使用する。
 */
class VoiceActivityDetector(
    private val context: Context,
    private val onSpeechStarted: () -> Unit,
    private val onSpeechChunk: (ByteArray) -> Unit = {},
    private val onSpeechEnded: (ByteArray) -> Unit,
    private val onSpeechAborted: () -> Unit = {},
    private val checkIsMuted: () -> Boolean = { false }
) {
    private val sampleRate = VadConfig.SAMPLE_RATE
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private var audioRecord: AudioRecord? = null
    @Volatile
    private var isRunning = false
    private var vadJob: Job? = null

    private var sileroEngine: SpeechProbabilityModel? = null
    private var processor: VadStreamProcessor? = null
    @Volatile
    private var lastMutedTime = 0L

    fun markPlaybackEndedNow() {
        lastMutedTime = System.currentTimeMillis()
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (isRunning) return

        val modelBytes = context.assets.open("silero_vad.onnx").use { it.readBytes() }
        val engine = SileroVadEngine(modelBytes)
        sileroEngine = engine

        val streamProcessor = VadStreamProcessor(
            model = engine,
            onSpeechStarted = onSpeechStarted,
            onSpeechChunk = onSpeechChunk,
            onSpeechEnded = onSpeechEnded,
            onSpeechAborted = onSpeechAborted
        )
        processor = streamProcessor

        val minBufBytes = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val recordBufBytes = maxOf(
            if (minBufBytes > 0) minBufBytes * 2 else 4096,
            VadConfig.WINDOW_SAMPLES * 2 * 4
        )

        // 外部マイク接続を前提とするため、OSの内蔵処理に邪魔されない MIC を優先使用
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            audioFormat,
            recordBufBytes
        )

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.w("VAD", "AudioRecord MIC init failed; falling back to DEFAULT...")
            audioRecord?.release()
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.DEFAULT,
                sampleRate,
                channelConfig,
                audioFormat,
                recordBufBytes
            )
        }

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e("VAD", "AudioRecord initialization failed completely")
            engine.close()
            sileroEngine = null
            processor = null
            audioRecord = null
            return
        }

        isRunning = true
        audioRecord?.startRecording()
        Log.i(
            "VAD",
            "🎙️ Silero VAD v5 started (16kHz PCM, gate=${VadConfig.START_RMS_FLOOR}/${VadConfig.CONTINUE_RMS_FLOOR}, tail=608ms/864ms)"
        )

        vadJob = CoroutineScope(Dispatchers.IO).launch {
            val window = ShortArray(VadConfig.WINDOW_SAMPLES)
            var filled = 0

            while (isRunning) {
                val read = audioRecord?.read(window, filled, VadConfig.WINDOW_SAMPLES - filled) ?: -1
                if (read <= 0) {
                    delay(15)
                    continue
                }

                filled += read
                if (filled < VadConfig.WINDOW_SAMPLES) continue
                filled = 0

                val now = System.currentTimeMillis()
                if (checkIsMuted()) {
                    lastMutedTime = now
                    streamProcessor.reset(abortActive = true)
                    continue
                }

                // 再生終了直後の残響（エコー）を拾わないように 600ms 待機
                if (now - lastMutedTime < VadConfig.POST_PLAYBACK_MUTE_GUARD_MS) {
                    continue
                }

                val hitMaxCut = streamProcessor.feedWindow512(window, 0)
                if (hitMaxCut) {
                    // 会場ノイズ等で 20s 上限に達した場合、直後のチャンクで即座に再トリガーしないようクールダウン
                    lastMutedTime = System.currentTimeMillis()
                    Log.w("VAD", "Max speech duration (20s) reached; forced commit & cooldown.")
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        vadJob?.cancel()
        vadJob = null
        processor?.reset(abortActive = true)
        processor = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
            sileroEngine?.close()
        } catch (e: Exception) {
            Log.e("VAD", "Error stopping AudioRecord / SileroVAD", e)
        }
        audioRecord = null
        sileroEngine = null
        Log.i("VAD", "Recording stopped")
    }
}
