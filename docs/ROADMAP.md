# Roadmap

Phases follow the product spec (section 23). Each stage is a pull request, reviewed before
the next starts.

## Stage 1: foundation and no-guilt engine (merged)

- [x] Multi-module Gradle project, version catalog, CI with debug APK artifact
- [x] FSRS scheduler via java-fsrs, verified against reference cases
- [x] Parameter safeguards (bounds, minimum real history)
- [x] Workload manager: session limits, prioritisation, fairness, deferral accounting
- [x] Missed-day recovery with ease-in ramp and adaptive new cards
- [x] Holiday Mode rules: full, casual, indefinite pause, end and return
- [x] Android shell: theme (light and dark), five-tab navigation, Home driven by the engine
- [x] Guilt-free copy check

## Stage 2: Phase 1 core app and Phase 2 screens (merged)

- [x] `core:study`: decks, notes, card generation, cloze parsing, Japanese text
      normalisation, duplicate detection, review sessions, statistics
- [x] Room database (spec section 21 tables), schema exported, no destructive fallback
- [x] Persistence test: decks, cards, history, settings and holidays survive a restart
- [x] Deck management: create, rename, delete, search
- [x] Card creation and editing for vocabulary, kanji, grammar, Q&A, both-ways and cloze
- [x] Review screen: reveal, four ratings with next-interval preview, swipe, keyboard
- [x] Home on real data: plan, recovery progress, holiday strip, session size choice
- [x] Holiday Mode screen: full, casual, pause; plan ahead, change, end, cancel
- [x] Settings: session length, review cap, new cards, pacing, study days, directions,
      memory target
- [x] Progress: milestones, actual results, FSRS estimates, the full picture for today
- [x] Built-in "First steps" starter deck written for this app
- [ ] Migration tests (there is only schema version 1 so far)
- [ ] Hilt: replaced for now by a small manual `AppContainer`; revisit if wiring grows

## Stage 3: Anki import (merged)

- [x] `.apkg` and `.colpkg` in all three Anki formats (anki2, anki21, zstd anki21b), with media
- [x] `.csv` and `.txt`, including Anki's text export headers
- [x] Preview: note types, counts, history, media; editable card type and field mapping
- [x] Duplicate detection, and re-importing the same deck updates in place
- [x] Fresh start, or keep progress by replaying the real review log through FSRS
- [x] Tests on packages made by the real Anki library, on the JVM and through Android SQLite
- [x] Opening .apkg files straight from a file manager or browser ("Open with")
- [x] Audio and picture playback for imported cards (autoplay plus a replay button)
- [x] Study a single deck from its page

## Phase 4: Deck Library and Kaishi

- [x] Kaishi listing with credit, licence status and the official source
- [x] Guided download, then "Open with" or pick the file; installed state with Study and Open
- [x] Downloads credited to their authors and updated in place on re-import
- [ ] One-tap download: only if the authors grant permission

## Phase 5: WaniKani (read only)

- [x] Connect with a personal access token, checked before saving, encrypted with a Keystore key
- [x] Incremental sync of user, subjects and assignments; pagination; rate limits
- [x] Offline cache and dashboard (level, reviews, SRS stages, next review)
- [x] Words in both apps found, and shown on their cards; schedules stay separate
- [x] Disconnect removes the token and cached data
- See [WANIKANI.md](WANIKANI.md)

## Phase 6: Japanese features

- [x] JLPT levels from a JLPT field or Anki-style tags (`JLPT_N5`, `JLPT::N4`), on cards and in Progress
- [x] Kanji, grammar, cloze and custom cards (since stage 2; the cloze pattern fixed for Android)
- [x] Listening review: opt-in direction; each word with a recording gets a card that plays it first
- [x] Audio: recordings play on reveal with "Play again"; the phone's Japanese voice reads words without one (can be switched off)
- [ ] AI example sentences: left out for now at Lee's choice (would use the learner's own key)

## Then

- Phase 7 (built): a daily study reminder (only when cards are actually due), backup to
  one file and restore with an automatic safety copy, a read-only data check that can add
  missing cards, and a spoken label for revealing the answer.

- After Phase 7 (built): "Fit to my memory" fits FSRS's parameters to the learner's own
  answers on the phone, compares them on held-back cards, and applies them only if chosen.
  See [SCHEDULING.md](SCHEDULING.md).

- Learning new words so they stick (built, from Lee's request): a new word is shown in full,
  untested, then checked after a couple of other cards; hints on the question side; "Not
  yet" repeats it the same day; fewer new words a day while recent ones aren't remembered
  the next day (40% or 60% of the usual number, back to normal by itself; can be switched
  off). Scheduling itself is unchanged: hints and introductions are never ratings.
- Start a deck again (built): only the cards that keep being forgotten, or the whole deck.
  A backup is saved first and can be brought back from Settings › Backup; history is kept.

## Open decisions

- AI examples: which provider, and whether through a small personal backend or a
  user-supplied key (never embedded in the app).
- Cloud sync: whether to build an optional backend at all, or start with file-based
  backup and restore only.
