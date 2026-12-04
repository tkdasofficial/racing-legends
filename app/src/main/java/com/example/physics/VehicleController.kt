package com.example.physics

import com.example.map.CircuitMap
import com.example.track.TrackSpline
import com.example.track.Vec3
import com.example.vehicle.GearState
import com.example.vehicle.VehicleState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class DrivingInput(
    val steering: Float = 0f,       // -1f (left) .. +1f (right)
    val accelerate: Boolean = false,
    val reverse: Boolean = false,
    val frontBrake: Boolean = false,
    val rearBrake: Boolean = false
)

/**
 * Lock-free multi-touch input aggregator.
 * Eliminates the Compose stale-closure race condition where concurrent pointer events
 * (e.g. steering drag + accelerate press) could overwrite each other on the same frame.
 */
class AtomicDrivingInputState {
    private val steeringBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0f))
    private val accelerate = AtomicBoolean(false)
    private val reverse = AtomicBoolean(false)
    private val frontBrake = AtomicBoolean(false)
    private val rearBrake = AtomicBoolean(false)

    fun setSteering(value: Float): DrivingInput {
        steeringBits.set(java.lang.Float.floatToRawIntBits(value.coerceIn(-1f, 1f)))
        return snapshot()
    }

    fun setAccelerate(active: Boolean): DrivingInput {
        accelerate.set(active)
        return snapshot()
    }

    fun setReverse(active: Boolean): DrivingInput {
        reverse.set(active)
        return snapshot()
    }

    fun setFrontBrake(active: Boolean): DrivingInput {
        frontBrake.set(active)
        return snapshot()
    }

    fun setRearBrake(active: Boolean): DrivingInput {
        rearBrake.set(active)
        return snapshot()
    }

    fun resetAll(): DrivingInput {
        steeringBits.set(java.lang.Float.floatToRawIntBits(0f))
        accelerate.set(false)
        reverse.set(false)
        frontBrake.set(false)
        rearBrake.set(false)
        return snapshot()
    }

    fun snapshot(): DrivingInput = DrivingInput(
        steering = java.lang.Float.intBitsToFloat(steeringBits.get()),
        accelerate = accelerate.get(),
        reverse = reverse.get(),
        frontBrake = frontBrake.get(),
        rearBrake = rearBrake.get()
    )
}

interface VehiclePhysicsController {
    val currentState: VehicleState
    fun resetToStartingGrid()
    fun step(dtSeconds: Float, input: DrivingInput): VehicleState
}

/**
 * Dynamic supercar vehicle physics controller with:
 * - Zero-allocation spline & terrain surface queries in [step]
 * - Realistic longitudinal acceleration, aerodynamic drag, and surface friction (asphalt / curb / gravel)
 * - Speed-sensitive Ackermann steering + lateral tire slip & trail-brake rotation physics
 * - Dynamic longitudinal weight transfer + spring-damper pitch/roll suspension & off-track rumble
 * - Guardrail containment with speed-scaled collision impulse telemetry
 * - Automatic 7-speed ISR gearbox with hysteresis, shift trigger events, & dedicated Reverse gear
 */
class Phase1VehicleController : VehiclePhysicsController {

    private var pos = Vec3.ZERO
    private var yaw = 0f
    private var forwardSpeed = 0f // Signed scalar velocity along heading (+forward, -reverse)
    private var lateralSpeed = 0f // Lateral velocity along vehicle right axis (drift/slip)
    private var currentGear: GearState = GearState.Neutral
    private var wheelSpin = 0f
    private var hintIdx = 0
    private var smoothedPitch = 0f
    private var pitchVelocity = 0f
    private var smoothedRoll = 0f
    private var rollVelocity = 0f
    private var smoothedNormX = 0f
    private var smoothedNormY = 1f
    private var smoothedNormZ = 0f
    private var lateralSlipNorm = 0f
    private var brakeSlipNorm = 0f
    private var lastCollisionImpulse = 0f
    private var offRoadRumblePhase = 0f

    private val surfaceScratch = CircuitMap.MutableSurfaceQueryResult()
    private val postClosestScratch = TrackSpline.MutableClosestTrackResult()

    override var currentState: VehicleState = VehicleState()
        private set

    init {
        resetToStartingGrid()
    }

    override fun resetToStartingGrid() {
        val startSample = CircuitMap.spline.sampleAtDistance(CircuitMap.START_LINE_DISTANCE - 4.5f)
        pos = startSample.position
        yaw = atan2(startSample.tangent.x, startSample.tangent.z)
        forwardSpeed = 0f
        lateralSpeed = 0f
        currentGear = GearState.Neutral
        wheelSpin = 0f
        smoothedPitch = 0f
        pitchVelocity = 0f
        smoothedRoll = 0f
        rollVelocity = 0f
        smoothedNormX = startSample.normal.x
        smoothedNormY = startSample.normal.y
        smoothedNormZ = startSample.normal.z
        lateralSlipNorm = 0f
        brakeSlipNorm = 0f
        lastCollisionImpulse = 0f
        offRoadRumblePhase = 0f

        CircuitMap.spline.closestPointInto(pos.x, pos.z, null, postClosestScratch)
        hintIdx = postClosestScratch.index
        currentState = buildState(postClosestScratch.distance, true, DrivingInput(), false)
    }

    override fun step(dtSeconds: Float, input: DrivingInput): VehicleState {
        val dt = dtSeconds.coerceIn(0.001f, 0.05f)
        val steer = input.steering.coerceIn(-1f, 1f)

        CircuitMap.querySurfaceInto(
            x = pos.x,
            z = pos.z,
            hintIndex = hintIdx,
            out = surfaceScratch
        )
        hintIdx = surfaceScratch.closest.index

        val onAsphalt = surfaceScratch.isOnAsphalt || surfaceScratch.isOnCurb
        val surfaceGrip = when {
            surfaceScratch.isOnAsphalt -> 1.0f
            surfaceScratch.isOnCurb -> 0.88f
            else -> 0.56f
        }

        // 1. Longitudinal Forces (Engine Drive, Reverse, Independent Front & Rear Brakes, Aero Drag)
        val maxForwardSpeed = 79.0f
        val maxReverseSpeed = 14.5f
        val prevSpeed = forwardSpeed

        var accel = 0f
        if (input.accelerate && !input.reverse) {
            if (forwardSpeed < -0.5f) {
                accel += 24.5f * surfaceGrip
            } else {
                val speedRatio = (forwardSpeed / maxForwardSpeed).coerceIn(0f, 1f)
                val engineDrive = 18.2f * (1f - 0.62f * speedRatio * speedRatio) * (0.65f + 0.35f * surfaceGrip)
                accel += engineDrive
            }
        } else if (input.reverse && !input.accelerate) {
            if (forwardSpeed > 1.2f) {
                accel -= 18.5f * surfaceGrip
            } else {
                val revRatio = (abs(forwardSpeed) / maxReverseSpeed).coerceIn(0f, 1f)
                accel -= 9.8f * (1f - revRatio)
            }
        }

        val frontBrakeDecel = if (input.frontBrake) 31.5f * surfaceGrip else 0f
        val rearBrakeDecel = if (input.rearBrake) 17.8f * surfaceGrip else 0f
        val totalBrakeDecel = frontBrakeDecel + rearBrakeDecel

        if (totalBrakeDecel > 0f) {
            if (abs(forwardSpeed) > 0.15f) {
                val dirSign = if (forwardSpeed > 0f) 1f else -1f
                val delta = totalBrakeDecel * dt
                if (abs(forwardSpeed) <= delta) {
                    forwardSpeed = 0f
                } else {
                    forwardSpeed -= dirSign * delta
                }
            } else {
                forwardSpeed = 0f
            }
        }

        val dragCoeff = 0.0028f
        val rollingResist = if (onAsphalt) 0.85f else 4.4f
        val coastDrag = -forwardSpeed * abs(forwardSpeed) * dragCoeff -
            (if (abs(forwardSpeed) > 0.05f) (if (forwardSpeed > 0f) rollingResist else -rollingResist) else 0f)

        val headingX = sin(yaw)
        val headingZ = cos(yaw)
        val roadTangentSlope = surfaceScratch.closest.tangY
        val alignWithTrack = headingX * surfaceScratch.closest.tangX +
            headingZ * surfaceScratch.closest.tangZ
        val slopeAccel = -9.81f * roadTangentSlope * alignWithTrack * 0.45f

        forwardSpeed += (accel + coastDrag + slopeAccel) * dt

        if (!input.accelerate && !input.reverse && abs(forwardSpeed) < 0.25f) {
            forwardSpeed = 0f
        }
        forwardSpeed = forwardSpeed.coerceIn(-maxReverseSpeed, maxForwardSpeed)

        val netLongAccel = (forwardSpeed - prevSpeed) / dt

        // 2. Steering, Lateral Tire Slip, & Independent Brake Handling Bias
        val absSpeed = abs(forwardSpeed)
        var cornerYawRate = 0f
        if (absSpeed > 0.15f) {
            val speedFactor = min(1f, absSpeed / 6.8f)
            val highSpeedDamp = 1f / (1f + absSpeed * 0.020f)
            var yawRate = steer * 1.56f * speedFactor * highSpeedDamp * (0.72f + 0.28f * surfaceGrip)

            if (input.frontBrake && !input.rearBrake && absSpeed > 8f) {
                yawRate *= 0.72f
            } else if (input.rearBrake && !input.frontBrake && absSpeed > 5f) {
                yawRate *= 1.32f
            }

            val directionSign = if (forwardSpeed >= 0f) 1f else -1f
            yaw -= yawRate * directionSign * dt
            cornerYawRate = yawRate * directionSign
        }

        // Lateral slip velocity induced by high-speed centrifugal load + rear-brake rotation,
        // damped rapidly by asphalt lateral tire bite so handling stays predictable and responsive.
        val centrifugalSlipTarget = steer * (absSpeed / 36f).coerceIn(0f, 1.3f) *
            (if (input.rearBrake && absSpeed > 8f) 4.4f else 1.85f) / surfaceGrip
        val lateralDamping = if (input.rearBrake) 5.5f * surfaceGrip else 9.2f * surfaceGrip
        lateralSpeed += (centrifugalSlipTarget - lateralSpeed) * (1f - kotlin.math.exp(-lateralDamping * dt))
        if (absSpeed < 1.5f) lateralSpeed *= 0.80f

        val rawSlip = abs(lateralSpeed) / 3.8f +
            (abs(cornerYawRate) * absSpeed / 26f) * (if (input.rearBrake) 0.55f else 0.22f)
        lateralSlipNorm = rawSlip.coerceIn(0f, 1f)

        val rawBrakeSlip = if ((input.frontBrake || input.rearBrake) && absSpeed > 8.5f) {
            ((totalBrakeDecel / 36f) * (absSpeed / 28f).coerceIn(0.3f, 1.15f)).coerceIn(0f, 1f)
        } else {
            0f
        }
        brakeSlipNorm += (rawBrakeSlip - brakeSlipNorm) * (1f - kotlin.math.exp(-14f * dt))

        // 3. Position integration & Guardrail Containment with impact impulse
        val rightX = -cos(yaw)
        val rightZ = sin(yaw)
        val moveX = (sin(yaw) * forwardSpeed + rightX * lateralSpeed * 0.28f) * dt
        val moveZ = (cos(yaw) * forwardSpeed + rightZ * lateralSpeed * 0.28f) * dt
        var nextX = pos.x + moveX
        var nextZ = pos.z + moveZ

        lastCollisionImpulse = 0f
        CircuitMap.spline.closestPointInto(nextX, nextZ, hintIdx, postClosestScratch)
        val maxLateral = CircuitMap.BARRIER_HALF_WIDTH - 1.05f
        val lat = postClosestScratch.signedLateralOffset
        if (abs(lat) > maxLateral) {
            val clampedLat = lat.coerceIn(-maxLateral, maxLateral)
            nextX = postClosestScratch.posX + postClosestScratch.rightX * clampedLat
            nextZ = postClosestScratch.posZ + postClosestScratch.rightZ * clampedLat

            val wallSign = if (lat > 0f) 1f else -1f
            val dotRight = sin(yaw) * postClosestScratch.rightX + cos(yaw) * postClosestScratch.rightZ
            val impactMag = (abs(dotRight) * absSpeed / 24f).coerceIn(0.08f, 1f)
            if (absSpeed > 2.5f) {
                lastCollisionImpulse = impactMag
            }
            if (dotRight * wallSign > 0f) {
                val targetYaw = atan2(postClosestScratch.tangX, postClosestScratch.tangZ)
                val diff = wrapAngle(targetYaw - yaw)
                yaw += diff * 0.36f
                forwardSpeed *= 0.87f
                lateralSpeed *= 0.35f
            }
        }

        CircuitMap.querySurfaceInto(
            x = nextX,
            z = nextZ,
            hintIndex = postClosestScratch.index,
            out = surfaceScratch
        )
        hintIdx = surfaceScratch.closest.index

        pos = Vec3(nextX, surfaceScratch.groundY, nextZ)
        wheelSpin += (forwardSpeed / 0.308f) * dt

        // 4. Smooth surface normal & spring-damper chassis suspension (pitch/roll + gravel micro-rumble)
        val normalAlpha = 1f - kotlin.math.exp(-10f * dt)
        val nX = smoothedNormX + (surfaceScratch.normX - smoothedNormX) * normalAlpha
        val nY = smoothedNormY + (surfaceScratch.normY - smoothedNormY) * normalAlpha
        val nZ = smoothedNormZ + (surfaceScratch.normZ - smoothedNormZ) * normalAlpha
        val nLen = sqrt(nX * nX + nY * nY + nZ * nZ).let { if (it > 1e-6f) it else 1f }
        smoothedNormX = nX / nLen
        smoothedNormY = nY / nLen
        smoothedNormZ = nZ / nLen

        if (!onAsphalt && absSpeed > 3f) {
            offRoadRumblePhase += absSpeed * dt * 2.2f
        }
        val gravelJitterPitch = if (!onAsphalt && absSpeed > 3f) sin(offRoadRumblePhase * 3.1f) * 0.008f else 0f
        val gravelJitterRoll = if (!onAsphalt && absSpeed > 3f) cos(offRoadRumblePhase * 2.7f) * 0.011f else 0f

        val weightTransferPitch = (netLongAccel / 32f).coerceIn(-0.028f, 0.018f)
        val targetPitch = weightTransferPitch + gravelJitterPitch
        val targetRoll = steer * (absSpeed / maxForwardSpeed).coerceIn(0f, 1f) * 0.042f +
            (lateralSpeed / 12f).coerceIn(-0.018f, 0.018f) + gravelJitterRoll

        // Underdamped spring-damper suspension response (omega = 12 rad/s, zeta = 0.72)
        val springK = 144f
        val dampC = 17.2f
        val pitchAccel = (targetPitch - smoothedPitch) * springK - pitchVelocity * dampC
        pitchVelocity += pitchAccel * dt
        smoothedPitch = (smoothedPitch + pitchVelocity * dt).coerceIn(-0.06f, 0.05f)

        val rollAccel = (targetRoll - smoothedRoll) * springK - rollVelocity * dampC
        rollVelocity += rollAccel * dt
        smoothedRoll = (smoothedRoll + rollVelocity * dt).coerceIn(-0.07f, 0.07f)

        // 5. Automatic 7-Speed ISR Gear Selection with Hysteresis
        val kmh = abs(forwardSpeed) * 3.6f
        val prevGear = currentGear
        currentGear = computeAutomaticGear(kmh, forwardSpeed, input)
        val shifted = currentGear != prevGear &&
            prevGear is GearState.Forward &&
            currentGear is GearState.Forward

        currentState = buildState(
            trackDist = surfaceScratch.closest.distance,
            onAsphalt = surfaceScratch.isOnAsphalt || surfaceScratch.isOnCurb,
            input = input,
            gearShifted = shifted
        )
        return currentState
    }

    private fun computeAutomaticGear(kmh: Float, signedSpeed: Float, input: DrivingInput): GearState {
        if (signedSpeed < -0.2f || (input.reverse && abs(signedSpeed) < 1.5f)) {
            return GearState.Reverse
        }
        if (kmh < 0.8f && !input.accelerate && !input.reverse) {
            return GearState.Neutral
        }
        val cur = (currentGear as? GearState.Forward)?.gear ?: 1
        return when {
            cur <= 1 && kmh < 58f -> GearState.Forward(1)
            cur == 2 && kmh < 45f -> GearState.Forward(1)
            cur <= 2 && kmh < 98f -> GearState.Forward(2)
            cur == 3 && kmh < 82f -> GearState.Forward(2)
            cur <= 3 && kmh < 140f -> GearState.Forward(3)
            cur == 4 && kmh < 122f -> GearState.Forward(3)
            cur <= 4 && kmh < 182f -> GearState.Forward(4)
            cur == 5 && kmh < 164f -> GearState.Forward(4)
            cur <= 5 && kmh < 222f -> GearState.Forward(5)
            cur == 6 && kmh < 204f -> GearState.Forward(5)
            cur <= 6 && kmh < 256f -> GearState.Forward(6)
            cur == 7 && kmh < 238f -> GearState.Forward(6)
            else -> GearState.Forward(7)
        }
    }

    private fun buildState(
        trackDist: Float,
        onAsphalt: Boolean,
        input: DrivingInput,
        gearShifted: Boolean
    ): VehicleState {
        val rawFx = sin(yaw)
        val rawFz = cos(yaw)
        // right = rawForward x smoothedNormal (rawFy = 0)
        var rX = -rawFz * smoothedNormY
        var rY = rawFz * smoothedNormX - rawFx * smoothedNormZ
        var rZ = rawFx * smoothedNormY
        val rLen = sqrt(rX * rX + rY * rY + rZ * rZ).let { if (it > 1e-6f) it else 1f }
        rX /= rLen; rY /= rLen; rZ /= rLen

        // alignedForward = smoothedNormal x right
        var fX = smoothedNormY * rZ - smoothedNormZ * rY
        var fY = smoothedNormZ * rX - smoothedNormX * rZ
        var fZ = smoothedNormX * rY - smoothedNormY * rX
        val fLen = sqrt(fX * fX + fY * fY + fZ * fZ).let { if (it > 1e-6f) it else 1f }
        fX /= fLen; fY /= fLen; fZ /= fLen

        val kmh = abs(forwardSpeed) * 3.6f
        val rpm = when (val g = currentGear) {
            is GearState.Neutral -> if (input.accelerate) 0.58f else 0.14f
            is GearState.Reverse -> (0.20f + (kmh / 52f) * 0.72f).coerceIn(0.18f, 0.95f)
            is GearState.Forward -> {
                val bandMin = when (g.gear) {
                    1 -> 0f; 2 -> 42f; 3 -> 80f; 4 -> 120f; 5 -> 162f; 6 -> 202f; else -> 236f
                }
                val bandMax = when (g.gear) {
                    1 -> 60f; 2 -> 100f; 3 -> 142f; 4 -> 184f; 5 -> 224f; 6 -> 258f; else -> 288f
                }
                val frac = ((kmh - bandMin) / (bandMax - bandMin)).coerceIn(0f, 1f)
                (0.28f + frac * 0.67f).coerceIn(0.20f, 0.98f)
            }
        }

        return VehicleState(
            position = pos,
            yawRadians = yaw,
            pitchRadians = smoothedPitch,
            rollRadians = smoothedRoll,
            forward = Vec3(fX, fY, fZ),
            right = Vec3(rX, rY, rZ),
            up = Vec3(smoothedNormX, smoothedNormY, smoothedNormZ),
            speedMetersPerSecond = forwardSpeed,
            speedKmh = kmh,
            gear = currentGear,
            engineRpmNormalized = rpm,
            steeringNormalized = input.steering,
            throttleInput = if (input.accelerate) 1f else 0f,
            reverseInput = if (input.reverse) 1f else 0f,
            frontBrakeInput = if (input.frontBrake) 1f else 0f,
            rearBrakeInput = if (input.rearBrake) 1f else 0f,
            wheelSpinRadians = wheelSpin,
            trackDistance = trackDist,
            trackHintIndex = hintIdx,
            isOnAsphalt = onAsphalt,
            isReversing = currentGear == GearState.Reverse,
            lateralSlipNormalized = lateralSlipNorm,
            brakeSlipNormalized = brakeSlipNorm,
            collisionImpulse = lastCollisionImpulse,
            gearShiftJustTriggered = gearShifted
        )
    }

    private fun wrapAngle(a: Float): Float {
        var r = a
        while (r > Math.PI.toFloat()) r -= (2.0 * Math.PI).toFloat()
        while (r < -Math.PI.toFloat()) r += (2.0 * Math.PI).toFloat()
        return r
    }
}
