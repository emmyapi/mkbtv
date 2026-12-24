# mkbtv

mkbtv is an Android TV fork of [NuvioTV 1.1.0](https://github.com/NuvioMedia/NuvioTV/tree/1.1.0). It adds a Discover screen designed for the remote, title-based recommendations, and full-screen YouTube trailers.

- **Movie search** pairs the age rating with **Announced**, **In Cinemas** or **Released**. Search and Discover can filter by these worldwide release stages. A digital or physical home release qualifies a movie as **Released**. Movies without distribution dates also appear under **Released** unless their catalog date or year is in the future.
- **Discover** combines a title or actor with filters and sorting in one request. The optional catalog indexes IMDb metadata and US streaming availability. Posters load from their providers.
- **Home** shows recommendations for your whole profile in **For You**, for individual titles in **Because You Watched**, and in three rotating genre rows. On a household profile, scroll right in any of these rows to keep discovering matches. The production countries and original languages of the films and series you have watched influence For You, Because You Watched and the **More Like This** row on title details. On a household profile, Home shows only the rows from Discovery, your media servers and your collections. Rows from other addons stay hidden there; Search and Discover still use them. **Ambient Mode** shuffles every title in those same rows unless you choose catalogs for it.
- **Title details** open the cast directly. More Like This combines related titles with further matches from the household catalog as you scroll. **Play trailer** compares up to three catalog-linked YouTube videos and prefers playable 4K HDR, 4K SDR, 1440p and 1080p formats, with lower resolutions available for older uploads.
- **Playback** supports an optional TorBox Home addon for finding and remembering a verified source for a film or episode. Reopening a source list after one minute starts a background refresh while keeping the existing offers visible. TorBox Home answers from its 24-hour source cache; the refresh chip at the right end of the filter line asks it for a fresh lookup. If TorBox playback stutters, **Settings → Playback → TorBox CDN** runs a speed test on the TV and switches the TorBox account to another CDN through TorBox Home ([guard endpoints](server/torbox-home/README.md#torbox-cdn)). The test covers only European regions and TorBox's global CDNs (BunnyCDN and Cloudflare). During TorBox Home playback, the player's network-check button stops the stream, runs the same test, switches to the fastest CDN and resumes at the same position; pressing it again stops the test without a change.

The companion Discovery server can show a seasonal Home shelf that opens with up to eight editorial picks and eight related movies. Scroll right for more matches. Seasonal viewing history, audience ratings and current charts influence their order. It refills as you watch, draws from films released anywhere in the world, and follows a Copenhagen-time calendar of Danish and international events. The [seasonal recommendations guide](docs/seasonal-home.md) describes the 41 themes and how their films are selected.

Home loads the first page of every enabled shelf once, behind the startup screen. Household rows wait (at most eight seconds) for the Discovery server to confirm the current lineup, so the screen opens with current rows that are not replaced afterwards. While the app stays open, returning to Home keeps the same rows, including when Discovery publishes a new lineup; the next app start shows it. Discovery recalculates the household rows in an hourly background pass after a visit or a finished film or episode. The seasonal row shuffles its eligible titles on each visit. Marking something watched updates your history and feeds into the next refresh. Opening a title and pressing Back preserves your place, including the pages you have loaded. A recalculated row opens on its first card.

Home uses the Modern layout. Under **Settings → Focused poster**, choose **Narrow** to keep the portrait width or **Wide** to start opening a poster as soon as it receives focus, including when entering from the side menu or another row. Moving left or right transfers the extra width to the next poster and blends in its wide artwork. A sliver of the previous poster stays visible until the end of the row. Trailer playback has its own timing.

**Settings** keeps account and profile management, focused poster width, everyday playback controls, content sources and app information together. **Content sources** opens the installed addons and any saved media servers. Existing provider connections continue to supply playback links and subtitles. Text subtitles converted from image subtitles often show song notes as `j“`; mkbtv shows them as ♪ when one starts or ends a line and the subtitle has no other quotation marks, so words such as "Jake" and quoted names stay unchanged. Every subtitle uses the profile's subtitle style: colours, fonts, backgrounds and sizes that a track brings are ignored, while its bold, italics, underline, strike-through and placement on screen stay. Image subtitles such as PGS keep the track's letter shapes, but are scaled so their capitals match the profile's text size and are drawn in the profile's text colour with its outline and background; a subtitle placed away from the bottom keeps its place. ASS/SSA tracks are drawn like other text subtitles, and their vector drawings are left out; the libass renderer, which would draw a track's own styles, is no longer offered. With the mpv engine the profile's font, size, colours and outline replace a track's styles while bold, italics and placement stay, but colour tags written inside a line (such as SRT `<font color>`) still apply there, and image subtitles are drawn as the track made them.

## Build for Android TV

Use JDK 17, Android SDK 36 and the included Gradle wrapper. From a fresh clone, run:

```sh
git clone https://github.com/emmyapi/mkbtv.git
cd mkbtv
./gradlew :app:assembleFullDebug
```

The mkbtv launcher is in the `fullDebug` variant. Gradle writes the APKs under `app/build/outputs/apk/full/debug/`. Choose the APK for your TV’s CPU architecture or the universal APK. A fresh checkout uses the Android SDK’s local debug signing key. To update an existing installation, supply the keystore that signed it. For cloud login and optional provider integrations, use your own settings in `local.properties`. Available property names are listed in [the example configuration](local.example.properties).

To rebuild an ARMv7 Chromecast APK on Linux, keep the same checkout and dedicate a private build directory to it. Configure the original keystore when building an update.

```sh
export MKBTV_BUILD_ROOT="$HOME/.cache/mkbtv/chromecast"
./scripts/build-chromecast
```

The command runs `:app:packageFullDebug` for `armeabi-v7a`, prints the signed APK path and sends Gradle progress to stderr. Keep the build directory between edits to reuse dependencies, compiled classes and packaged resources. Builds sharing that directory run one at a time. Add `--info` to inspect which tasks reran. Use the `:app:assembleFullDebug` command above for full assembly and verification.

For a small mkbtv change, run the existing tests for the behavior you changed. For example, use `./gradlew :app:testFullDebugUnitTest --tests "*SavedLibraryFiltersTest"` for Library filter logic. Reuse an existing case when it exercises the same path. Add a case when it catches a distinct regression. For clipping or remote navigation, check the affected screen with the relevant control focused.

The Home poster regression tests use D-pad input to check entering rows, changing focus and keeping posters narrow. They check the direction of movement, the leading and trailing positions, how the two images blend between posters in a row, and how a card uncovers its wide image when focus changes row. Run them on a test device or emulator with `./gradlew :app:connectedFullDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.nuvio.tv.ui.components.PosterRowExpansionTest`.

## Library playlists

Open **Library** to see the films and series in all your playlists. A title in several playlists appears once in **All**. Select a playlist to see just its titles. **Watch Later** is the default playlist. Use **New playlist** to create another.

On a title’s detail page, press **+** once to add it to Watch Later. Press **✓** once to remove it from Watch Later. Hold the same button to choose any number of playlists. The picker starts on **Watch Later** and saves each change as you make it. Press **Back** to return. Removing a title from its last playlist removes it from Library.

In Library and Discover, moving onto a result collapses the filters. Press **Up** from the first row or **Back** from a result to return to the filters. Use the keyword field or **Voice search** to find titles and cast or refine the selection. For example, say “vis mig gyserfilm” inside a playlist to show its horror movies. Movie cards show an available age rating and the movie’s release stage. Series use their own status. **Added ↓** shows the newest additions first and **Added ↑** the oldest. The date in **All** is the first time you saved a title. Within a playlist it is the date the title joined that list.

To set a viewing order, open a playlist and select **Sort → Manual**. Hold **OK** on a film or series, then choose **Move Up** or **Move Down**. You can keep moving the same title and press **Back** when finished. With filters active, it trades places with the next visible title in that direction. New titles follow the arranged titles. Each playlist keeps its own order when you switch sorts.

Household builds store each profile’s playlists, memberships and manual title order on the configured private Discovery server. Upgrading imports existing Watch Later and custom playlists. The TV keeps a local copy for offline use and sends queued edits when it reconnects.

Open the clock action on a movie’s detail page for **Viewing history**. For a series, hold **OK** on an episode and choose **Viewing history**. Each measured viewing shows its dates, time actually playing and total distinct footage watched. Use **Older** and **Newer** to browse earlier viewings. Imported records and manual watched marks show the date and source available.

A household profile also restores recent searches, dismissed Next Up titles, watched marks and resume positions. Signing into Nuvio keeps watched status and resume positions in sync with the phone. The TV can keep measuring while Discovery is offline. When it reconnects, it sends the viewing and session IDs, device ID, media identity, UTC timestamps, elapsed playing time and watched intervals. Confirmed torrent and file IDs identify the selected source. Player settings and account credentials stay in their existing stores.

## Playback sources and skip markers

Hold **Play** or **Resume** to open the source list. **Last played** marks the file that actually started. **Your choice** appears if your saved manual choice differs. During playback, **Sources** shows the currently playing offer and the pending selection during a switch. On a new episode mkbtv tries the saved season pack first and checks the episode inside it. If the file is unavailable, the household guard tries eligible sources in descending bitrate order.

In the internal player, open the controls and select the flag between **Audio** and **Sources** at the start of a recap, intro or credits. The flag fills in after you mark the start. Choose it again at the end, select the category, adjust either boundary if needed, then send or cancel. Each 0.1-second adjustment moves the paused picture to that boundary. **Test segment** plays from three seconds before the start, skips the marked range, plays three seconds after it and reopens the editor; it adds no lead-in at the file start and no tail at the file end. When you choose **Send to TheIntroDB**, your household Discovery server keeps the marker as the household's local marker for that film or episode and category, then forwards it using its configured TheIntroDB account. Marking the same intro, recap or credits again replaces the local marker and sends the new times once as a correction; TheIntroDB cannot edit an earlier contribution, so it reviews the correction alongside it. A local marker always replaces TheIntroDB's interval of the same category when the file duration matches within one second, so a different edition keeps using public markers. The TV can look up public markers without the TheIntroDB account. Skip prompts otherwise use TheIntroDB markers for the playing film or episode. When TheIntroDB has no matching markers, playback continues without a skip prompt. Automatic skips also require a close runtime match, corroborating chapter boundaries and sufficient community agreement. [Server setup](server/README.md#theintrodb-contributions) · [TheIntroDB](https://theintrodb.org/docs)

## Run the optional services

The [server setup guide](server/README.md) covers the shared catalog, personalized Discovery addon, watch-history export and TorBox Home integration. It describes the database import, nightly updates and registration for each profile.

To enable server-backed Discover and recommendations, set `MKBTV_DISCOVERY_ORIGIN` in `local.properties` before building. Use the exact scheme, host and port of your server, for example `http://192.0.2.10:8387/`, then install the generated addon manifest for the matching profile. The default is empty. Profile history is sent only to the configured origin for that profile. Keep the manifest token on your own devices.

## License and upstream

mkbtv is distributed under the [GNU General Public License v3.0](LICENSE). The original Android TV project is maintained by [NuvioMedia](https://github.com/NuvioMedia/NuvioTV).
