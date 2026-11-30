package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings

internal typealias PlaybackSettingsUpdate = (suspend PlaybackSettingsViewModel.() -> Unit) -> Unit

internal val PlayerSettings.usesExoPlayerEngine: Boolean
    get() = internalPlayerEngine == InternalPlayerEngine.EXOPLAYER ||
        internalPlayerEngine == InternalPlayerEngine.AUTO

internal val PlayerSettings.usesMpvEngine: Boolean
    get() = internalPlayerEngine == InternalPlayerEngine.MVP_PLAYER ||
        internalPlayerEngine == InternalPlayerEngine.AUTO

internal enum class PlaybackDialog {
    PLAYER_PREFERENCE,
    INTERNAL_ENGINE,
    STREAM_AUTO_PLAY_MODE,
    STREAM_AUTO_PLAY_SOURCE,
    STREAM_AUTO_PLAY_ADDONS,
    STREAM_AUTO_PLAY_PLUGINS,
    STREAM_REGEX,
    REUSE_LAST_LINK_CACHE,
    NEXT_EPISODE_THRESHOLD_MODE,
    AUDIO_LANGUAGE,
    SECONDARY_AUDIO_LANGUAGE,
    DECODER_PRIORITY,
    AUDIO_OUTPUT_CHANNELS,
    DOWNMIX_LFE_LEVEL,
    NIGHT_MODE,
    SUBTITLE_LANGUAGE,
    SECONDARY_SUBTITLE_LANGUAGE,
    SUBTITLE_TEXT_COLOR,
    SUBTITLE_BACKGROUND_COLOR,
    SUBTITLE_OUTLINE_COLOR,
    SUBTITLE_HDR_TEXT_COLOR,
    LIBASS_RENDER_TYPE,
    LIBASS_RENDER_SCALE,
    LIBASS_RENDER_MODE,
    FRAME_RATE_MATCHING,
    DV7_HANDLING_MODE,
    MPV_HARDWARE_DECODE_MODE,
    P2P_CONSENT,
    TORRENT_PROFILE,
    TORRENT_CACHE_SIZE
}
