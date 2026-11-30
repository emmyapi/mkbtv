package com.nuvio.tv.ui.screens.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsCatalogTest {
    private val householdSettings = listOf(
        SettingsPanel.FOCUSED_POSTER,
        SettingsPanel.PLAYBACK,
        SettingsPanel.SOURCES,
        SettingsPanel.ABOUT
    )

    @Test
    fun `the primary profile can also manage the account and profiles`() {
        assertEquals(
            listOf(SettingsPanel.ACCOUNT, SettingsPanel.PROFILES) + householdSettings,
            visibleSettingsCategories(isPrimaryProfile = true)
        )
    }

    @Test
    fun `other profiles see only viewing preferences sources and app information`() {
        assertEquals(householdSettings, visibleSettingsCategories(isPrimaryProfile = false))
    }

    @Test
    fun `only adjacent categories from different groups have dividers`() {
        val primary = visibleSettingsCategories(isPrimaryProfile = true)
        val secondary = visibleSettingsCategories(isPrimaryProfile = false)
        assertEquals(listOf(2, 5), primary.indices.filter(primary::startsNewGroup))
        assertEquals(listOf(3), secondary.indices.filter(secondary::startsNewGroup))
    }

    @Test
    fun `returning to a retired or restricted panel shows the first available panel`() {
        val primary = visibleSettingsCategories(isPrimaryProfile = true)
        val secondary = visibleSettingsCategories(isPrimaryProfile = false)
        assertEquals(SettingsPanel.ACCOUNT, primary.restorePanel("LAYOUT"))
        assertEquals(SettingsPanel.FOCUSED_POSTER, secondary.restorePanel("ACCOUNT"))
        assertEquals(SettingsPanel.PLAYBACK, secondary.restorePanel("PLAYBACK"))
    }
}
