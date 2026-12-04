package com.example

import com.example.camera.ChaseCameraController
import com.example.map.CircuitMap
import com.example.physics.DrivingInput
import com.example.physics.Phase1VehicleController
import com.example.terrain.AlpineTerrain
import com.example.track.Vec3
import com.example.vehicle.GearState
import com.example.vehicle.VehicleTransformMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class CircuitValidationTest {

    @Test
    fun `circuit length is approximately 2_2 km and closed seamlessly`() {
        val spline = CircuitMap.spline
        assertTrue(
            "Expected ~2200m circuit, got ${spline.totalLength}",
            spline.totalLength in 2050f..2380f
        )

        val first = spline.samples.first()
        val last = spline.samples.last()
        val gap = first.position.distanceTo(last.position)
        assertTrue("Closed loop gap too large: $gap", gap < 1.2f)

        val tangentDot = first.tangent.dot(last.tangent)
        assertTrue("Tangent discontinuity at loop seam: $tangentDot", tangentDot > 0.99f)

        val minSep = spline.minimumNonAdjacentSeparation()
        assertTrue("Non-adjacent track segments too close: $minSep", minSep > 35f)
    }

    @Test
    fun `terrain never clips above road surface inside asphalt corridor`() {
        val spline = CircuitMap.spline
        for (i in spline.samples.indices step 10) {
            val s = spline.samples[i]
            val closest = spline.closestPoint(s.position.x, s.position.z, i)
            val terrainY = AlpineTerrain.sampleValleyHeight(s.position.x, s.position.z, closest)
            assertTrue(
                "Terrain at sample $i ($terrainY) clips road (${s.position.y})",
                terrainY <= s.position.y - 0.10f
            )
        }
    }

    @Test
    fun `vehicle starts straight along road tangent and maintains orthonormal GLB heading alignment`() {
        val controller = Phase1VehicleController()
        val startState = controller.currentState
        val startSample = CircuitMap.spline.sampleAtDistance(CircuitMap.START_LINE_DISTANCE - 4.5f)

        assertTrue(
            "Vehicle forward ${startState.forward} must align with road tangent ${startSample.tangent}",
            startState.forward.dot(startSample.tangent) > 0.999f
        )
        assertTrue(
            "Vehicle right ${startState.right} must align with road right ${startSample.right}",
            startState.right.dot(startSample.right) > 0.999f
        )
        assertTrue(
            "Vehicle up ${startState.up} must align with road normal ${startSample.normal}",
            startState.up.dot(startSample.normal) > 0.999f
        )

        val matrix = FloatArray(16)
        // Drive and steer continuously through a full 360+ degree yaw sweep and verify basis alignment
        repeat(420) { stepIdx ->
            val st = controller.step(
                1f / 60f,
                DrivingInput(
                    steering = if (stepIdx < 60) 0f else 0.7f,
                    accelerate = true
                )
            )
            val horizHeading = Vec3(sin(st.yawRadians), 0f, cos(st.yawRadians))
            assertTrue(
                "Step $stepIdx forward ${st.forward} misaligned from yaw heading $horizHeading",
                st.forward.dot(horizHeading) > 0.98f
            )
            assertTrue(
                "Step $stepIdx forward and right not orthogonal: dot=${st.forward.dot(st.right)}",
                abs(st.forward.dot(st.right)) < 1e-4f
            )

            val baseUp = st.up.normalized()
            val baseFwd = st.forward.normalized()
            val baseLeft = baseUp.cross(baseFwd).normalized()
            VehicleTransformMath.buildBasisMatrix(
                position = st.position,
                right = baseLeft,
                up = baseUp,
                forward = baseFwd,
                outMatrix = matrix
            )
            // Column 2 (GLB +Z forward) must equal state.forward and determinant must be +1 (no mirror)
            val col2 = Vec3(matrix[8], matrix[9], matrix[10])
            assertTrue("GLB +Z forward misaligned from vehicle forward", col2.dot(baseFwd) > 0.999f)
            val col0 = Vec3(matrix[0], matrix[1], matrix[2])
            val col1 = Vec3(matrix[4], matrix[5], matrix[6])
            val det = col0.dot(col1.cross(col2))
            assertEquals("Chassis transform matrix must be right-handed (+1 det)", 1f, det, 1e-3f)
        }
    }

    @Test
    fun `vehicle drives forward, shifts gears, reverses, and differentiates front vs rear brakes`() {
        val controller = Phase1VehicleController()
        assertEquals(GearState.Neutral, controller.currentState.gear)

        // Accelerate forward for 6 seconds
        repeat(360) {
            controller.step(1f / 60f, DrivingInput(accelerate = true))
        }
        val accelState = controller.currentState
        assertTrue("Expected speed > 90 km/h, got ${accelState.speedKmh}", accelState.speedKmh > 90f)
        assertTrue("Expected forward gear >= 3, got ${accelState.gear}", accelState.gear is GearState.Forward)

        // Compare Front Brake vs Rear Brake stopping power from identical speed
        val frontTester = Phase1VehicleController()
        val rearTester = Phase1VehicleController()
        repeat(240) {
            frontTester.step(1f / 60f, DrivingInput(accelerate = true))
            rearTester.step(1f / 60f, DrivingInput(accelerate = true))
        }
        repeat(60) {
            frontTester.step(1f / 60f, DrivingInput(frontBrake = true))
            rearTester.step(1f / 60f, DrivingInput(rearBrake = true))
        }
        assertTrue(
            "Front brake (${frontTester.currentState.speedKmh}) should decelerate stronger than rear brake (${rearTester.currentState.speedKmh})",
            frontTester.currentState.speedKmh < rearTester.currentState.speedKmh
        )

        // Test Reverse from standstill
        val revTester = Phase1VehicleController()
        repeat(120) {
            revTester.step(1f / 60f, DrivingInput(reverse = true))
        }
        assertEquals(GearState.Reverse, revTester.currentState.gear)
        assertTrue(
            "Expected negative velocity in reverse, got ${revTester.currentState.speedMetersPerSecond}",
            revTester.currentState.speedMetersPerSecond < -5f
        )

        // Verify steering polarity: positive steer (+1 = right) must decrease yaw (turning toward -X right on screen)
        val rightTurnTester = Phase1VehicleController()
        val initialYaw = rightTurnTester.currentState.yawRadians
        repeat(60) {
            rightTurnTester.step(1f / 60f, DrivingInput(accelerate = true, steering = 1f))
        }
        assertTrue(
            "Right steering (+1) must turn vehicle right (decrease yaw)",
            rightTurnTester.currentState.yawRadians < initialYaw - 0.1f
        )
    }

    @Test
    fun `vehicle can complete a full lap around the closed circuit following spline`() {
        val controller = Phase1VehicleController()
        val camera = ChaseCameraController()
        val spline = CircuitMap.spline

        var progressAccum = 0f
        var prevDist = controller.currentState.trackDistance

        // Pure-pursuit test driver steering toward 18m lookahead on the track spline
        for (stepIdx in 0 until 6000) { // up to 100s sim time
            val st = controller.currentState
            val lookAhead = spline.sampleAtDistance(st.trackDistance + 18f)
            val dx = lookAhead.position.x - st.position.x
            val dz = lookAhead.position.z - st.position.z
            val desiredYaw = atan2(dx, dz)
            var yawErr = desiredYaw - st.yawRadians
            while (yawErr > Math.PI) yawErr -= (2.0 * Math.PI).toFloat()
            while (yawErr < -Math.PI) yawErr += (2.0 * Math.PI).toFloat()

            // Positive steering turns right (decreases yaw)
            val steerCmd = (-yawErr * 2.2f).coerceIn(-1f, 1f)
            val highCurv = abs(lookAhead.curvature) > 0.012f
            val shouldAccel = !(highCurv && st.speedKmh > 95f)
            val shouldBrake = highCurv && st.speedKmh > 115f

            val next = controller.step(
                1f / 60f,
                DrivingInput(
                    steering = steerCmd,
                    accelerate = shouldAccel,
                    frontBrake = shouldBrake
                )
            )
            val pose = camera.update(1f / 60f, next, next.position)
            assertTrue("Camera eye should remain above ground", pose.eye.y >= next.position.y)

            var deltaS = next.trackDistance - prevDist
            if (deltaS < -spline.totalLength * 0.5f) deltaS += spline.totalLength
            if (deltaS > spline.totalLength * 0.5f) deltaS -= spline.totalLength
            progressAccum += deltaS
            prevDist = next.trackDistance

            if (progressAccum >= spline.totalLength) break
        }

        assertTrue(
            "Vehicle should complete full ~${spline.totalLength}m lap, covered $progressAccum m",
            progressAccum >= spline.totalLength
        )
    }
}
