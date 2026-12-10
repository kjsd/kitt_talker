package org.kandj.kitt_talker

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Protocol v2 binary PCM codec & ultra-low-latency `AudioTrack` (`MODE_STREAM`) player for `kitt_talker`.
 *
 * Wire framing (`GET /kitts/:id/ws?v=2`):
 * - Upstream (`0x01`):  `<<0x01, seq::unsigned-big-32, pcm_s16le::binary>>`
 * - Downstream (`0x02`): `<<0x02, chunk_index::unsigned-big-32, sample_rate::unsigned-big-32, pcm_s16le::binary>>`
 */
class StreamingAudioPlayer(
    private val onPlaybackStarted: () -> Unit = {},
    private val onPlaybackCompleted: () -> Unit = {}
) {
    data class PcmSubChunk(
        val chunkIndex: Int,
        val sampleRate: Int,
        val pcmData: ByteArray,
        val pcmOffset: Int,
        val pcmLength: Int
    )

    companion object {
        const val UPSTREAM_TAG_PCM: Byte = 0x01
        const val DOWNSTREAM_TAG_PCM: Byte = 0x02
        const val UPSTREAM_TAG_DTX_FRAME: Byte = 0x03
        const val DEFAULT_SAMPLE_RATE = 44100
        private const val WRITE_SLICE_BYTES = 4096

        /**
         * Encodes upstream `0x01` binary PCM frame: `[0x01, seq:u32be, pcm_s16le...]`.
         */
        fun encodeUpstreamPcmFrame(seq: Int, pcmData: ByteArray): ByteArray {
            val evenLen = pcmData.size - (pcmData.size and 1)
            val frame = ByteArray(5 + evenLen)
            ByteBuffer.wrap(frame, 0, 5).order(ByteOrder.BIG_ENDIAN).apply {
                put(UPSTREAM_TAG_PCM)
                putInt(seq)
            }
            if (evenLen > 0) {
                System.arraycopy(pcmData, 0, frame, 5, evenLen)
            }
            return frame
        }

        /**
         * Parses downstream `0x02` binary PCM frame:
         * `[0x02, chunk_index:u32be, sample_rate:u32be, pcm_s16le...]`.
         */
        fun parseDownstreamPcmFrame(frame: ByteArray): PcmSubChunk? {
            if (frame.size <= 9 || frame[0] != DOWNSTREAM_TAG_PCM) return null
            val header = ByteBuffer.wrap(frame, 1, 8).order(ByteOrder.BIG_ENDIAN)
            val chunkIndex = header.int
            val rawSr = header.int
            val sampleRate = if (rawSr in 8000..96000) rawSr else DEFAULT_SAMPLE_RATE
            val rawLen = frame.size - 9
            val evenLen = rawLen - (rawLen and 1)
            if (evenLen <= 0) return null

            return PcmSubChunk(
                chunkIndex = chunkIndex,
                sampleRate = sampleRate,
                pcmData = frame,
                pcmOffset = 9,
                pcmLength = evenLen
            )
        }
    }

    private val audioQueue = LinkedBlockingQueue<PcmSubChunk>()
    private val streamComplete = AtomicBoolean(false)

    private var audioTrack: AudioTrack? = null
    private var currentSampleRate = DEFAULT_SAMPLE_RATE
    private var framesWrittenSinceStart = 0L
    private var playJob: Job? = null
    @Volatile
    private var playing = false
    @Volatile
    private var writingOrDraining = false
    @Volatile
    private var lastOutputEndedAtMs = 0L

    fun isPlaying(): Boolean = playing

    fun isWritingOrDrainingPcm(): Boolean =
        writingOrDraining ||
            (playing && audioQueue.isNotEmpty()) ||
            (System.currentTimeMillis() - lastOutputEndedAtMs) < 300L

    fun isActiveOrQueued(): Boolean = playing || audioQueue.isNotEmpty()

    fun markTurnStarted() {
        streamComplete.set(false)
    }

    fun markStreamComplete() {
        streamComplete.set(true)
    }

    @Synchronized
    fun enqueueSubChunk(chunk: PcmSubChunk) {
        if (chunk.pcmLength <= 0) return
        audioQueue.offer(chunk)
        if (!playing) {
            startPlaybackLoop()
        }
    }

    @Synchronized
    fun interrupt() {
        audioQueue.clear()
        streamComplete.set(true)
        playJob?.cancel()
        playJob = null
        playing = false
        writingOrDraining = false
        framesWrittenSinceStart = 0L
        try {
            audioTrack?.pause()
            audioTrack?.flush()
        } catch (e: Exception) {
            Log.e("StreamingAudio", "Error interrupting AudioTrack", e)
        }
    }

    @Synchronized
    fun release() {
        interrupt()
        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }
        audioTrack = null
    }

    private fun ensureAudioTrack(sampleRate: Int): AudioTrack {
        val existing = audioTrack
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED && currentSampleRate == sampleRate) {
            return existing
        }

        try {
            existing?.release()
        } catch (_: Exception) {
        }

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuf, WRITE_SLICE_BYTES * 2)

        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = created
        currentSampleRate = sampleRate
        framesWrittenSinceStart = 0L
        return created
    }

    private fun startPlaybackLoop() {
        if (playing) return
        playing = true
        onPlaybackStarted()

        playJob = CoroutineScope(Dispatchers.IO).launch {
            var activeTrack: AudioTrack? = null
            try {
                var idleWaitMs = 0L
                while (isActive && playing) {
                    val chunk = audioQueue.poll(60, TimeUnit.MILLISECONDS)
                    if (chunk == null) {
                        if (streamComplete.get() && audioQueue.isEmpty()) {
                            // Drain remaining hardware buffer (~50-200ms) so the final syllable isn't clipped
                            writingOrDraining = true
                            drainHardwareBuffer(activeTrack)
                            writingOrDraining = false
                            lastOutputEndedAtMs = System.currentTimeMillis()
                            break
                        }
                        if (writingOrDraining) {
                            lastOutputEndedAtMs = System.currentTimeMillis()
                        }
                        writingOrDraining = false
                        idleWaitMs += 60L
                        if (idleWaitMs >= 15_000L) {
                            Log.w("StreamingAudio", "Timed out waiting for remaining PCM chunks (15s)")
                            break
                        }
                        continue
                    }

                    idleWaitMs = 0L
                    val track = synchronized(this@StreamingAudioPlayer) {
                        ensureAudioTrack(chunk.sampleRate)
                    }
                    if (activeTrack !== track || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        framesWrittenSinceStart = 0L
                        track.play()
                        activeTrack = track
                    }

                    var cursor = chunk.pcmOffset
                    val end = chunk.pcmOffset + chunk.pcmLength
                    writingOrDraining = true
                    while (cursor < end && isActive && playing) {
                        val slice = minOf(WRITE_SLICE_BYTES, end - cursor)
                        val written = track.write(chunk.pcmData, cursor, slice)
                        if (written <= 0) break
                        cursor += written
                        framesWrittenSinceStart += (written / 2)
                    }
                }
            } catch (e: Exception) {
                Log.e("StreamingAudio", "Error in PCM playback loop", e)
            } finally {
                if (writingOrDraining) {
                    lastOutputEndedAtMs = System.currentTimeMillis()
                }
                playing = false
                writingOrDraining = false
                framesWrittenSinceStart = 0L
                try {
                    activeTrack?.pause()
                    activeTrack?.flush()
                } catch (_: Exception) {
                }
                if (isActive) {
                    onPlaybackCompleted()
                }
            }
        }
    }

    private suspend fun drainHardwareBuffer(track: AudioTrack?) {
        if (track == null || framesWrittenSinceStart <= 0L) return
        var waitedMs = 0L
        while (waitedMs < 500L) {
            val head = try {
                track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (_: Exception) {
                break
            }
            if (head >= framesWrittenSinceStart) break
            delay(15L)
            waitedMs += 15L
        }
    }
}
