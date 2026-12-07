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

---

## Cycle 2 — Image Pipeline, Thumbnail Speed, RAW Previews & Rust Decode Overhaul

### What changed & why
1. **Eliminated JXL banded cache-thrashing, streamed fallback I/O & enabled JP2 wavelet skipping** ([native/src/decoder.rs](native/src/decoder.rs)):
   - Raised `BASE_BAND_PIXELS` / `MAX_BAND_PIXELS` from `4M`–`12M` to `8M`–`24M` so standard 12MP–24MP smartphone JXL photos decode in a single pass instead of calling `set_image_region()` per strip (which wiped `jxl-oxide`'s `LfGlobal`/`HfGlobal`/`LfGroups` cache between bands). The existing OOM fallback to smaller bands remains intact for extreme images.
   - Streamed non-JXL/non-JP2 fallback formats (TIFF, EXR, HDR, TGA, PNG, QOI, etc.) directly from `BufReader<File>` instead of reading up to 256 MiB into a `Vec<u8>` buffer first.
   - Passed `DecodeSettings.target_resolution` to `hayro-jpeg2000` when downscaling (skipping unnecessary wavelet decomposition levels) while preserving full `info.width`/`info.height` for viewer metadata.
   - Applied center-crop short-side sizing (`tile_target_edge`) to non-JXL `display == -2` thumbnails as well as JXL.
2. **Eliminated thumbnail pool starvation, double-decodes & cache churn** ([Images.java](app/src/main/java/dev/rosper/gallery/Images.java)):
   - Isolated JXL thumbnail decodes onto a dedicated `jxlPool` (`1–2` threads) instead of acquiring `jxlPermits` inside general `pool` workers, preventing off-screen/slow JXL decodes from starving fast JPEG/HEIC/video thumbnails.
   - Removed O(N) `PriorityBlockingQueue.remove()` on every scroll-out `cancelWaiter()`; workers skip cancelled jobs in O(1) when popped.
   - Quantized thumbnail cache keys into coarse edge buckets (`192, 256, 384, 512, 768`) with larger-bucket RAM fallback so pinching columns or opening `BurstStrip` reuses existing bitmaps.
   - Enabled `ImageDecoder.MEMORY_POLICY_LOW_RAM` and `ColorSpace.Named.SRGB` in `tileBitmap()` to halve RAM usage for 10-bit HEIC/AVIF/16-bit PNG grid thumbnails.
   - Removed the `edge >= 360` bypass of `ContentResolver.loadThumbnail()`, increased the `loadThumbnail` request factor (`1.75×`) and tuned the minimum-short-side threshold (`min(240, edge * 0.65)`) so sharp 16:9 and 20:9 MediaStore thumbnails no longer double-decode.
   - Extended disk caching beyond JXL to slow/non-MediaStore formats (RAW, JP2, EXR, HDR, TIFF, SAF), avoided running `diskDir.listFiles()` on the very first write of every cold start, throttled `setLastModified` touches under queue pressure, and changed `onTrimMemory(TRIM_MEMORY_BACKGROUND)` from `evictAll()` to `trimToSize(maxSize / 3)` so share sheets and Trash prompts don't wipe the thumbnail cache.
   - Clamped `scaleForViewer()` power-of-2 sampling so ultra-wide 20k–32k px panoramas never exceed the 4096 px GPU texture cap.
3. **Fast full-resolution Camera RAW preview extraction** ([RawPreview.java](app/src/main/java/dev/rosper/gallery/RawPreview.java), [Images.java](app/src/main/java/dev/rosper/gallery/Images.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Added seek-based `RawPreview` that reads only container headers/IFDs (no full-file sensor reads) to locate the largest embedded JPEG preview across Fujifilm RAF, Canon CR3 (`PRVW`/`THMB`), Panasonic RW2 (`JpgFromRaw`), and TIFF-based RAWs (DNG, CR2, NEF, NRW, ARW, ORF, PEF, SRW), scaling via `inSampleSize` with EXIF orientation and falling back to `ExifInterface.getThumbnailBitmap()`.

### Verification
- `cargo test`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (43 JVM unit tests pass, including new `RawPreviewTest` and `ImagesTest`; 0 code/manifest lint warnings).

