package org.kandj.kitt_talker

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Protocol v3 Thin Continuous DTX Audio Frame Streamer (`0x03` binary frames).
 *
 * Keeps the microphone live 24/7 (even while Kitt is talking!) and streams 96ms
 * (3 * 512-sample @ 16kHz = 3,072 PCM bytes) frames with a 5-byte header to
 * `KittAgent.Voice.StreamSegmenter` on the server:
 *
 *     <<0x03, flags::unsigned-8, max_prob_u8::unsigned-8, max_rms_u16::unsigned-big-16, pcm::binary>>
 *
 * Flags:
 * - `0x01`: `dtx_reset` (first frame after waking from DTX silence)
 * - `0x02`: `speaker_playing` (Kitt's TTS waveform is actively playing on device)
 * - `0x04`: `beep_playing` (ACK/NACK beep tone is playing; server suppresses false onset)
 */
class DtxAudioFrameStreamer(
    private val model: SpeechProbabilityModel,
    private val onAudioFrame: (ByteArray) -> Unit,
    private val onDtxIdle: () -> Unit = {},
    private val wakeProbThreshold: Float = 0.16f,
    private val wakeRmsThreshold: Double = 150.0,
    private val sleepProbThreshold: Float = 0.12f,
    private val sleepRmsThreshold: Double = 120.0,
    private val preRollFrames: Int = 10,          // 10 * 96ms = 960ms rolling pre-roll
    private val idleHangoverFrames: Int = 18,     // 18 * 96ms = 1,728ms quiet tail before DTX sleep
    private val windowsPerFrame: Int = VadConfig.WINDOWS_PER_STREAM_CHUNK
) {
    companion object {
        const val FRAME_TAG: Byte = 0x03
        const val FLAG_DTX_RESET: Int = 0x01
        const val FLAG_SPEAKER_PLAYING: Int = 0x02
        const val FLAG_BEEP_PLAYING: Int = 0x04

        fun encodeProtocolV3Frame(
            pcmBytes: ByteArray,
            maxProb: Float,
            maxRms: Double,
            dtxReset: Boolean,
            speakerPlaying: Boolean,
            beepPlaying: Boolean = false
        ): ByteArray {
            val flags =
                (if (dtxReset) FLAG_DTX_RESET else 0) or
                    (if (speakerPlaying) FLAG_SPEAKER_PLAYING else 0) or
                    (if (beepPlaying) FLAG_BEEP_PLAYING else 0)
            val probByte = (maxProb.coerceIn(0.0f, 1.0f) * 255.0f).roundToInt().coerceIn(0, 255)
            val rmsShort = maxRms.roundToInt().coerceIn(0, 32767)

            val out = ByteArray(5 + pcmBytes.size)
            out[0] = FRAME_TAG
            out[1] = flags.toByte()
            out[2] = probByte.toByte()
            out[3] = ((rmsShort ushr 8) and 0xFF).toByte()
            out[4] = (rmsShort and 0xFF).toByte()
            System.arraycopy(pcmBytes, 0, out, 5, pcmBytes.size)
            return out
        }
    }

    private data class BufferedFrame(
        val pcmBytes: ByteArray,
        val maxProb: Float,
        val maxRms: Double,
        val speakerPlaying: Boolean,
        val beepPlaying: Boolean
    )

    private val preRollQueue = ArrayDeque<BufferedFrame>(preRollFrames + 1)
    private val framePcmBuffer = ByteArrayOutputStream(VadConfig.WINDOW_SAMPLES * 2 * windowsPerFrame)

    private var accWindows = 0
    private var accMaxProb = 0.0f
    private var accMaxRms = 0.0
    private var accSpeakerPlaying = false
    private var accBeepPlaying = false

    private var dtxStreaming = false
    private var quietFrames = 0

    val isStreaming: Boolean
        get() = dtxStreaming

    fun reset() {
        preRollQueue.clear()
        framePcmBuffer.reset()
        accWindows = 0
        accMaxProb = 0.0f
        accMaxRms = 0.0
        accSpeakerPlaying = false
        accBeepPlaying = false
        val wasStreaming = dtxStreaming
        dtxStreaming = false
        quietFrames = 0
        model.resetState()
        if (wasStreaming) {
            onDtxIdle()
        }
    }

    fun feedWindow512(
        windowShorts: ShortArray,
        offset: Int = 0,
        speakerPlaying: Boolean = false,
        beepPlaying: Boolean = false
    ) {
        val pcmBytes = VadStreamProcessor.shortsToLittleEndianBytes(
            windowShorts,
            offset,
            VadConfig.WINDOW_SAMPLES
        )
        val rms = VadStreamProcessor.calculateDcFreeRms(
            windowShorts,
            offset,
            VadConfig.WINDOW_SAMPLES
        )
        val prob = model.processWindow512(windowShorts, offset)

        framePcmBuffer.write(pcmBytes)
        accMaxProb = max(accMaxProb, prob)
        accMaxRms = max(accMaxRms, rms)
        accSpeakerPlaying = accSpeakerPlaying || speakerPlaying
        accBeepPlaying = accBeepPlaying || beepPlaying
        accWindows++

        if (accWindows >= windowsPerFrame) {
            val completed = BufferedFrame(
                pcmBytes = framePcmBuffer.toByteArray(),
                maxProb = accMaxProb,
                maxRms = accMaxRms,
                speakerPlaying = accSpeakerPlaying,
                beepPlaying = accBeepPlaying
            )
            framePcmBuffer.reset()
            accWindows = 0
            accMaxProb = 0.0f
            accMaxRms = 0.0
            accSpeakerPlaying = false
            accBeepPlaying = false

            processCompletedFrame(completed)
        }
    }

    private fun processCompletedFrame(frame: BufferedFrame) {
        if (!dtxStreaming) {
            if (preRollQueue.size >= preRollFrames) {
                preRollQueue.removeFirst()
            }
            preRollQueue.addLast(frame)

            val shouldWake = frame.maxProb >= wakeProbThreshold || frame.maxRms >= wakeRmsThreshold
            if (shouldWake) {
                dtxStreaming = true
                quietFrames = 0
                var isFirstAfterWake = true
                while (preRollQueue.isNotEmpty()) {
                    val f = preRollQueue.removeFirst()
                    onAudioFrame(
                        encodeProtocolV3Frame(
                            pcmBytes = f.pcmBytes,
                            maxProb = f.maxProb,
                            maxRms = f.maxRms,
                            dtxReset = isFirstAfterWake,
                            speakerPlaying = f.speakerPlaying,
                            beepPlaying = f.beepPlaying
                        )
                    )
                    isFirstAfterWake = false
                }
            }
        } else {
            onAudioFrame(
                encodeProtocolV3Frame(
                    pcmBytes = frame.pcmBytes,
                    maxProb = frame.maxProb,
                    maxRms = frame.maxRms,
                    dtxReset = false,
                    speakerPlaying = frame.speakerPlaying,
                    beepPlaying = frame.beepPlaying
                )
            )

            val isQuiet = frame.maxProb < sleepProbThreshold && frame.maxRms < sleepRmsThreshold
            if (isQuiet) {
                quietFrames++
                if (quietFrames >= idleHangoverFrames) {
                    dtxStreaming = false
                    quietFrames = 0
                    preRollQueue.clear()
                    onDtxIdle()
                }
            } else {
                quietFrames = 0
            }
        }
    }
}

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
    private val onAudioFrame: (ByteArray) -> Unit = {},
    private val onDtxIdle: () -> Unit = {},
    private val useServerStreamMode: () -> Boolean = { false },
    private val checkSpeakerPlaying: () -> Boolean = { false },
    private val checkBeepPlaying: () -> Boolean = { false },
    private val checkIsMuted: () -> Boolean = { false }
) {
    companion object {
        val EXTERNAL_MIC_DEVICE_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_AUX_LINE
        )

        fun isExternalMicType(deviceType: Int): Boolean =
            deviceType in EXTERNAL_MIC_DEVICE_TYPES
    }

    private val sampleRate = VadConfig.SAMPLE_RATE
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var deviceCallback: AudioDeviceCallback? = null

    @Volatile
    private var isRunning = false
    @Volatile
    private var usingExternalMic = false
    @Volatile
    private var reopenAudioRecordRequested = false
    private var vadJob: Job? = null

    private var sileroEngine: SpeechProbabilityModel? = null
    private var dtxStreamer: DtxAudioFrameStreamer? = null
    private var processor: VadStreamProcessor? = null
    @Volatile
    private var lastMutedTime = 0L

    fun markPlaybackEndedNow() {
        lastMutedTime = System.currentTimeMillis()
    }

    private fun hasExternalMicConnected(): Boolean {
        val inputs = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS) ?: return false
        return inputs.any { it.isSource && isExternalMicType(it.type) }
    }

    @SuppressLint("MissingPermission")
    private fun openConfiguredAudioRecord(recordBufBytes: Int, externalMic: Boolean): AudioRecord? {
        releaseAudioRecordAndEffects()

        val primarySource =
            if (externalMic) {
                MediaRecorder.AudioSource.MIC
            } else {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }

        var rec = AudioRecord(
            primarySource,
            sampleRate,
            channelConfig,
            audioFormat,
            recordBufBytes
        )

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.w("VAD", "Primary AudioSource ($primarySource) init failed; falling back to MIC/DEFAULT...")
            rec.release()
            rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                recordBufBytes
            )
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            rec = AudioRecord(
                MediaRecorder.AudioSource.DEFAULT,
                sampleRate,
                channelConfig,
                audioFormat,
                recordBufBytes
            )
        }

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }

        if (!externalMic) {
            enableBuiltinAecAndNs(rec.audioSessionId)
        }

        usingExternalMic = externalMic
        val modeLabel = if (externalMic) "EXTERNAL_MIC (raw MIC)" else "BUILTIN_MIC (VOICE_COMMUNICATION + HW AEC)"
        Log.i("VAD", "🎙️ AudioRecord configured: $modeLabel")
        return rec
    }

    private fun enableBuiltinAecAndNs(sessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply {
                    enabled = true
                    Log.i("VAD", "AcousticEchoCanceler enabled (session=$sessionId)")
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = true
                    Log.i("VAD", "NoiseSuppressor enabled (session=$sessionId)")
                }
            }
        } catch (e: Exception) {
            Log.w("VAD", "Failed to attach hardware AEC/NS", e)
        }
    }

    private fun releaseAudioRecordAndEffects() {
        try {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        } catch (_: Exception) {
        }
        try {
            echoCanceler?.release()
        } catch (_: Exception) {
        }
        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        echoCanceler = null
        noiseSuppressor = null
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (isRunning) return

        val modelBytes = context.assets.open("silero_vad.onnx").use { it.readBytes() }
        val engine = SileroVadEngine(modelBytes)
        sileroEngine = engine

        val thinStreamer = DtxAudioFrameStreamer(
            model = engine,
            onAudioFrame = onAudioFrame,
            onDtxIdle = onDtxIdle
        )
        dtxStreamer = thinStreamer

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
            VadConfig.WINDOW_SAMPLES * 2 * 8
        )

        val initialExternal = hasExternalMicConnected()
        val initialRec = openConfiguredAudioRecord(recordBufBytes, initialExternal)
        if (initialRec == null) {
            Log.e("VAD", "AudioRecord initialization failed completely")
            engine.close()
            sileroEngine = null
            dtxStreamer = null
            processor = null
            return
        }
        audioRecord = initialRec
        reopenAudioRecordRequested = false

        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                val nowExternal = hasExternalMicConnected()
                if (nowExternal != usingExternalMic) {
                    Log.i("VAD", "🔌 Audio input device added -> scheduling dynamic switch (externalMic=$nowExternal)")
                    reopenAudioRecordRequested = true
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val nowExternal = hasExternalMicConnected()
                if (nowExternal != usingExternalMic) {
                    Log.i("VAD", "🔌 Audio input device removed -> scheduling dynamic switch (externalMic=$nowExternal)")
                    reopenAudioRecordRequested = true
                }
            }
        }
        deviceCallback = callback
        audioManager?.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))

        isRunning = true
        audioRecord?.startRecording()
        Log.i(
            "VAD",
            "🎙️ Silero VAD v5 started (Protocol v3 Full-Duplex DTX + Dynamic External/AEC Mic)"
        )

        vadJob = CoroutineScope(Dispatchers.IO).launch {
            val window = ShortArray(VadConfig.WINDOW_SAMPLES)
            var filled = 0
            var wasServerMode = false

            while (isRunning) {
                if (reopenAudioRecordRequested) {
                    reopenAudioRecordRequested = false
                    val wantExternal = hasExternalMicConnected()
                    if (wantExternal != usingExternalMic) {
                        val switched = openConfiguredAudioRecord(recordBufBytes, wantExternal)
                        if (switched != null) {
                            audioRecord = switched
                            switched.startRecording()
                            filled = 0
                            Log.i("VAD", "✅ Dynamically switched mic mode (externalMic=$wantExternal)")
                        }
                    }
                }

                val read = audioRecord?.read(window, filled, VadConfig.WINDOW_SAMPLES - filled) ?: -1
                if (read <= 0) {
                    delay(15)
                    continue
                }

                filled += read
                if (filled < VadConfig.WINDOW_SAMPLES) continue
                filled = 0

                val serverMode = useServerStreamMode()
                if (serverMode != wasServerMode) {
                    if (serverMode) {
                        streamProcessor.reset(abortActive = true)
                    } else {
                        thinStreamer.reset()
                    }
                    wasServerMode = serverMode
                }

                if (serverMode) {
                    // Protocol v3: Full-duplex always-on mic (never muted during Kitt's speech!)
                    thinStreamer.feedWindow512(
                        windowShorts = window,
                        offset = 0,
                        speakerPlaying = checkSpeakerPlaying(),
                        beepPlaying = checkBeepPlaying()
                    )
                } else {
                    val now = System.currentTimeMillis()
                    if (checkIsMuted()) {
                        lastMutedTime = now
                        streamProcessor.reset(abortActive = true)
                        continue
                    }

                    // 再生終了直後の残響（エコー）を拾わないように 600ms 待機 (v2 fallback only)
                    if (now - lastMutedTime < VadConfig.POST_PLAYBACK_MUTE_GUARD_MS) {
                        continue
                    }

                    val hitMaxCut = streamProcessor.feedWindow512(window, 0)
                    if (hitMaxCut) {
                        lastMutedTime = System.currentTimeMillis()
                        Log.w("VAD", "Max speech duration (20s) reached; forced commit & cooldown.")
                    }
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        reopenAudioRecordRequested = false
        deviceCallback?.let { cb ->
            try {
                audioManager?.unregisterAudioDeviceCallback(cb)
            } catch (_: Exception) {
            }
        }
        deviceCallback = null

        vadJob?.cancel()
        vadJob = null
        dtxStreamer?.reset()
        dtxStreamer = null
        processor?.reset(abortActive = true)
        processor = null

        releaseAudioRecordAndEffects()
        try {
            sileroEngine?.close()
        } catch (e: Exception) {
            Log.e("VAD", "Error closing SileroVAD", e)
        }
        sileroEngine = null
        Log.i("VAD", "Recording stopped")
    }
}
