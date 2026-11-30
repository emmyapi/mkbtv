package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HomeDesignMigrationTest {
    @Test
    fun `fresh layouts use the saved TV presentation`() = runTest {
        val layout = layoutDesignMigration(existingFile = false).migrate(emptyPreferences())
        assertEquals(true, layout[modernHeroFullScreenBackdropKey])
        assertEquals(true, layout[heroDescriptionAutoScrollEnabledKey])
        assertEquals(false, layout[catalogTypeSuffixEnabledKey])
        assertEquals(true, layout[blurUnwatchedEpisodesKey])
        assertEquals(1, layout[focusedPosterBackdropExpandDelaySecondsKey])

        val theme = themeDesignMigration(existingFile = false).migrate(emptyPreferences())
        assertEquals("WHITE", theme[themeKey])
        assertEquals(true, theme[amoledModeKey])
        assertEquals(true, theme[amoledSurfacesModeKey])
    }

    @Test
    fun `upgrade preserves stored choices and the previous implicit values`() = runTest {
        val layoutMigration = layoutDesignMigration(existingFile = true)
        val catalog = stringPreferencesKey("hero_catalog_key")
        val width = booleanPreferencesKey("focused_poster_backdrop_expand_enabled")
        val layout = layoutMigration.migrate(preferencesOf(
            catalog to "movies",
            width to false,
            heroDescriptionAutoScrollEnabledKey to true,
            focusedPosterBackdropExpandDelaySecondsKey to 7
        ))
        assertEquals("movies", layout[catalog])
        assertEquals(false, layout[width])
        assertEquals(false, layout[modernHeroFullScreenBackdropKey])
        assertEquals(true, layout[heroDescriptionAutoScrollEnabledKey])
        assertEquals(true, layout[catalogTypeSuffixEnabledKey])
        assertEquals(false, layout[blurUnwatchedEpisodesKey])
        assertEquals(7, layout[focusedPosterBackdropExpandDelaySecondsKey])
        assertFalse(layoutMigration.shouldMigrate(layout))

        val colors = stringPreferencesKey("custom_theme_colors")
        val themeMigration = themeDesignMigration(existingFile = true)
        val theme = themeMigration.migrate(preferencesOf(colors to "custom", amoledModeKey to true))
        assertEquals("custom", theme[colors])
        assertNull(theme[themeKey])
        assertEquals(true, theme[amoledModeKey])
        assertEquals(false, theme[amoledSurfacesModeKey])
        assertFalse(themeMigration.shouldMigrate(theme))
    }
}
