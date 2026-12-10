package org.kandj.kitt_talker

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

class RealtimeVoiceUnitTest {

    private class FakeProbabilityModel(var prob: Float = 0.0f) : SpeechProbabilityModel {
        override fun processWindow512(samples512: ShortArray, offset: Int): Float = prob
        override fun resetState() {}
        override fun close() {}
    }

    private fun sineWindow(amplitude: Int): ShortArray {
        val out = ShortArray(VadConfig.WINDOW_SAMPLES)
        for (i in out.indices) {
            out[i] = (amplitude * sin(i * 0.25)).toInt().toShort()
        }
        return out
    }

    @Test
    fun sileroVadOnnxAssetLoadsAndRunsInference() {
        val assetFile = File("src/main/assets/silero_vad.onnx")
        assertTrue("silero_vad.onnx must exist in src/main/assets", assetFile.exists())

        SileroVadEngine(assetFile.readBytes()).use { engine ->
            val silence = ShortArray(VadConfig.WINDOW_SAMPLES)
            val p = engine.processWindow512(silence)
            assertTrue("Silence probability should be in [0, 1], got $p", p in 0.0f..1.0f)
            assertTrue("Digital silence should have low voice probability, got $p", p < 0.2f)
        }
    }

    @Test
    fun nearFieldGateRejectsDistantClassroomChatterBelowRms700() {
        val model = FakeProbabilityModel(prob = 0.92f)
        var started = false

        val processor = VadStreamProcessor(
            model = model,
            onSpeechStarted = { started = true }
        )

        // Amplitude 500 -> RMS ~353 (< 700.0 START_RMS_FLOOR): even with 0.92 neural prob, distant voice is ignored!
        val distantVoice = sineWindow(amplitude = 500)
        repeat(20) {
            processor.feedWindow512(distantVoice)
        }
        assertFalse("Distant voice below RMS 700 must not trigger speech start", started)
    }

    @Test
    fun transientDeskBumpUnder320msAbortsInsteadOfCommitting() {
        val model = FakeProbabilityModel(prob = 0.90f)
        var startedCount = 0
        var endedCount = 0
        var abortedCount = 0

        val processor = VadStreamProcessor(
            model = model,
            onSpeechStarted = { startedCount++ },
            onSpeechEnded = { endedCount++ },
            onSpeechAborted = { abortedCount++ }
        )

        val loudNearVoice = sineWindow(amplitude = 2_000) // RMS ~1414 >= 700
        val silence = ShortArray(VadConfig.WINDOW_SAMPLES)

        // 6 voiced windows = 192ms (>= 5 start trigger, < 10 min total voiced!)
        repeat(6) { processor.feedWindow512(loudNearVoice) }
        assertEquals(1, startedCount)

        model.prob = 0.01f
        repeat(VadConfig.SHORT_SILENCE_TAIL_WINDOWS) { processor.feedWindow512(silence) }

        assertEquals(0, endedCount)
        assertEquals(1, abortedCount)
    }

    @Test
    fun dynamicTwoStageSilenceTailUses608msForShortCommandAnd864msForLongInstruction() {
        val model = FakeProbabilityModel(prob = 0.90f)
        val committedWavs = mutableListOf<ByteArray>()
        val streamedChunks = mutableListOf<ByteArray>()

        val processor = VadStreamProcessor(
            model = model,
            onSpeechStarted = {},
            onSpeechChunk = { streamedChunks.add(it) },
            onSpeechEnded = { committedWavs.add(it) }
        )

        val nearVoice = sineWindow(amplitude = 2_200)
        val silence = ShortArray(VadConfig.WINDOW_SAMPLES)

        // 1. Short command ("止まれ！" = 15 windows = 480ms < 1.22s): commits at 19 silence windows (608ms)
        repeat(15) { processor.feedWindow512(nearVoice) }
        model.prob = 0.02f
        repeat(18) { processor.feedWindow512(silence) }
        assertEquals("Should still be open at 18 silence windows", 0, committedWavs.size)
        processor.feedWindow512(silence) // 19th window (608ms)
        assertEquals("Should commit at 19th silence window (608ms)", 1, committedWavs.size)
        assertTrue(streamedChunks.isNotEmpty())

        // 2. Long instruction (>= 38 voiced windows = 1.22s): stays open past 19 windows and commits at 27 (864ms)!
        model.prob = 0.90f
        repeat(40) { processor.feedWindow512(nearVoice) }
        model.prob = 0.02f
        repeat(20) { processor.feedWindow512(silence) }
        assertEquals("Long utterance must NOT split at 20 silence windows (640ms)", 1, committedWavs.size)
        repeat(7) { processor.feedWindow512(silence) } // reaches 27 windows (864ms)
        assertEquals("Long utterance commits cleanly at 27th silence window (864ms)", 2, committedWavs.size)
    }

    @Test
    fun binaryProtocolV2CodecEncodesUpstream0x01AndParsesDownstream0x02() {
        val rawPcm = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val upFrame = StreamingAudioPlayer.encodeUpstreamPcmFrame(seq = 7, pcmData = rawPcm)

        assertEquals(0x01.toByte(), upFrame[0])
        assertEquals(7, ByteBuffer.wrap(upFrame, 1, 4).order(ByteOrder.BIG_ENDIAN).int)
        assertArrayEquals(rawPcm, upFrame.copyOfRange(5, upFrame.size))

        val downBuf = ByteBuffer.allocate(9 + rawPcm.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(0x02.toByte())
            putInt(3)
            putInt(44100)
            put(rawPcm)
        }.array()

        val parsed = StreamingAudioPlayer.parseDownstreamPcmFrame(downBuf)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.chunkIndex)
        assertEquals(44100, parsed.sampleRate)
        assertEquals(4, parsed.pcmLength)
        assertArrayEquals(rawPcm, parsed.pcmData.copyOfRange(parsed.pcmOffset, parsed.pcmOffset + parsed.pcmLength))

        // Invalid tag must return null
        assertNull(StreamingAudioPlayer.parseDownstreamPcmFrame(upFrame))
    }

    @Test
    fun dtxAudioFrameStreamerEncodes0x03FramesWithPreRollSpeakerAndBeepFlags() {
        val model = FakeProbabilityModel(prob = 0.05f)
        val emittedFrames = mutableListOf<ByteArray>()
        var dtxIdleCount = 0

        val streamer = DtxAudioFrameStreamer(
            model = model,
            onAudioFrame = { emittedFrames.add(it) },
            onDtxIdle = { dtxIdleCount++ },
            preRollFrames = 3,
            idleHangoverFrames = 2
        )

        val silence = ShortArray(VadConfig.WINDOW_SAMPLES)
        val voice = sineWindow(amplitude = 1_500)

        // 1. Dead silence stays asleep (0 frames emitted)
        repeat(6) { streamer.feedWindow512(silence) }
        assertEquals(0, emittedFrames.size)
        assertFalse(streamer.isStreaming)

        // 2. Wake with speakerPlaying=true and beepPlaying=true -> flushes pre-roll with dtx_reset on first frame!
        model.prob = 0.85f
        repeat(3) {
            streamer.feedWindow512(voice, speakerPlaying = true, beepPlaying = true)
        }
        assertTrue(streamer.isStreaming)
        assertEquals(3, emittedFrames.size)

        val first = emittedFrames[0]
        assertEquals(DtxAudioFrameStreamer.FRAME_TAG, first[0])
        assertTrue((first[1].toInt() and DtxAudioFrameStreamer.FLAG_DTX_RESET) != 0)

        val last = emittedFrames.last()
        assertEquals(DtxAudioFrameStreamer.FRAME_TAG, last[0])
        assertEquals(0, last[1].toInt() and DtxAudioFrameStreamer.FLAG_DTX_RESET)
        assertTrue((last[1].toInt() and DtxAudioFrameStreamer.FLAG_SPEAKER_PLAYING) != 0)
        assertTrue((last[1].toInt() and DtxAudioFrameStreamer.FLAG_BEEP_PLAYING) != 0)
        assertTrue((last[2].toInt() and 0xFF) > 200)

        // 3. Return to silence for idleHangoverFrames -> emits audio_dtx_idle!
        model.prob = 0.02f
        repeat(6) { streamer.feedWindow512(silence) }
        assertFalse(streamer.isStreaming)
        assertEquals(1, dtxIdleCount)
    }

    @Test
    fun externalMicDeviceClassifierDistinguishesExternalMicsFromBuiltinMic() {
        assertTrue(VoiceActivityDetector.isExternalMicType(android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertTrue(VoiceActivityDetector.isExternalMicType(android.media.AudioDeviceInfo.TYPE_USB_HEADSET))
        assertTrue(VoiceActivityDetector.isExternalMicType(android.media.AudioDeviceInfo.TYPE_USB_DEVICE))
        assertTrue(VoiceActivityDetector.isExternalMicType(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertFalse(VoiceActivityDetector.isExternalMicType(android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertFalse(VoiceActivityDetector.isExternalMicType(android.media.AudioDeviceInfo.TYPE_TELEPHONY))
    }
}
