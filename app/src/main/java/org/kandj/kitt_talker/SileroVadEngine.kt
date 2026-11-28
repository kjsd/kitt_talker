package org.kandj.kitt_talker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.FloatBuffer

/**
 * Lightweight Silero VAD v5 ONNX inference engine (16kHz, 512-sample = 32ms windows).
 *
 * Tensor signature (`assets/silero_vad.onnx`):
 *  - `input`:  float32 [1, 576] (64 trailing context samples + 512 new samples)
 *  - `state`:  float32 [2, 1, 128]
 *  - `sr`:     int64 scalar [] (`16000L`)
 *  - `output`: float32 [1, 1] (voice probability 0.0..1.0)
 *  - `stateN`: float32 [2, 1, 128]
 */
interface SpeechProbabilityModel : Closeable {
    fun processWindow512(samples512: ShortArray, offset: Int = 0): Float
    fun resetState()
}

class SileroVadEngine(
    modelBytes: ByteArray,
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
) : SpeechProbabilityModel {

    companion object {
        const val SAMPLE_RATE = 16000L
        const val WINDOW_SAMPLES = VadConfig.WINDOW_SAMPLES
        const val CONTEXT_SAMPLES = 64
        private const val INPUT_SAMPLES = CONTEXT_SAMPLES + WINDOW_SAMPLES
        private const val STATE_SIZE = 2 * 1 * 128
    }

    private val session: OrtSession
    private val srTensor: OnnxTensor

    private val stateArray = FloatArray(STATE_SIZE)
    private val contextBuffer = FloatArray(CONTEXT_SAMPLES)
    private val combinedInput = FloatArray(INPUT_SAMPLES)

    private val inputShape = longArrayOf(1L, INPUT_SAMPLES.toLong())
    private val stateShape = longArrayOf(2L, 1L, 128L)

    init {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        session = env.createSession(modelBytes, opts)
        srTensor = OnnxTensor.createTensor(env, SAMPLE_RATE)
    }

    @Synchronized
    override fun processWindow512(samples512: ShortArray, offset: Int): Float {
        require(samples512.size - offset >= WINDOW_SAMPLES) {
            "Expected at least $WINDOW_SAMPLES samples, got ${samples512.size - offset}"
        }

        System.arraycopy(contextBuffer, 0, combinedInput, 0, CONTEXT_SAMPLES)
        val invScale = 1.0f / 32768.0f
        for (i in 0 until WINDOW_SAMPLES) {
            combinedInput[CONTEXT_SAMPLES + i] = samples512[offset + i] * invScale
        }

        val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(combinedInput), inputShape)
        val stateTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(stateArray), stateShape)

        try {
            val inputs = mapOf(
                "input" to inputTensor,
                "state" to stateTensor,
                "sr" to srTensor
            )

            session.run(inputs).use { results ->
                val outTensor = results.get(0) as OnnxTensor
                val prob = outTensor.floatBuffer.get(0)

                val nextStateTensor = results.get(1) as OnnxTensor
                val stateBuf = nextStateTensor.floatBuffer
                stateBuf.rewind()
                stateBuf.get(stateArray)

                System.arraycopy(
                    combinedInput,
                    INPUT_SAMPLES - CONTEXT_SAMPLES,
                    contextBuffer,
                    0,
                    CONTEXT_SAMPLES
                )

                return prob
            }
        } finally {
            inputTensor.close()
            stateTensor.close()
        }
    }

    @Synchronized
    override fun resetState() {
        stateArray.fill(0f)
        contextBuffer.fill(0f)
    }

    @Synchronized
    override fun close() {
        try {
            srTensor.close()
        } catch (_: Exception) {
        }
        try {
            session.close()
        } catch (_: Exception) {
        }
    }
}
