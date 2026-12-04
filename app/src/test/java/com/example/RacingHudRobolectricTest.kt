package com.example

import android.content.pm.ActivityInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.hud.CreditsLicensesDialog
import com.example.hud.RacingHudOverlay
import com.example.map.CircuitMap
import com.example.performance.GraphicsQuality
import com.example.performance.PerformanceTelemetry
import com.example.ui.theme.RacingLegendsTheme
import com.example.vehicle.GearState
import com.example.vehicle.VehicleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w960dp-h540dp-land")
class RacingHudRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `manifest locks MainActivity to sensorLandscape`() {
        val activityInfo = Robolectric.buildActivity(MainActivity::class.java)
            .get()
            .packageManager
            .getActivityInfo(
                android.content.ComponentName(
                    androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                    MainActivity::class.java
                ),
                0
            )
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, activityInfo.screenOrientation)
    }

    @Test
    fun `hud renders all controls without overlap and displays real telemetry`() {
        var selectedQuality = GraphicsQuality.MEDIUM
        val sample = CircuitMap.startGridPose()
        val testState = VehicleState(
            position = sample.position,
            yawRadians = 0.25f,
            speedMetersPerSecond = 34.0f,
            speedKmh = 122.4f,
            gear = GearState.Forward(4),
            engineRpmNormalized = 0.72f,
            trackDistance = sample.distance
        )

        composeTestRule.setContent {
            RacingLegendsTheme {
                RacingHudOverlay(
                    vehicleState = testState,
                    performance = PerformanceTelemetry(fps = 60, quality = selectedQuality),
                    isSceneReady = true,
                    onDrivingInputChanged = {},
                    onQualitySelected = { selectedQuality = it },
                    onResetGrid = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        val wheel = composeTestRule.onNodeWithTag("steering_wheel_control").assertIsDisplayed()
        val accel = composeTestRule.onNodeWithTag("accelerate_button").assertIsDisplayed()
        val reverse = composeTestRule.onNodeWithTag("reverse_button").assertIsDisplayed()
        val frontBrake = composeTestRule.onNodeWithTag("front_brake_button").assertIsDisplayed()
        val rearBrake = composeTestRule.onNodeWithTag("rear_brake_button").assertIsDisplayed()
        val minimap = composeTestRule.onNodeWithTag("road_minimap").assertIsDisplayed()
        val speedHud = composeTestRule.onNodeWithTag("speedometer_hud").assertIsDisplayed()
        val resetBtn = composeTestRule.onNodeWithTag("reset_grid_button").assertIsDisplayed()
        val pauseBtn = composeTestRule.onNodeWithTag("pause_button").assertIsDisplayed()

        // (!) Info button must NOT appear in Gameplay UI
        composeTestRule.onNodeWithTag("credits_button").assertDoesNotExist()

        composeTestRule.onNodeWithTag("speedometer_value").assertTextEquals("122")
        composeTestRule.onNodeWithTag("gear_indicator").assertTextEquals("4")

        composeTestRule.onNodeWithTag("quality_ultra").performClick()
        composeTestRule.waitForIdle()
        assertEquals(GraphicsQuality.ULTRA, selectedQuality)

        composeTestRule.onNodeWithTag("quality_high").performClick()
        composeTestRule.waitForIdle()
        assertEquals(GraphicsQuality.HIGH, selectedQuality)

        // Verify no interactive touch zones overlap one another
        val boxes = listOf(
            wheel.getBoundsInRoot(),
            accel.getBoundsInRoot(),
            reverse.getBoundsInRoot(),
            frontBrake.getBoundsInRoot(),
            rearBrake.getBoundsInRoot(),
            minimap.getBoundsInRoot(),
            speedHud.getBoundsInRoot(),
            resetBtn.getBoundsInRoot(),
            pauseBtn.getBoundsInRoot()
        )
        for (i in boxes.indices) {
            for (j in i + 1 until boxes.size) {
                val a = boxes[i]
                val b = boxes[j]
                val overlaps = a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
                assertFalse("HUD elements $i ($a) and $j ($b) overlap!", overlaps)
            }
        }
    }

    @Test
    fun `credits and licenses dialog page still exists and displays Lamborghini CC BY 4_0 attribution`() {
        var dismissed = false

        composeTestRule.setContent {
            RacingLegendsTheme {
                CreditsLicensesDialog(onDismiss = { dismissed = true })
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("credits_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithText("CREDITS & LICENSES").assertIsDisplayed()
        composeTestRule.onNodeWithText("2020 Lamborghini Sián FKP 37 [Texture Reupload]").assertIsDisplayed()
        composeTestRule.onNodeWithText("CC BY 4.0").assertIsDisplayed()

        composeTestRule.onNodeWithTag("close_credits_button").performClick()
        composeTestRule.waitForIdle()
        assertTrue(dismissed)
    }
}
