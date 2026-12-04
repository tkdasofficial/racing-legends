package com.example.physics

import com.example.map.CircuitMap
import com.example.terrain.AlpineTerrain
import com.example.track.Vec3
import com.example.vehicle.GearState
import com.example.vehicle.VehicleState
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class DrivingInput(
    val steering: Float = 0f,       // -1f (left) .. +1f (right)
    val accelerate: Boolean = false,
    val reverse: Boolean = false,
    val frontBrake: Boolean = false,
    val rearBrake: Boolean = false
)

interface VehiclePhysicsController {
    val currentState: VehicleState
    fun resetToStartingGrid()
    fun step(dtSeconds: Float, input: DrivingInput): VehicleState
}

/**
 * Modular Phase 1 vehicle dynamics controller with:
 * - Realistic longitudinal acceleration, aerodynamic drag, and surface rolling resistance
 * - Speed-sensitive Ackermann steering
 * - Distinct Front Brake (high stopping force, nose dive, understeer bias) vs
 *   Rear Brake (moderate stopping force, trail-brake rotation boost)
 * - Automatic 6-speed gearbox with hysteresis + dedicated Reverse gear
 * - Track elevation following and guardrail containment
 */
class Phase1VehicleController : VehiclePhysicsController {

    private var pos = Vec3.ZERO
    private var yaw = 0f
    private var forwardSpeed = 0f // Signed scalar velocity along heading (+forward, -reverse)
    private var currentGear: GearState = GearState.Neutral
    private var wheelSpin = 0f
    private var hintIdx = 0
    private var smoothedPitch = 0f
    private var smoothedRoll = 0f
    private var smoothedNormal = Vec3.UP

    override var currentState: VehicleState = VehicleState()
        private set

    init {
        resetToStartingGrid()
    }

    override fun resetToStartingGrid() {
        // Position slightly behind start/finish checkered line facing forward along the main straight
        val startSample = CircuitMap.spline.sampleAtDistance(CircuitMap.START_LINE_DISTANCE - 4.5f)
        pos = startSample.position
        yaw = atan2(startSample.tangent.x, startSample.tangent.z)
        forwardSpeed = 0f
        currentGear = GearState.Neutral
        wheelSpin = 0f
        smoothedPitch = 0f
        smoothedRoll = 0f
        smoothedNormal = startSample.normal

        val closest = CircuitMap.spline.closestPoint(pos.x, pos.z, null)
        hintIdx = closest.index
        currentState = buildState(closest.sample.distance, true, DrivingInput())
    }

    override fun step(dtSeconds: Float, input: DrivingInput): VehicleState {
        val dt = dtSeconds.coerceIn(0.001f, 0.05f)
        val steer = input.steering.coerceIn(-1f, 1f)

        val surface = CircuitMap.querySurface(
            x = pos.x,
            z = pos.z,
            hintIndex = hintIdx,
            terrainHeightProvider = { wx, wz, closest ->
                AlpineTerrain.sampleValleyHeight(wx, wz, closest)
            }
        )
        hintIdx = surface.closestTrack.index

        // 1. Longitudinal Forces (Engine Drive, Reverse, Independent Front & Rear Brakes, Drag)
        val maxForwardSpeed = 78.0f // ~281 km/h hypercar pace suited to 2.2km Alpine circuit
        val maxReverseSpeed = 14.5f // ~52.2 km/h

        var accel = 0f

        if (input.accelerate && !input.reverse) {
            if (forwardSpeed < -0.5f) {
                // Braking out of reverse
                accel += 24.0f
            } else {
                // Hybrid V12 torque curve with strong launch and smooth high-speed taper
                val speedRatio = (forwardSpeed / maxForwardSpeed).coerceIn(0f, 1f)
                val engineDrive = 17.5f * (1f - 0.64f * speedRatio * speedRatio)
                accel += engineDrive
            }
        } else if (input.reverse && !input.accelerate) {
            if (forwardSpeed > 1.2f) {
                // Moving forward: reverse acts smoothly to slow down before engaging R
                accel -= 18.0f
            } else {
                val revRatio = (abs(forwardSpeed) / maxReverseSpeed).coerceIn(0f, 1f)
                accel -= 9.5f * (1f - revRatio)
            }
        }

        // Independent Front & Rear Carbon-Ceramic Brake forces opposing current motion
        val frontBrakeDecel = if (input.frontBrake) 31.0f else 0f
        val rearBrakeDecel = if (input.rearBrake) 17.5f else 0f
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

        // Aerodynamic drag + surface rolling resistance (grass/runoff slows car noticeably)
        val dragCoeff = 0.0028f
        val rollingResist = if (surface.isOnAsphalt || surface.isOnCurb) 0.85f else 4.2f
        val coastDrag = -forwardSpeed * abs(forwardSpeed) * dragCoeff -
            (if (abs(forwardSpeed) > 0.05f) (if (forwardSpeed > 0f) rollingResist else -rollingResist) else 0f)

        // Subtle gravity component along road slope
        val headingX = sin(yaw)
        val headingZ = cos(yaw)
        val roadTangentSlope = surface.closestTrack.sample.tangent.y
        val alignWithTrack = headingX * surface.closestTrack.sample.tangent.x +
            headingZ * surface.closestTrack.sample.tangent.z
        val slopeAccel = -9.81f * roadTangentSlope * alignWithTrack * 0.45f

        forwardSpeed += (accel + coastDrag + slopeAccel) * dt

        // Snap tiny crawl to 0 when no drive input is active
        if (!input.accelerate && !input.reverse && abs(forwardSpeed) < 0.25f) {
            forwardSpeed = 0f
        }
        forwardSpeed = forwardSpeed.coerceIn(-maxReverseSpeed, maxForwardSpeed)

        // 2. Steering & Independent Brake Handling Bias
        val absSpeed = abs(forwardSpeed)
        if (absSpeed > 0.15f) {
            val speedFactor = min(1f, absSpeed / 6.8f)
            val highSpeedDamp = 1f / (1f + absSpeed * 0.020f)
            var yawRate = steer * 1.56f * speedFactor * highSpeedDamp

            // Distinct brake dynamics:
            // - Front brake induces front-tire saturation (slight understeer) at high speed
            // - Rear brake induces trail-brake rotation (extra yaw agility)
            if (input.frontBrake && !input.rearBrake && absSpeed > 8f) {
                yawRate *= 0.72f
            } else if (input.rearBrake && !input.frontBrake && absSpeed > 5f) {
                yawRate *= 1.32f
            }

            // World forward is (sin(yaw), cos(yaw)) and screen right is (-cos(yaw), sin(yaw)):
            // Turning RIGHT (steer > 0) must DECREASE yaw (invert when reversing)
            val directionSign = if (forwardSpeed >= 0f) 1f else -1f
            yaw -= yawRate * directionSign * dt
        }

        // 3. Position integration & Guardrail Containment
        val moveX = sin(yaw) * forwardSpeed * dt
        val moveZ = cos(yaw) * forwardSpeed * dt
        var nextX = pos.x + moveX
        var nextZ = pos.z + moveZ

        val postClosest = CircuitMap.spline.closestPoint(nextX, nextZ, hintIdx)
        val maxLateral = CircuitMap.BARRIER_HALF_WIDTH - 1.05f
        val lat = postClosest.signedLateralOffset
        if (abs(lat) > maxLateral) {
            // Slide smoothly along the guardrail boundary & scrub impact speed
            val clampedLat = lat.coerceIn(-maxLateral, maxLateral)
            val r = postClosest.sample.right
            val base = postClosest.sample.position
            nextX = base.x + r.x * clampedLat
            nextZ = base.z + r.z * clampedLat

            // Re-align heading subtly away from wall to prevent sticking
            val t = postClosest.sample.tangent
            val wallSign = if (lat > 0f) 1f else -1f
            val dotRight = sin(yaw) * r.x + cos(yaw) * r.z
            if (dotRight * wallSign > 0f) {
                val targetYaw = atan2(t.x, t.z)
                val diff = wrapAngle(targetYaw - yaw)
                yaw += diff * 0.35f
                forwardSpeed *= 0.88f
            }
        }

        val finalSurface = CircuitMap.querySurface(
            x = nextX,
            z = nextZ,
            hintIndex = postClosest.index,
            terrainHeightProvider = { wx, wz, closest ->
                AlpineTerrain.sampleValleyHeight(wx, wz, closest)
            }
        )
        hintIdx = finalSurface.closestTrack.index

        pos = Vec3(nextX, finalSurface.groundY, nextZ)
        wheelSpin += (forwardSpeed / 0.308f) * dt

        // 4. Smooth surface normal, brake pitch, and cornering roll
        val normalAlpha = 1f - kotlin.math.exp(-10f * dt)
        smoothedNormal = smoothedNormal.lerp(finalSurface.normal, normalAlpha).normalized()

        val targetPitch = when {
            input.frontBrake && absSpeed > 1f -> -0.025f
            input.rearBrake && absSpeed > 1f -> -0.008f
            input.accelerate && forwardSpeed > 0.5f -> 0.014f
            else -> 0f
        }
        // Positive roll compresses outside left suspension when turning right
        val targetRoll = steer * (absSpeed / maxForwardSpeed).coerceIn(0f, 1f) * 0.036f
        val suspAlpha = 1f - kotlin.math.exp(-8f * dt)
        smoothedPitch += (targetPitch - smoothedPitch) * suspAlpha
        smoothedRoll += (targetRoll - smoothedRoll) * suspAlpha

        // 5. Automatic 7-Speed ISR Gear Selection with Hysteresis
        val kmh = abs(forwardSpeed) * 3.6f
        currentGear = computeAutomaticGear(kmh, forwardSpeed, input)

        currentState = buildState(
            trackDist = finalSurface.closestTrack.sample.distance,
            onAsphalt = finalSurface.isOnAsphalt || finalSurface.isOnCurb,
            input = input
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
        input: DrivingInput
    ): VehicleState {
        val rawForward = Vec3(sin(yaw), 0f, cos(yaw))
        val right = rawForward.cross(smoothedNormal).normalized()
        val alignedForward = smoothedNormal.cross(right).normalized()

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
            forward = alignedForward,
            right = right,
            up = smoothedNormal,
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
            isReversing = currentGear == GearState.Reverse
        )
    }

    private fun wrapAngle(a: Float): Float {
        var r = a
        while (r > Math.PI.toFloat()) r -= (2.0 * Math.PI).toFloat()
        while (r < -Math.PI.toFloat()) r += (2.0 * Math.PI).toFloat()
        return r
    }
}
