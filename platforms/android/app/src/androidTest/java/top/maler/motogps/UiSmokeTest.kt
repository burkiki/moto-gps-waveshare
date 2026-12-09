package top.maler.motogps

import android.content.Intent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Offline UI smoke test: no permission prompts, Bluetooth or real location
 * (MainActivity.EXTRA_UI_TEST). The demo ride uses the checked-in Jinan route.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class UiSmokeTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var scenario: ActivityScenario<MainActivity>

    private fun s(id: Int): String = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Before
    fun launch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        scenario = ActivityScenario.launch(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_UI_TEST, true),
        )
    }

    @After
    fun close() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MotoApplication)
                .model.apply { if (isNavigationActive) stopNavigation() }
        }
        scenario.close()
    }

    @Test
    fun homeShowsSearchAndGatewaySetup() {
        compose.onNodeWithText(s(R.string.go_title)).assertExists()
        compose.onNodeWithTag("destination-search-field").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(s(R.string.connect_action_camera)))
        compose.onNodeWithText(s(R.string.connect_action_camera)).assertExists()
        compose.onNodeWithText(s(R.string.my_display)).assertExists()
    }

    @Test
    fun gatewaySettingsRejectsAnInsecureAddress() {
        compose.onNodeWithTag("gateway-settings-toolbar").performClick()
        compose.onNodeWithTag("gateway-address-field").performTextInput("http://nav.example.com")
        compose.onNodeWithTag("gateway-save-button").performClick()
        compose.waitUntilExactlyOneExists(hasText(s(R.string.gw_invalid_address).take(20), substring = true), 5_000)
        compose.onNodeWithContentDescription(s(R.string.back)).performClick()
        compose.onNodeWithText(s(R.string.go_title)).assertExists()
    }

    @Test
    fun opensCameraSelectionAndReturnsToHome() {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(s(R.string.connect_action_camera)))
        compose.onNodeWithText(s(R.string.connect_action_camera)).performClick()
        compose.onNodeWithText("DJI Osmo").assertExists()
        compose.onNodeWithText("Insta360").assertExists()
        compose.onNodeWithContentDescription(s(R.string.back)).performClick()
        compose.onNodeWithText(s(R.string.go_title)).assertExists()
    }

    @Test
    fun deviceAndMapPagesOpen() {
        compose.onNodeWithTag("device-details-button").performClick()
        compose.onNodeWithTag("device-details-sheet").assertExists()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(s(R.string.music_control)))
        compose.onNodeWithText(s(R.string.music_control)).assertExists()
        compose.onNodeWithContentDescription(s(R.string.back)).performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(s(R.string.maps_offline)))
        compose.onNodeWithText(s(R.string.maps_offline)).performClick()
        compose.onNodeWithTag("map-downloads-sheet").assertExists()
        compose.onNodeWithText(s(R.string.jinan_bundled_map)).assertExists()
    }
}
