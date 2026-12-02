# CloudStream Sync Plugin

CloudStream 3 plugin for cross-device synchronization. Pairs with [CloudStream Sync Server](../cs-sync-server/).

## Features

- **Repository sync** — syncs extension repository URLs across devices
- **Bookmarks** — syncs favorites
- **Resume watching** — syncs playback position and progress
- **Search history** — syncs recent searches
- **Settings** — syncs app preferences

## How It Works

1. **Backup** — reads SharedPreferences, serializes to sorted JSON, pushes to server
2. **Restore** — pulls from server, writes to SharedPreferences, fires reload events
3. **Merge** — timestamp-based conflict resolution (newest wins per key)
4. **Polling** — checks for changes every 30 seconds
5. **Lifecycle** — syncs on app resume (merge) and app exit when local changes are dirty

## Direction and conflict behavior

- A category direction is active only when both its global switch and its category switch are enabled. Manual sync does not override either switch. With both global switches off, sync cycles make no manifest/category calls. Explicit device management in Settings can still read or register device metadata; this does not upload or restore category data.
- All automatic and manual entry points use the same live-snapshot merge. Restore writes happen only when restore is enabled; category PUTs happen only when backup is enabled. A restore-only cycle may read cloud data to merge conflicts, but never uploads it.
- Cloud payloads are parsed and, when hashes are present, checked against the uncompressed raw JSON hash in the manifest before restore or push. An unavailable manifest/category or invalid payload is not treated as an empty cloud backup. Preference keys beginning with `CLOUDSYNC_` are client-owned and excluded from backup, restore, and sync-change detection; backup-enabled clients remove legacy copies with a normal conditional category PUT. Restore-only clients ignore them but cannot clean the server copy.
- Dynamic-record deletions (bookmarks, resume watching, and search history) use a per-account, per-key acknowledged value-hash baseline. A deletion is inferred only when the local value still matches that key's acknowledged value and the validated cloud snapshot omits it; unrelated local edits and equal-second server timestamps do not suppress or resurrect it. First sync after migration from unscoped state is conservative and infers no deletions. Full deletion sends a valid empty backup payload, not a server DELETE. New local/cloud keys survive. Settings and repository preferences remain static: missing keys are preserved rather than bulk-deleted.
- Acknowledged category hashes, server timestamps, known keys, and per-key value hashes are stored under a digest of the server-and-token identity. Account snapshots are passed explicitly to baseline reads/writes; legacy unscoped baselines are not used as deletion authority. The store retains at most eight recent account identities; an evicted account starts conservatively with no deletion baseline.
- The normal preference debounce remains 2 seconds and polling remains 30 seconds. Transient failures, including a conditional-write `412`, share 30/60/120/240/300-second automatic backoff. A permanent failure such as `401` blocks all automatic retries for the cycle, even if another category failed transiently; credentials changes reset the gate and a manual sync can retry.
- When GET manifest advertises `X-Sync-Conditional-Writes: hash-v1`, category PUTs include the exact observed manifest hash (`X-Sync-Base-Hash`) or `X-Sync-If-Absent: true`. A stale write is rejected and the client refetches/remerges on retry; it also requests `Prefer: return=minimal`.
- Servers without that capability retain legacy last-write-wins behavior, so concurrent-write protection is not guaranteed. Even on capable servers, every writer must honor CAS; legacy unconditional clients and whole-manifest writers can bypass it.
- Restore precomputes the merge and serialization off Main, then performs fresh `SharedPreferences.all` reads, comparisons, account/restore-permission checks, and editor `apply()` calls in one non-suspending Main-thread turn. This serializes the final check/write against normal Main/UI preference writes. `SharedPreferences` has no atomic compare-and-swap, so independent background writers can still race; there is no perfect guarantee. Listener callbacks are delivered on Main, and dirty suppression matches only exact restore-written values. Any key skipped because local state changed remains dirty and is not acknowledged as restored.

## Setup

1. Deploy the [sync server](../cs-sync-server/)
2. In CloudStream: Settings → Extensions → CloudStream Sync
3. Click the gear icon, enter:
   - **Server URL** — your server address (e.g. `https://sync.example.com`)
   - **Token** — any unique string (auto-registers if server allows open registration)
   - **Device name** — friendly name for this device
4. Toggle "Backup" and/or "Restore"
5. Select which categories to sync

## Device identity and activity

- A saved nonblank device ID is preserved. New installs continue using the legacy Android ID hash when available; if Android ID is unavailable, a random install ID is stored locally and remains stable across cloud logout. It is not part of cloud credentials or backup data.
- Existing cloned or previously colliding IDs are not silently changed or deleted. This fallback does not split such records; recovery requires an explicit identity reset/re-registration workflow or server-side cleanup, which this change does not perform.
- The device list shows server `lastActive` activity, updated by connection/registration heartbeats (throttled to about 60 seconds), not the time of the last data sync. Future or invalid activity values are shown as unknown or a clock mismatch rather than a negative age.
- Device-list refresh is bounded: one GET, and only when this device is missing from a valid list, at most one registration PUT followed by one confirming GET. Saving credentials performs one registration PUT and a list GET without a second repair PUT. Failed reads and registrations remain visible in Settings.
- Device registration/listing is administrative metadata and is independent of Backup/Restore switches. Opening Settings may read the device list even when all data directions are off; no category data is uploaded or restored for that reason. Removing another device from the list does not revoke its token; disconnect that device from the server first or it may register again.

## Build

```bash
./gradlew SyncPlugin:make
```

Output: `SyncPlugin/build/outputs/plugin/cloudsync.cs3`

## Діагностика

У налаштуваннях плагіна (розділ «Діагностика») є перемикач **«Детальний лог
синхронізації»**. Увімкніть його, натисніть «Синхронізувати зараз» і дивіться
Logcat за фільтром `CloudSync`. Лог показує кожне рішення синхронізації:

- `markDirty(...)` — зміну якої категорії помічено;
- `merge: start ... dirty=[...]` — що планується синхронізувати;
- `merge <category>: storedHash=... liveHash=... cloudHash=...` — порівняння
  збереженого, живого та хмарного хешів;
- `merge fetch <category>: local data differs from cloud` — виявлено
  невідправлені локальні зміни;
- `merge: pushing [...]` / `PUT <category> -> HTTP 200 ... server ts=...` —
  результат відправлення.

Помилки (`Log.e`) пишуться завжди, незалежно від перемикача. Токен у логи
ніколи не потрапляє.

## Architecture

```
SyncPlugin/
  src/main/kotlin/com/lagradost/sync/
    CloudSyncPlugin.kt   # Plugin entry: polling, push/pull/merge, lifecycle
    SyncNetwork.kt       # HTTP client, gzip, Gson parsing
    SyncBackup.kt        # Backup/restore, key classification, merge logic
    SyncStorage.kt       # Credentials + account-scoped acknowledged baselines
    SyncSettings.kt      # Bottom sheet UI (BottomSheetDialog)
    SyncData.kt          # Data classes (Gson @SerializedName)
  src/main/res/
    layout/              # settings.xml, sync_cat_row.xml, sync_device.xml, sync_creds.xml
    drawable/            # icons
```
