package org.kandj.kitt_talker

/**
 * Classroom-tuned Silero VAD v5 & near-field acoustic gate constants for `kitt_talker`.
 * Centralized in a single object so field tuning at Higashishirakawa programming class is effortless.
 */
object VadConfig {
    const val SAMPLE_RATE = 16000
    const val WINDOW_SAMPLES = 512                      // 32ms per window @ 16kHz

    // Silero VAD v5 neural voice probability hysteresis
    const val START_PROB_THRESHOLD = 0.62f
    const val END_PROB_THRESHOLD = 0.40f

    // DC-free 2-stage near-field distance gate:
    // - START_RMS_FLOOR (700.0 ≈ -33.4 dBFS): responds only to voices close to the mic, ignoring adjacent tables.
    // - CONTINUE_RMS_FLOOR (300.0 ≈ -40.7 dBFS): prevents background classroom chatter from holding the mic open.
    const val START_RMS_FLOOR = 700.0
    const val CONTINUE_RMS_FLOOR = 300.0

    // Pre-roll & transient mechanical/desk-tap rejection:
    const val PRE_ROLL_WINDOWS = 12                     // 384ms (7 onset + 5 trigger windows: zero initial consonant clipping)
    const val START_TRIGGER_WINDOWS = 5                 // 160ms continuous voiced windows to start
    const val MIN_TOTAL_VOICED_WINDOWS = 10             // 320ms minimum voiced speech (drops desk taps & mBot2 gear clicks)

    // Classroom Dynamic 2-Stage Silence Tail (centered around 850ms baseline):
    // - Short commands (< 1.22s voiced, e.g. "止まれ！", "右！"): 608ms (19 windows) for snappy robot response.
    // - Multi-clause programming instructions (>= 1.22s voiced): 864ms (27 windows) so children can pause & think.
    const val SHORT_SILENCE_TAIL_WINDOWS = 19           // 608ms
    const val LONG_SILENCE_TAIL_WINDOWS = 27            // 864ms
    const val LONG_UTTERANCE_VOICED_WINDOWS = 38        // 1,216ms

    // Hard safety cap against continuous venue announcements / loud music
    const val MAX_SPEECH_WINDOWS = 625                  // 20,000ms (20.0s)

    // Upstream binary WebSocket bucket-relay cadence
    const val WINDOWS_PER_STREAM_CHUNK = 3              // 96ms (3,072 bytes) per 0x01 frame

    // Echo / room reverb mute guards
    const val POST_PLAYBACK_MUTE_GUARD_MS = 600L        // 600ms after Kitt finishes speaking
    const val SEND_BEEP_MUTE_GUARD_MS = 350L            // 350ms while the 150ms ACK beep plays
    const val ERROR_BEEP_MUTE_GUARD_MS = 850L           // 850ms while the double NACK error beep plays
}
