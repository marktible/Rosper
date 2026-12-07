# Rosper Continuous Improvement Log

Tracks every engineering, UX, and architectural cycle—including what changed, why, measured impact, and ideas intentionally rejected or removed so future sessions don't repeat them.

---

## Cycle 1 — Data Safety, Library Correctness & Native Core Subtraction

### What changed & why
1. **Fixed silent Trash retention wipe & reload race** ([TrashRetention.java](app/src/main/java/dev/rosper/gallery/TrashRetention.java), [Library.java](app/src/main/java/dev/rosper/gallery/Library.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java)):
   - `Library.readMedia(true)` previously returned an empty list on `SecurityException` or a null cursor, causing `TrashRetention.syncBackground()` to treat Trash as empty and erase all persisted retention timers and snoozes (even on first launch before permissions were granted). Added `Library.trashedWithStatus()` with an explicit `complete` flag and guarded `syncBackground(trash, authoritative)` so non-authoritative reads never prune persisted state.
   - Added a `token != generation` staleness check in `MainActivity.reload()` before `syncBackground()` so superseded reloads cannot overwrite newer trash state.
   - Added lock-free `TrashRetention.Snapshot` for batch Trash row rendering in `Timeline.show()` (eliminating `2 * N` `prefsLock` acquisitions per render) and reused `trashSummary` in `buildTrashBanner()` instead of computing `retention.summarize()` twice back-to-back.
2. **Hardened `Library` media/SAF indexing & grouping** ([Library.java](app/src/main/java/dev/rosper/gallery/Library.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java)):
   - Included trashed `.jxl`/`.jpxl` files (`media_type = 0`) in Trash queries and added `"external_primary"` fallback when `volume_name` is null/empty.
   - Skipped noisy `.thumbnails`/`.trash*`/`.trashed*` directories during SAF `readTree()` scans and isolated `RuntimeException` per folder/directory so one broken `DocumentsProvider` cannot abort library loading.
   - Upgraded deduplication to preserve distinct `"Untitled"` files by URI and prefer writable SAF documents over read-only MediaStore `Files` (`media_type = 0`) entries while keeping MediaStore `images`/`video` URIs primary.
   - Tightened burst detection (`burstPrefixEnd`) to require a separator (`_`, `-`, `.`, or space) before `"burst"`, preventing false grouping of words like `sunburst001.jpg`, and re-sorted stacks when `_COVER` promotion or Favorites filtering changes a stack's cover timestamp (preventing duplicate date section headers).
3. **Subtracted dead native code & duplicate C CMS** ([native/Cargo.toml](native/Cargo.toml), [native/src/lib.rs](native/src/lib.rs), [Native.java](app/src/main/java/dev/rosper/gallery/Native.java)):
   - Deleted unused `native/src/catalog.rs` (174 lines) and unused `Native.group` JNI binding (superseded by `Library.groupStacks`).
   - Switched `jxl-oxide` from `lcms2` (static C build) to `moxcms` (pure Rust, already linked by `hayro-jpeg2000`), removing a duplicate CMS and all C cross-compilation from `librosper.so`.
   - Measured native `.so` size reduction: `arm64-v8a` 5.3 MB → 5.0 MB, `armeabi-v7a` 3.9 MB → 3.7 MB, `x86_64` 6.2 MB → 6.0 MB.

### Verification
- `cargo test`: 29 passed, 0 failed (1 pre-existing ignored `decode_corpus`).
- `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (35 JVM unit tests pass, 0 code/manifest lint warnings).
