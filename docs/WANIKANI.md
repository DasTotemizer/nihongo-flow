# WaniKani

Nihongo Flow connects to WaniKani with the learner's own personal access token (API v2).
It is **read only**: only GET requests are made, so it never submits reviews or lessons
and never changes WaniKani's schedule.

- **Token:** pasted in Settings › WaniKani. It's checked with `GET /user` before
  anything is saved, then encrypted with an AES-GCM key held in the Android Keystore
  (`TokenVault`). Preferences are excluded from backups (`allowBackup=false`).
- **Sync** (`core:wanikani` `WaniKaniSync`):
  - The first sync downloads the user, subjects and assignments.
  - Later syncs pass `updated_after`, set to when the previous sync started, and merge
    the changes into the cache.
  - All pages are followed. On 429, it waits until `RateLimit-Reset` (at most three times).
  - 401 or 403 means the token is invalid or revoked. The app says so and keeps the
    cached data.
- **Offline:** the cache is one JSON file in app storage (`FileWaniKaniStore`), written
  atomically. The dashboard reads from it, so it works offline and shows when it was
  last updated.
- **Dashboard:** level, reviews waiting and in the next 24 hours, the next review time,
  items by SRS stage, and words learned in both apps.
- **Duplicates and combined cards:**
  - A vocabulary note matches a WaniKani vocabulary subject by its written word.
  - A kanji note matches a WaniKani kanji subject by its character.
  - Only subjects the learner has started count.
  - The back of a matching card shows "Also on WaniKani · Guru · level 3".
  - Each app keeps its own schedule.
- **Disconnect:** deletes the token, the Keystore key and the cache. Cards and progress
  in Nihongo Flow stay as they are.

Tests (`WaniKaniTest`, against a fake server) cover:
- a valid token and an invalid or revoked token;
- pagination and rate limiting;
- incremental sync and the offline state;
- duplicate detection;
- the cache surviving a restart, and disconnecting clearing it.
