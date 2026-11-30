package com.nuvio.tv.ui.screens.library

import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.R
import com.nuvio.tv.core.tracking.LOCAL_LIBRARY_LIST_KEY
import com.nuvio.tv.core.tracking.TrackingListManagementCapabilities
import com.nuvio.tv.domain.model.LibraryListPrivacy
import com.nuvio.tv.domain.model.LibraryListTab
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.components.posteroptions.PosterListPickerDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryListDialogsTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val mdblist = TrackingListManagementCapabilities(listOf(LibraryListPrivacy.PRIVATE, LibraryListPrivacy.PUBLIC))

    @Test
    fun pickerFocusesWatchLaterAndTogglesTheFocusedPlaylistUntilBack() {
        val watchLater = context.getString(R.string.library_picker_watch_later)
        val family = "local:playlist:family"
        val tabs = listOf(
            LibraryListTab(LOCAL_LIBRARY_LIST_KEY, watchLater, LibraryListTab.Type.WATCHLIST),
            LibraryListTab(family, "Family", LibraryListTab.Type.PERSONAL)
        )
        composeRule.setContent {
            var open by remember { mutableStateOf(true) }
            var membership by remember { mutableStateOf(mapOf(family to true)) }
            NuvioTheme {
                if (open) PosterListPickerDialog(
                    title = "Lists",
                    tabs = tabs,
                    membership = membership,
                    error = null,
                    onToggle = { key -> membership = membership + (key to (membership[key] != true)) },
                    onDismiss = { open = false },
                    onCreate = {}
                )
            }
        }
        fun assertFocusInsideList(label: String) {
            val viewport = composeRule.onNode(hasScrollAction()).getUnclippedBoundsInRoot()
            val button = composeRule.onNodeWithText(label).assertIsFocused().getUnclippedBoundsInRoot()
            assertTrue("Focused $label $button clips at the list edge $viewport",
                button.top >= viewport.top + 1.dp && button.bottom <= viewport.bottom - 1.dp)
        }
        assertFocusInsideList(watchLater)
        composeRule.onNodeWithText(watchLater).assertIsOff().performKeyInput { pressKey(Key.DirectionDown) }
        assertFocusInsideList("Family")
        composeRule.onNodeWithText("Family").assertIsOn().performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.onNodeWithText("Family").assertIsFocused().assertIsOff()
            .performKeyInput { pressKey(Key.DirectionUp) }
        assertFocusInsideList(watchLater)
        composeRule.onNodeWithText(context.getString(R.string.action_save)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.action_cancel)).assertDoesNotExist()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        composeRule.onNodeWithText("Lists").assertDoesNotExist()
    }

    @Test
    fun mdbListEditorOnlyOffersSupportedPrivacyAndFields() {
        composeRule.setContent {
            NuvioTheme {
                ListEditorDialog(LibraryListEditorState(LibraryListEditorState.Mode.CREATE), mdblist, false, {}, {}, {}, {}, {})
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.library_list_name_label)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.library_list_description_label)).assertDoesNotExist()
        composeRule.onNodeWithText("Private").assertIsDisplayed()
        composeRule.onNodeWithText("Public").assertIsDisplayed()
        composeRule.onNodeWithText("Friends").assertDoesNotExist()
        composeRule.onNodeWithText("Link").assertDoesNotExist()
    }

    @Test
    fun traktEditorRetainsDescriptionAndAllPrivacyChoices() {
        composeRule.setContent {
            NuvioTheme {
                ListEditorDialog(LibraryListEditorState(LibraryListEditorState.Mode.EDIT),
                    TrackingListManagementCapabilities(LibraryListPrivacy.entries, true, true), false, {}, {}, {}, {}, {})
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.library_list_description_label)).assertIsDisplayed()
        composeRule.onNodeWithText("Friends").assertIsDisplayed()
        composeRule.onNodeWithText("Link").assertIsDisplayed()
    }

    @Test
    fun mdbListManagementHidesReorderingAndAcceptsRemoteSelection() {
        var selected: String? = null
        composeRule.setContent {
            NuvioTheme {
                ManageListsDialog(
                    tabs = listOf(LibraryListTab("mdblist:list:7", "Private favourites", LibraryListTab.Type.PERSONAL)),
                    capabilities = mdblist, selectedKey = "mdblist:list:7", errorMessage = null, pending = false,
                    onSelect = { selected = it }, onCreate = {}, onEdit = {}, onMoveUp = {}, onMoveDown = {}, onDelete = {}, onDismiss = {}
                )
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.library_manage_lists)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.library_list_move_up)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.library_list_move_down)).assertDoesNotExist()
        composeRule.onNodeWithText("Private favourites").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.runOnIdle { assertEquals("mdblist:list:7", selected) }
    }

    @Test
    fun pendingListOperationDisablesDuplicateManagementActions() {
        composeRule.setContent {
            NuvioTheme {
                ManageListsDialog(emptyList(), mdblist, null, null, true, {}, {}, {}, {}, {}, {}, {})
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.library_list_create)).assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.library_list_edit)).assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.library_list_delete)).assertIsNotEnabled()
    }

    @Test
    fun emptyLibraryAllowsCreatingTheFirstListWithTheRemote() {
        var created = 0
        composeRule.setContent {
            NuvioTheme {
                ManageListsDialog(emptyList(), mdblist, null, null, false, {}, { created++ }, {}, {}, {}, {}, {})
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.library_list_create))
            .assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
        composeRule.runOnIdle { assertEquals(1, created) }
    }
}
