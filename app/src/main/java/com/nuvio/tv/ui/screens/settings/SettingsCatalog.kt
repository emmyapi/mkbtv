package com.nuvio.tv.ui.screens.settings

internal enum class SettingsRailGroup {
    YOU,
    WATCH,
    SYSTEM
}

internal enum class SettingsPanel(val group: SettingsRailGroup) {
    ACCOUNT(SettingsRailGroup.YOU),
    PROFILES(SettingsRailGroup.YOU),
    FOCUSED_POSTER(SettingsRailGroup.WATCH),
    PLAYBACK(SettingsRailGroup.WATCH),
    SOURCES(SettingsRailGroup.WATCH),
    ABOUT(SettingsRailGroup.SYSTEM)
}

internal fun visibleSettingsCategories(isPrimaryProfile: Boolean): List<SettingsPanel> =
    SettingsPanel.entries.filter { isPrimaryProfile || it.group != SettingsRailGroup.YOU }

internal fun List<SettingsPanel>.startsNewGroup(index: Int): Boolean =
    index > 0 && this[index - 1].group != this[index].group

internal fun List<SettingsPanel>.restorePanel(savedName: String?): SettingsPanel =
    firstOrNull { it.name == savedName } ?: first()

// Android can still unmarshal the enum stored in a previous version's saved Settings bundle.
// New panels are saved by name, so future removals can fall back to the first available panel.
@Suppress("unused")
private enum class SettingsCategory {
    ACCOUNT, PROFILES, WATCH_PARTY, APPEARANCE, LAYOUT, CONTENT_DISCOVERY, PLAYBACK,
    INTEGRATION, TRACKING, ADVANCED, ABOUT, DEBUG, EXPERIENCE
}
