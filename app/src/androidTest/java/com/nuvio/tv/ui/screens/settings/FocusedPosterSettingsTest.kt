package com.nuvio.tv.ui.screens.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FocusedPosterSettingsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun dpadCanEnterWhileLoadingAndChooseNarrowOrWide() {
        val storedWidth = mutableStateOf<Boolean?>(null)
        val writes = mutableListOf<Boolean>()
        val focus = FocusRequester()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val widthLabel = context.getString(R.string.settings_poster_width)
        val narrowLabel = context.getString(R.string.settings_poster_narrow)
        val wideLabel = context.getString(R.string.settings_poster_wide)
        val toggle = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

        compose.setContent {
            NuvioTheme {
                FocusedPosterSettingsPanel(
                    wide = storedWidth.value,
                    onChooseWidth = { width ->
                        writes.add(width)
                        storedWidth.value = width
                    },
                    initialFocusRequester = focus
                )
            }
        }

        compose.runOnIdle { focus.requestFocus() }
        val widthRow = compose.onNode(toggle and hasText(widthLabel))
        widthRow.assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.runOnIdle { storedWidth.value = true }

        compose.onNode(toggle and hasText(wideLabel)).assertIsOn().assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNode(toggle and hasText(narrowLabel)).assertIsOff().assertIsFocused()
            .performKeyInput { pressKey(Key.DirectionCenter) }
        compose.onNode(toggle and hasText(wideLabel)).assertIsOn().assertIsFocused()
        compose.runOnIdle { assertEquals(listOf(false, true), writes) }
    }
}
