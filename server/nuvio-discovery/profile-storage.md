# Discovery profile storage

Discovery keeps private data in `data/profiles.sqlite3` below its existing root. Its profile addresses still come from `config.json`. The catalog updater can replace the separate public media database. Existing IMDb and TMDB aliases learned from verified cached metadata survive a cache rebuild. The standard Nuvio Android client continues using its account.

## Data owned by the profile

| Input | Data and interpretation |
|---|---|
| `native-library.json` | Native playlists, display order, card metadata, memberships, manual ranks, added times, first import, removed lists and memberships, revision and acknowledged offline operation IDs. A verified account library can seed a fresh profile once. A migrated native profile keeps its own lists. |
| Account exporter | Verified generation checksum, capture time, library, watched and progress observations. Changes, removals and reappearances are stored in chronological order. Repeated snapshots share their unchanged observations. Raw source dates can include inferred Stremio episode dates. |
| `profile-state.json` changes | Current watched status, episode or movie position, duration, optional video ID, source time and origin. Ordered cloud delta IDs and tombstones reconcile the existing Nuvio account changes. The TV can page current state through `readState`. |
| `session.json` | Existing bounded, title-level watch summaries for quick recommendation refreshes on phone and TV. |
| Confirmed source | Chosen and played torrent, file, offer and display label per item. A verified explicit pack selection belongs to its series season. The TV resolves playback links when needed. |
| Player checkpoints | Session, viewing and device IDs, UTC play span, cumulative active milliseconds, position, duration and merged media ranges. A viewing can include several resumed sessions. Its history row reports total active time and the union of media intervals. |
| `readHistory` | Descending pages of measured viewings and dated manual, TV, cloud and export observations for one film or episode. Unmeasured observations have null active and unique times. Old source timestamps describe observations and can be inferred. |
| Personal selections | Profile-scoped recent search terms and Continue Watching dismissals the TV supplied. Timestamped removals let another TV clear an old dismissal. Settings and account sessions have separate owners. |
| Segment overrides | The latest `intro`, `recap` and `credits` marker for each canonical media item in the shared database. The category key includes the episode for TV. A later marker replaces its local times; playback applies it only when the file duration matches within one second. The table also retains the latest TheIntroDB receipt and the times it covers: changed times are sent once as a correction, identical times are not sent again. |

Scope private profile files and online backups to the service account. Native cards can include private artwork or addon locators from the original client. Deploy the companion Python modules together.

## Cutover and rollback

1. Copy the existing Discovery root and verified history export to private, isolated directories. Stop writers to this copy. Run both commands below. The comparison checks the full native representation, including revision and receipts, and checks every current exported watched and progress item. Both commands return counts and fail with a nonzero exit code for a mismatch.
2. On the service host, take a fresh backup and stop the old Discovery process. Run the same migration and comparison against the latest files, then start the new server with the original root and config. Do the comparison before accepting new client changes. `migrate` is retryable. Each profile's native reader imports under the same advisory lock as the old writer. New native writes go to SQLite.
3. For rollback, stop new writers, create an online backup, then run `rollback-libraries` to a new directory. Use that directory as the reverted service's `data/native-library`. It contains the latest native edits, acknowledgements and tombstones. Retain the SQLite copy with newer viewing and source records. Preserve edits to the reverted native files when planning another upgrade.

```sh
python3 profile_admin.py migrate --root "$discovery_copy" --history "$export_copy"
python3 profile_admin.py compare-cutover --root "$discovery_copy" --history "$export_copy"
python3 profile_admin.py rollback-libraries --root "$discovery_copy" --file "$new_native_directory"
```

## Backup and restore

Run online backup before the existing Restic job starts, require successful exit and include the completed copy in both backup targets. SQLite copies the active database into a mode-0600 temporary file. The command checks SQLite integrity and foreign keys, adds a UTC creation timestamp to the copy and publishes with an atomic rename. The freshness check reads the embedded timestamp. Use a short window appropriate to the interval between this backup and Restic.

```sh
python3 profile_admin.py backup --root "$discovery_root" --file "$profile_backup"
python3 profile_admin.py verify --file "$profile_backup" --max-age-hours 2
python3 profile_admin.py restore --root "$isolated_discovery" --file "$restored_snapshot_copy"
```

Restore from a named snapshot into an isolated root with no existing profile database. Supply the original protected Discovery config and verified export history for the full server. Use a loopback listener and isolated catalog paths for the drill. Through the profile-token API, compare native list IDs, membership and manual ranks, then read a known episode and compare its position and duration. Repeat from the other target. Keep the legacy native files and exports through acceptance.

The offline Discovery tests include a migration and restore through these HTTP endpoints, checksum failure and interruption, multi-device cloud deletes, source choices and overlapping media ranges. Run them with `python3 -m unittest discover -s server/nuvio-discovery` from the repository root.
