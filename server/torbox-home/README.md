# TorBox Home

This optional mkbtv playback addon checks source metadata against your TorBox cache. It verifies the selected file before redirecting the player to TorBox. The player chooses an audio track after opening the video. The guard requests cached files only and caps estimated bitrate at 80 Mbit/s by default.

The source list starts with the highest average bitrate within the cap. The guard calculates that rate from the selected file's byte count and the catalog runtime for the movie or episode. Sources with an unknown rate follow those with a calculated rate. Ties use the existing tiers (4K HDR/DV, other 4K, 1080 HDR/DV, other 1080, remaining resolutions), then verified file size. When TorBox supplies a nonempty file list, the selected video must match exactly one entry.

When a profile remembers a file, the guard identifies it across providers and checks its torrent and episode again on playback. A series stream request may carry a `pack` parameter with its title-bound opaque torrent ID. If an index omits that torrent, the guard checks the account's existing cached inventory for a single matching episode. Signed playback URLs are issued afresh.

Play automatically repeats a TorBox Home source lookup once when a provider is temporarily unavailable or returns an empty list. The guard shares pending provider lookups and caches positive provider results for one minute. It keeps a complete, non-empty source list for each title for 24 hours; a stream request with `refresh=1` looks the title up again and replaces it. Playback links stay valid for 30 hours, and playback still adds the file only if TorBox has it cached. The next lookup can fetch fresh results from providers that failed or returned nothing. If some sources have already been verified, the guard can return them while another provider is unavailable. TorBox cache checks use batches of up to 100 hashes with at most four requests in flight. If a batch's file listing exceeds the response limit, the guard splits it into smaller batches before falling back to a cache-only check for a single oversized torrent; the other offers keep exact-file and bitrate checks.

## Configure the addon

On a Linux host reachable from the TV, install Python 3.10 or newer. The guard uses the Python standard library.

1. Import [aiostreams-profile.json](aiostreams-profile.json) into your AIOStreams instance and save the profile. It configures Torrentio's raw stream metadata and the Prism formatter used for release descriptions. Copy the profile's manifest URL and remove its final `/manifest.json` to get `AIO_UPSTREAM`.
2. Generate two independent keys in a private file. Run this once in Bash. The shell's noclobber setting protects keys from an earlier installation.

   ```bash
   install -d -m 700 "$HOME/.config/mkbtv"
   (
     umask 077
     set -C
     for name in GUARD_ACCESS_KEY GUARD_SIGNING_KEY; do
       printf '%s=%s\n' "$name" "$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
     done > "$HOME/.config/mkbtv/torbox-home.env"
   )
   ```

3. Open that file in an editor. Append these settings, replacing the placeholders. Use the host's private IPv4 address for the listener and the origin the TV will reach. The default port is 4301. The access key is part of the private addon URL, and the signing key stays on the server.

   ```sh
   GUARD_LISTEN_HOST='<server LAN IPv4>'
   GUARD_BASE_URL='http://<server LAN IPv4>:4301'
   AIO_UPSTREAM='<your AIOStreams profile base URL>'
   TORBOX_API_KEY='<your TorBox API key>'
   ```

   To enable Comet or MediaFusion, append `COMET_UPSTREAM` or `MEDIAFUSION_UPSTREAM` with the configured TorBox profile's HTTPS base URL. The guard supports profiles from `comet.elfhosted.com` and `mediafusion.elfhosted.com`. Strip the final `/manifest.json` from each. To change the bitrate cap, set `GUARD_MAX_MBIT`. To use another port, set `GUARD_PORT` and update `GUARD_BASE_URL`.

4. From this directory, load the settings and start the guard. The health endpoint at `/health` returns `{"ok": true}` when the listener is ready.

   ```sh
   set -a
   . "$HOME/.config/mkbtv/torbox-home.env"
   set +a
   python3 -B guard.py
   ```

5. In mkbtv's addon manager install `<GUARD_BASE_URL>/<GUARD_ACCESS_KEY>/manifest.json`. Use TorBox Home as the playback addon and keep the raw AIOStreams profile on the server. The Android client recognizes the name `TorBox Home` and the manifest ID `local.mkb.torboxhome`. Keep access on your trusted LAN. Private manifest URLs and signed playback URLs grant access to anyone who has them.

## Reconnects and logs

A playback request reuses the TorBox link for the same file for 10 minutes; a link still answered after 21 minutes when this was measured. The torrent and file that passed the cache-only creation and identity checks are kept for 6 hours, so a later link for that file needs one TorBox call instead of three. A link request TorBox refuses drops that entry and repeats the full checks; while TorBox throttles (429), answers 502–504 or cannot be reached, the entry stays and the request fails without further calls. A torrent TorBox reports as uncached is never offered. When TorBox answers 429 or 5xx with a `Retry-After` of at most 3 seconds, the guard waits and retries once.

mkbtv remembers the delivery link a play URL redirected to and reconnects to the CDN directly. Any failure on that link sends the same request through TorBox Home again, and so does the next reconnect after a TorBox CDN body stalled for 8 seconds or delivered under 3 Mbit/s.

The guard writes one JSON line per request and TorBox call to standard error, for example `{"event":"request","route":"play","status":302,"ms":41}` and `{"event":"torbox","endpoint":"torrents/requestdl","ok":true,"ms":380}`. `resolve` lines name whether a link came from the link cache, the verified file or the full checks. Lines never contain URLs, tokens, keys or hashes. With Docker, read them with `docker logs <guard container>`.

## TorBox CDN

mkbtv's **Settings → Playback → TorBox CDN** reads and changes the TorBox account's CDN through two endpoints under the private access prefix. Both use the account key on the server; the TV never receives it.

- `GET <GUARD_BASE_URL>/<GUARD_ACCESS_KEY>/cdn` returns `{"selection": "weur", "torbox_value": "weur", "allowed": ["auto", ...]}`. `selection` is `auto` or a lowercase region code from TorBox's public speed test list, or `null` when TorBox stores a value the guard does not recognise; `torbox_value` is TorBox's stored value.
- `POST` to the same URL with `Content-Type: application/json` and the body `{"selection": "hare"}` sends only `{"cdn_selection": ...}` to TorBox, reads the setting back and returns the same object as `GET`. `allowed` lists `auto` and the regions in the current speed test list (`hare` is BunnyCDN, `erth` is Cloudflare); while that list is unreachable the guard accepts TorBox's documented regions.

Errors are `{"error": "..."}` with status 400 (unsupported value or malformed body), 411, 413 (body over 1 KB), 415 (not JSON) or 502 (TorBox refused or did not confirm the change; a mismatched read-back adds `selection` and `torbox_value`). After TorBox accepts a change the guard forgets its remembered links, so the next playback request gets a link from the new CDN. mkbtv also forgets the delivery links it reuses for reconnects. `cdn_to_torbox` and `cdn_from_torbox` in `guard.py` hold the value mapping; `auto` is sent as the string `auto`.

## Tests

Run the offline suite from this directory. It uses synthetic TorBox responses and a temporary loopback HTTP server.

```sh
python3 -B -m unittest discover -s tests
```
