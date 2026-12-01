package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.domain.model.HOUSEHOLD_ADDON
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectAutoPlayWatchdogPolicyTest {
    @Test
    fun `returning to picker clears the pending playback target and retains the available list`() {
        val stream = Stream("1080p", null, null, "http://example.test/stream", null, null, null, null, null,
            HOUSEHOLD_ADDON, null)
        val offers = listOf(stream)
        val state = StreamScreenUiState(
            autoPlayStream = stream,
            allStreams = offers,
            filteredStreams = offers,
            isDirectAutoPlayFlow = true,
            showDirectAutoPlayOverlay = true
        )
        val picker = DirectAutoPlayWatchdogPolicy.fallBackToPicker(state)
        assertNull(picker.autoPlayStream)
        assertFalse(picker.isDirectAutoPlayFlow)
        assertFalse(picker.showDirectAutoPlayOverlay)
        assertEquals(offers, picker.allStreams)
        assertEquals(offers, picker.filteredStreams)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `watchdog waits until host returns to foreground`() = runTest {
        val foreground = MutableStateFlow(false)
        val waiter = async {
            DirectAutoPlayWatchdogPolicy.awaitForeground(foreground)
        }

        runCurrent()
        assertFalse(waiter.isCompleted)

        foreground.value = true
        runCurrent()

        assertTrue(waiter.isCompleted)
    }

    @Test
    fun `resolved visible overlay is torn down only in foreground`() {
        assertTrue(
            DirectAutoPlayWatchdogPolicy.shouldTearDownResolvedTarget(
                resolvedAutoPlayTarget = true,
                hostInForeground = true,
                showDirectAutoPlayOverlay = true,
                externalPlayerOverlayVisible = false
            )
        )
        assertFalse(
            DirectAutoPlayWatchdogPolicy.shouldTearDownResolvedTarget(
                resolvedAutoPlayTarget = true,
                hostInForeground = false,
                showDirectAutoPlayOverlay = true,
                externalPlayerOverlayVisible = false
            )
        )
    }
}
