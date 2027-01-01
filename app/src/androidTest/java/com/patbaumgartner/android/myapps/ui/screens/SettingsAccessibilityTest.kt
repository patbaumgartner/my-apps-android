package com.patbaumgartner.android.myapps.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patbaumgartner.android.myapps.R
import com.patbaumgartner.android.myapps.ui.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Accessibility regression test: the settings switch rows must be exposed to
 * TalkBack as labelled toggleable switches, not as unnamed thumbs next to labels.
 */
@RunWith(AndroidJUnit4::class)
class SettingsAccessibilityTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun backgroundChecksSwitchIsALabelledToggleable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        // Navigate to Settings via bottom navigation bar
        composeRule.onNodeWithText(context.getString(R.string.screen_settings)).performClick()
        val backgroundChecks = composeRule.onNodeWithText(
            context.getString(R.string.settings_background_checks)
        )

        backgroundChecks.assertIsDisplayed()
        val config = backgroundChecks.fetchSemanticsNode().config
        assertTrue("Background checks row must be clickable for TalkBack", config.contains(SemanticsActions.OnClick))
        assertTrue(
            "Background checks row must expose a toggle state to TalkBack",
            config.contains(SemanticsProperties.ToggleableState),
        )
    }

    @Test
    fun notificationsSwitchIsALabelledToggleable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext

        // Navigate to Settings via bottom navigation bar
        composeRule.onNodeWithText(context.getString(R.string.screen_settings)).performClick()
        val notifications = composeRule.onNodeWithText(
            context.getString(R.string.settings_notifications)
        )

        notifications.assertIsDisplayed()
        val config = notifications.fetchSemanticsNode().config
        assertTrue("Notifications row must be clickable for TalkBack", config.contains(SemanticsActions.OnClick))
        assertTrue(
            "Notifications row must expose a toggle state to TalkBack",
            config.contains(SemanticsProperties.ToggleableState),
        )
    }
}
