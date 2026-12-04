package com.example.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import com.example.vehicle.VehicleState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Snapshot of vehicle audio parameters passed lock-free to the real-time synthesizer.
 */
data class SynthAudioState(
    val rpmNormalized: Float = 0.14f,
    val throttle: Float = 0f,
    val brake: Float = 0f,
    val speedMetersPerSecond: Float = 0f,
    val lateralSlip: Float = 0f,
    val brakeSlip: Float = 0f,
    val isOnAsphalt: Boolean = true,
    val isReversing: Boolean = false
)

/**
 * 100% Commercial-Safe Procedural Motorsport Audio Synthesizer.
 *
 * Generates zero-external-asset real-time PCM audio via a dedicated low-latency [AudioTrack]
 * thread using a multi-layered physical synthesis model:
 * - Engine ignition crank + flare sequence on startup/reset
 * - 6.5L V12 harmonic bank (3rd sub-growl, 6th firing fundamental, 12th/18th exhaust scream)
 *   with throttle-load waveshaping and overrun decel crackles
 * - 7-speed ISR upshift torque-cut bark
 * - Reverse gear straight-cut transmission whine
 * - Dual-band tire squeal on asphalt + gravel pebble rumble off-track
 * - Speed-scaled aerodynamic wind rush & barrier impact thump/scrape
 */
class VehicleAudioEngine {

    companion object {
        const val SAMPLE_RATE = 44_100
        private const val CHUNK_SAMPLES = 735 // ~16.6ms (60Hz frame-aligned)
        private const val TWO_PI = (2.0 * PI).toFloat()
    }

    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val masterVolumeBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0.85f))

    // Lock-free telemetry atomics
    private val rpmBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0.14f))
    private val throttleBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))
    private val brakeBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))
    private val speedBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))
    private val latSlipBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))
    private val brakeSlipBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))
    private val onAsphaltFlag = AtomicBoolean(true)
    private val reversingFlag = AtomicBoolean(false)

    // One-shot trigger atomics (read & cleared by synth)
    private val shiftTrigger = AtomicBoolean(false)
    private val ignitionTimerSamples = AtomicInteger((SAMPLE_RATE * 0.95f).toInt())
    private val impactAmplitudeBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))

    private var audioThread: Thread? = null

    val synthKernel = ProceduralSynthKernel()

    var isMuted: Boolean
        get() = muted.get()
        set(value) {
            muted.set(value)
        }

    var masterVolume: Float
        get() = java.lang.Float.intBitsToFloat(masterVolumeBits.get())
        set(value) {
            masterVolumeBits.set(java.lang.Float.floatToRawIntBits(value.coerceIn(0f, 1f)))
        }

    fun start() {
        if (running.getAndSet(true)) return
        paused.set(false)
        val t = Thread(::audioLoop, "RacingAudioSynth")
        audioThread = t
        t.start()
    }

    fun pause() {
        paused.set(true)
    }

    fun resume() {
        paused.set(false)
    }

    fun triggerIgnition() {
        ignitionTimerSamples.set((SAMPLE_RATE * 0.95f).toInt())
    }

    fun updateTelemetry(state: VehicleState) {
        rpmBits.set(java.lang.Float.floatToRawIntBits(state.engineRpmNormalized))
        throttleBits.set(java.lang.Float.floatToRawIntBits(state.throttleInput))
        brakeBits.set(java.lang.Float.floatToRawIntBits(max(state.frontBrakeInput, state.rearBrakeInput)))
        speedBits.set(java.lang.Float.floatToRawIntBits(state.speedMetersPerSecond))
        latSlipBits.set(java.lang.Float.floatToRawIntBits(state.lateralSlipNormalized))
        brakeSlipBits.set(java.lang.Float.floatToRawIntBits(state.brakeSlipNormalized))
        onAsphaltFlag.set(state.isOnAsphalt)
        reversingFlag.set(state.isReversing)

        if (state.gearShiftJustTriggered) {
            shiftTrigger.set(true)
        }
        if (state.collisionImpulse > 0.05f) {
            val cur = java.lang.Float.intBitsToFloat(impactAmplitudeBits.get())
            if (state.collisionImpulse > cur) {
                impactAmplitudeBits.set(java.lang.Float.floatToRawIntBits(state.collisionImpulse.coerceIn(0f, 1f)))
            }
        }
    }

    fun release() {
        if (!running.getAndSet(false)) return
        try {
            audioThread?.join(250L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        audioThread = null
    }

    private fun audioLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Throwable) {
        }

        val minBufBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 4)

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBufBytes)
                .build()
        } catch (_: Throwable) {
            running.set(false)
            return
        }

        val pcmBuffer = ShortArray(CHUNK_SAMPLES)
        try {
            track.play()
            while (running.get()) {
                if (paused.get()) {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                    }
                    Thread.sleep(24L)
                    continue
                }
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }

                val vol = if (muted.get()) 0f else java.lang.Float.intBitsToFloat(masterVolumeBits.get())
                val igLeft = ignitionTimerSamples.getAndUpdate { cur -> (cur - CHUNK_SAMPLES).coerceAtLeast(0) }
                val doShift = shiftTrigger.getAndSet(false)
                val imp = java.lang.Float.intBitsToFloat(
                    impactAmplitudeBits.getAndSet(java.lang.Float.floatToRawIntBits(0f))
                )

                val snapshot = SynthAudioState(
                    rpmNormalized = java.lang.Float.intBitsToFloat(rpmBits.get()),
                    throttle = java.lang.Float.intBitsToFloat(throttleBits.get()),
                    brake = java.lang.Float.intBitsToFloat(brakeBits.get()),
                    speedMetersPerSecond = java.lang.Float.intBitsToFloat(speedBits.get()),
                    lateralSlip = java.lang.Float.intBitsToFloat(latSlipBits.get()),
                    brakeSlip = java.lang.Float.intBitsToFloat(brakeSlipBits.get()),
                    isOnAsphalt = onAsphaltFlag.get(),
                    isReversing = reversingFlag.get()
                )

                synthKernel.renderBlock(
                    out = pcmBuffer,
                    count = CHUNK_SAMPLES,
                    state = snapshot,
                    volume = vol,
                    ignitionRemainingSamples = igLeft,
                    shiftTriggered = doShift,
                    impactImpulse = imp
                )

                track.write(pcmBuffer, 0, CHUNK_SAMPLES)
            }
        } catch (_: Throwable) {
        } finally {
            try {
                track.pause()
                track.flush()
                track.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Pure-JVM DSP synthesizer kernel (decoupled from Android AudioTrack for deterministic unit testing).
     */
    class ProceduralSynthKernel {
        private var smoothedRpm = 0.14f
        private var smoothedThrottle = 0f
        private var smoothedSlip = 0f
        private var smoothedSpeed = 0f

        private var enginePhase = 0f
        private var revPhase = 0f
        private var squealPhaseA = 0f
        private var squealPhaseB = 0f
        private var impactPhase = 0f

        private var shiftCutTimer = 0
        private var impactEnv = 0f
        private var noiseState = 0x5A17C3B1
        private var lowPassGravel = 0f
        private var lowPassWind = 0f

        fun renderBlock(
            out: ShortArray,
            count: Int,
            state: SynthAudioState,
            volume: Float,
            ignitionRemainingSamples: Int = 0,
            shiftTriggered: Boolean = false,
            impactImpulse: Float = 0f
        ) {
            if (volume <= 0.001f) {
                for (i in 0 until count) out[i] = 0
                return
            }

            if (shiftTriggered) {
                shiftCutTimer = (SAMPLE_RATE * 0.055f).toInt()
            }
            if (impactImpulse > impactEnv) {
                impactEnv = impactImpulse
            }

            val invSr = 1f / SAMPLE_RATE.toFloat()
            val absSpeed = abs(state.speedMetersPerSecond)
            val totalSlip = max(state.lateralSlip, state.brakeSlip).coerceIn(0f, 1f)

            for (i in 0 until count) {
                // Smooth control signals per sample to eliminate zipper artifacts
                smoothedRpm += (state.rpmNormalized - smoothedRpm) * 0.0018f
                smoothedThrottle += (state.throttle - smoothedThrottle) * 0.0022f
                smoothedSlip += (totalSlip - smoothedSlip) * 0.0025f
                smoothedSpeed += (absSpeed - smoothedSpeed) * 0.0015f

                // Handle startup ignition crank -> rev flare -> settle
                val igSample = (ignitionRemainingSamples - i).coerceAtLeast(0)
                var effectiveRpm = smoothedRpm
                var crankPulse = 0f
                if (igSample > 0) {
                    val elapsedSec = ((SAMPLE_RATE * 0.95f) - igSample) * invSr
                    if (elapsedSec < 0.42f) {
                        // Rhythmic starter motor compression pulses (~7.5 Hz)
                        val crankOsc = sin(TWO_PI * 7.5f * elapsedSec)
                        crankPulse = (crankOsc * 0.25f + nextWhiteNoise() * 0.06f)
                        effectiveRpm = 0.07f + crankOsc * 0.025f
                    } else {
                        // Flare to 4800 RPM then settle smoothly
                        val flareT = ((elapsedSec - 0.42f) / 0.53f).coerceIn(0f, 1f)
                        val flareBell = sin(flareT * PI.toFloat())
                        effectiveRpm = max(smoothedRpm, 0.14f + flareBell * 0.42f)
                    }
                }

                // Engine RPM -> V12 harmonic synthesis (950 RPM idle .. 8500 RPM redline)
                val rpmHz = (950f + effectiveRpm.coerceIn(0f, 1f) * 7550f) / 60f
                val fundHz = rpmHz * 3.0f // 6 firing pulses per 2 rev -> 3x crank order
                enginePhase += fundHz * invSr
                if (enginePhase >= 1f) enginePhase -= 1f

                val p1 = enginePhase * TWO_PI
                val hHalf = sin(p1 * 0.5f) * 0.30f
                val h1 = sin(p1) * 0.52f
                val h2 = sin(p1 * 2.0f) * (0.34f + 0.18f * smoothedThrottle)
                val h3 = sin(p1 * 3.0f) * (0.16f + 0.22f * effectiveRpm)
                val h4 = sin(p1 * 4.0f) * (0.08f + 0.16f * smoothedThrottle * effectiveRpm)
                val inductionNoise = nextWhiteNoise() * (0.04f + 0.11f * smoothedThrottle) * effectiveRpm

                var engineSample = tanh((hHalf + h1 + h2 + h3 + h4 + inductionNoise) * (1.15f + smoothedThrottle * 0.75f))

                // ISR Upshift Ignition Cut & Exhaust Pop
                if (shiftCutTimer > 0) {
                    val popNoise = nextWhiteNoise() * 0.22f
                    engineSample = engineSample * 0.28f + popNoise
                    shiftCutTimer--
                } else if (smoothedThrottle < 0.08f && effectiveRpm > 0.45f && igSample == 0) {
                    // Subtle exhaust overrun burble on off-throttle decel
                    val burble = if ((noiseState and 0x7FF) < 18) nextWhiteNoise() * 0.24f else 0f
                    engineSample += burble
                }

                val engineGain = 0.30f + 0.22f * smoothedThrottle + 0.12f * effectiveRpm
                var mix = engineSample * engineGain + crankPulse

                // Reverse gear straight-cut gearbox whine
                if (state.isReversing && smoothedSpeed > 0.5f) {
                    val whineHz = 260f + (smoothedSpeed / 14.5f).coerceIn(0f, 1f) * 780f
                    revPhase += whineHz * invSr
                    if (revPhase >= 1f) revPhase -= 1f
                    mix += sin(revPhase * TWO_PI) * 0.11f
                }

                // Tire Squeal (asphalt) OR Gravel/Dirt Rumble (off-road)
                if (state.isOnAsphalt) {
                    if (smoothedSlip > 0.16f) {
                        val squealLevel = ((smoothedSlip - 0.16f) / 0.84f).coerceIn(0f, 1f)
                        val pitchShift = 1f + smoothedSlip * 0.16f
                        squealPhaseA += 690f * pitchShift * invSr
                        squealPhaseB += 1165f * pitchShift * invSr
                        if (squealPhaseA >= 1f) squealPhaseA -= 1f
                        if (squealPhaseB >= 1f) squealPhaseB -= 1f
                        val scrub = sin(squealPhaseA * TWO_PI) * 0.55f +
                            sin(squealPhaseB * TWO_PI) * 0.45f +
                            nextWhiteNoise() * 0.22f
                        mix += scrub * squealLevel * 0.24f
                    }
                } else if (smoothedSpeed > 1.8f) {
                    val gravelNorm = (smoothedSpeed / 25f).coerceIn(0f, 1f)
                    val white = nextWhiteNoise()
                    lowPassGravel += (white - lowPassGravel) * 0.09f
                    mix += lowPassGravel * gravelNorm * 0.34f
                }

                // Aerodynamic Wind Rush at speed
                if (smoothedSpeed > 14f) {
                    val windNorm = ((smoothedSpeed - 14f) / 65f).coerceIn(0f, 1f)
                    val white = nextWhiteNoise()
                    lowPassWind += (white - lowPassWind) * 0.045f
                    mix += lowPassWind * windNorm * windNorm * 0.22f
                }

                // Guardrail Collision Impact Thud + Metallic Scrape
                if (impactEnv > 0.004f) {
                    impactPhase += 72f * invSr
                    if (impactPhase >= 1f) impactPhase -= 1f
                    val thud = sin(impactPhase * TWO_PI) * 0.72f + nextWhiteNoise() * 0.35f
                    mix += thud * impactEnv * 0.55f
                    impactEnv *= 0.9986f
                }

                val scaled = tanh(mix * volume)
                val sampleInt = (scaled * 30_000f).toInt().coerceIn(-32767, 32767)
                out[i] = sampleInt.toShort()
            }
        }

        private fun nextWhiteNoise(): Float {
            noiseState = noiseState xor (noiseState shl 13)
            noiseState = noiseState xor (noiseState ushr 17)
            noiseState = noiseState xor (noiseState shl 5)
            return ((noiseState and 0xFFFF) / 32768.0f) - 1.0f
        }
    }
}
