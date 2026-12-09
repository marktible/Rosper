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

---

## Cycle 3 — Viewer Caching, Instant Swiping, Audio/Video Lifecycle, Zoom & Gesture Polish

### What changed & why
1. **Viewer-ready neighbor preloading & realistic cache budget** ([Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Raised `nearby` LRU budget from `min(32 MB, maxMemory / 10)` to `min(96 MB, maxMemory / 6)` with a 45% per-entry cap so 12MP HDR `RGBA_F16` and 4K photos are actually cached instead of silently rejected.
   - Upgraded `warm()` to decode neighbors at viewer resolution (`scaleForViewer`) with real source dimensions, gainmap detection, and matching HDR/display mode for JXLs (`fullRes = true` for static non-JXL photos), making swiping between photos instant without redundant re-decodes.
   - Fixed the `warm()` vs `show()` race (never overwriting a `fullRes` entry with a lower-res preview; removing `activeSpinner` if `warm()` delivers pixels first), persisted `motionPhoto` probe results in a bounded `motionPhotoCache` independent of bitmap eviction, and immediately released non-JXL Rust fallback `Images.Session` pixel buffers after uploading the `Bitmap`.
   - Moved `loadDetail()` onto a dedicated `detailExecutor` so swiping to the next photo never stalls behind an in-flight region decode.
2. **Audio/video lifecycle & playback polish** ([Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java), [BurstStrip.java](app/src/main/java/dev/rosper/gallery/BurstStrip.java)):
   - Stopped muted videos from stealing audio focus (`setAudioAttributes(DEFAULT, !videoMuted)`, updated dynamically on mute/unmute), enabled `setHandleAudioBecomingNoisy(true)` so disconnecting headphones pauses playback, and kept the screen awake while actively playing (`view.setKeepScreenOn(isPlaying)`).
   - Switched window color mode to `COLOR_MODE_HDR` only for actual HDR video tracks (instead of forcing HDR mode for every SDR video), preserved playback speed across HDR toggles, auto-revealed controls when non-looping videos finish, paused playback while speed/details dialogs are open (tracking and dismissing active dialogs on `close()`), fixed `chooseSpeed()` float comparison, fixed `updatePaused()` autoplay when `play()` runs while paused, cleared stale `pendingSeekMs`/`pendingPlayWhenReady` when opening non-video items, increased `VIDEO_FRAME_TIMEOUT_MS` from 48 ms to 150 ms, and cancelled pending `BurstStrip` thumbnail futures in `close()`.
   - Added `Animatable2.AnimationCallback` for `AnimatedImageDrawable` so finite GIF/WebP loops update the play/replay control accurately.
3. **Zoom, rotation, gesture & transition fixes** ([SwipeStage.java](app/src/main/java/dev/rosper/gallery/SwipeStage.java), [MediaGestures.java](app/src/main/java/dev/rosper/gallery/MediaGestures.java), [ZoomImage.java](app/src/main/java/dev/rosper/gallery/ZoomImage.java), [ZoomVideo.java](app/src/main/java/dev/rosper/gallery/ZoomVideo.java), [TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java)):
   - Enabled smooth one-handed quick-scale zoom (double-tap and drag) in `MediaGestures` with clean `ACTION_UP` double-tap handoff and fixed post-pinch fling momentum after lifting one finger.
   - Fixed `SwipeStage` `ACTION_POINTER_DOWN` mid-drag touch corruption (`swallowUntilUp`) and stale `scaleX`/`scaleY` reset in `move(0, 0)`, plus smoothly animated `cancelBackPreview()` backdrop/chrome restoration alongside stage scale.
   - Enabled crisp high-res detail decoding on rotated photos (`viewRotation != 0`) in `ZoomImage`, cleared stale detail tiles on `onSizeChanged()` and `selectChannel()`, guarded null drawable in `imageBounds()`, and cancelled active gestures during zoomed `upgrade()`.
   - Added `onSizeChanged` zoom reset and tactile rubber-band `overscale()` to `ZoomVideo`.
   - Clipped `TileTransition`'s `saveLayerAlpha` rect to viewport bounds (avoiding huge HWUI layer allocations on off-screen zoomed exits) and ignored extra fingers during single-finger mid-open drag.

### Verification
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (43 JVM unit tests pass, 0 code/manifest/resource lint warnings).

---

## Cycle 4 — Grid Smoothness, Rotation/Scroll/Back/Selection/Insets/Accessibility & Executor Separation

### What changed & why
1. **Separated interactive I/O from library indexing & tamed `ContentObserver` churn** ([MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java)):
   - Added a dedicated `ioExecutor` for `openExternal()`, `exportJpeg()`, `deleteDirect()`, `refreshCacheSizeLabel()`, `mediaTrashUri()`, and silent Trash operations so user-initiated actions never stall behind a MediaStore or SAF reload.
   - Scoped `ContentObserver` registration to `onStart()`/`onStop()` (stopping background reload churn while Rosper is backgrounded), coalesced self-triggered observer echoes within 600 ms of `removeFromCurrentPage()`, fixed API 29 `hasMediaStoreChanged()` from reloading on every resume, and detected `MANAGE_MEDIA` permission grants on `onResume()`.
   - Stopped `refreshLibrary()` from running `settings.refreshStorageSummary()` disk scans on every search keystroke or grid pinch when Settings is closed.
2. **Fixed Grid rotation geometry, cached-ViewHolder appearance, anchor drag-select & scroll restoration** ([Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [GallerySettings.java](app/src/main/java/dev/rosper/gallery/GallerySettings.java), [ids.xml](app/src/main/res/values/ids.xml)):
   - Added layout-width tracking (`OnLayoutChangeListener` + `boundEdge` + `safeAreaWidth()`) so rotating or split-screen resizing with a fixed column count updates tile heights instead of stretching portrait tiles horizontally.
   - Versioned grid appearance (`appearanceVersion` checked in `onViewAttachedToWindow`) so off-screen holders in `RecyclerView`'s `mCachedViews` never reappear with stale corner radius, padding, badges, or favorite hearts.
   - Upgraded drag-select to anchor-based selection with a pre-drag state snapshot so dragging back retracts overshoots cleanly, and removed the duplicate `dragAutoScroll` frame post.
   - Preserved scroll positions across Activity recreation (`R.id.settings_scroll` on Settings `NestedScrollView` + saved `scrollPos`/`scrollOffset` for the active `Timeline`), and centered Settings content with comfortable horizontal margins on wide/tablet screens (`>= 680dp`).
3. **Fixed `ScrollHandle`, Back navigation, Selection bar, Insets & Accessibility** ([ScrollHandle.java](app/src/main/java/dev/rosper/gallery/ScrollHandle.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java), [GallerySettings.java](app/src/main/java/dev/rosper/gallery/GallerySettings.java)):
   - Fixed `ScrollHandle` top dead-zone during drag by letting `dragTop` follow the collapsing `AppBarLayout`, fixed pinned scrollbar attachment on album entry (`animateAlbum`/`finishAlbum`), hid invisible `ScrollHandle` from TalkBack/keyboard focus until revealed, and set accessibility state descriptions on scrub jumps.
   - Fixed `"Back to albums"` / Back inside an album while search is active (now leaves the album instead of trapping the user), updated `selectionBar` immediately on tab switch mid-selection, ellipsized `selectionCount` on narrow screens, and toggled `selectionFavorite`'s heart icon based on whether all selected items are favorited.
   - Auto-hid `BottomNavigationView` when the soft keyboard (IME) is open or only one home tab is enabled, and inset `Snackbar` above the system navigation bar on Settings and Trash.
   - Marked decorative tile children (`badge`, `caption`, `fallback`, `check`) `IMPORTANT_FOR_ACCESSIBILITY_NO`, marked date headers as accessibility headings, enlarged Trash banner chips to `>= 44dp` with ripple feedback, removed the duplicate click listener in `GallerySettings.addTrashScheduleRow`, and cleared focusability when `Animation speed` is disabled.

### Verification
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (43 JVM unit tests pass, 0 code/manifest/resource lint warnings).

---

## Cycle 5 — Media Info Sheet & RGB Histogram, Smart Search, Album Disambiguation & M3 Palette Polish

### What changed & why
1. **Extracted & upgraded `MediaInfoSheet` with RGB/Luminance histogram and rich metadata** ([MediaInfoSheet.java](app/src/main/java/dev/rosper/gallery/MediaInfoSheet.java), [ExifFormat.java](app/src/main/java/dev/rosper/gallery/ExifFormat.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Extracted file details sheet out of `Viewer.java` (removing ~180 lines of UI/metadata code from `Viewer.java`).
   - Added a lightweight, background-computed **RGB + Luminance histogram** (`HistogramView`) for photos, sampled directly from the decoded software bitmap.
   - Fixed missing photo dimensions by falling back to `TAG_PIXEL_X_DIMENSION` / `TAG_PIXEL_Y_DIMENSION` and `sourceWidth` / `sourceHeight` in `ExifFormat.read()`.
   - Fixed video metadata: applied `METADATA_KEY_VIDEO_ROTATION` so portrait videos show true `1080 × 1920` dimensions, added ISO-6709 GPS parsing (`ExifFormat.parseIso6709`) with an **"Open in Maps"** button for videos, and surfaced active `ExoPlayer` video/audio stream metadata (codec name, HDR transfer PQ/HLG, FPS, bitrate, audio channels/sample rate).
   - Replaced raw 16 KB XMP XML dumps in JXL details with a clean byte-size summary and added a single-choice checkmark showing the active channel in `"View channels"`.
2. **Smart multi-token & date search** ([Library.java](app/src/main/java/dev/rosper/gallery/Library.java)):
   - Upgraded `Library.matches()` to support multi-token AND queries (`"vacation 2024"`, `"july sunset"`), date/year/month matching (`YYYY`, `YYYY-MM`, `YYYY-MM-DD`, month names), and stripped internal `"external_primary/"` prefixes so searching `"primary"` doesn't falsely match every photo.
3. **Album disambiguation, helpful empty-state CTAs & warm Material 3 palette** ([Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java), [LibrarySearch.java](app/src/main/java/dev/rosper/gallery/LibrarySearch.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [theme.xml](app/src/main/res/values/theme.xml), [colors.xml](app/src/main/res/values/colors.xml), [values-night/colors.xml](app/src/main/res/values-night/colors.xml)):
   - Disambiguated colliding album leaf names (e.g., `"Camera (DCIM)"` vs `"Camera (Pictures)"`) via `Library.parentFolderName()`, while keeping unique album names clean.
   - Added a **"Clear filters"** button to the empty search state and a dedicated **"All albums are hidden"** + **"Manage hidden albums"** state when hidden albums obscure the library.
   - Defined Material 3 `colorSurfaceContainer*`, `colorOnSurfaceVariant`, and `colorOutline*` tokens in warm beige (light) and warm espresso (dark) so bottom navigation, menus, dialogs, bottom sheets, and search buttons harmonize with Rosper's palette instead of defaulting to cool lavender.

### Verification
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (46 JVM unit tests pass, including new `ExifFormatTest.parseIso6709*` and `LibraryTest.matchesSupportsMultiToken*`/`parentFolderName*`; 0 code/manifest/resource lint warnings).

---

## Cycle 6 — Zero-Alloc Date Bucketing, Indexed MediaStore Queries, Fast `BitmapRegionDecoder` Zoom & Video Scrubbing

### What changed & why
1. **Zero-allocation date bucketing & extended `DiffUtil` ceiling in `Timeline`** ([Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java)):
   - Replaced per-photo `Instant.ofEpochMilli(...).atZone(zone).toLocalDate()` allocations in `Timeline.show()` with a DST-safe cached `[bucketStartMs, bucketEndMs)` epoch window for day and month grouping—eliminating thousands of temporary date object allocations on real camera rolls.
   - Replaced per-bind `boolean[] sync = {true}` heap allocation in `onBindViewHolder()` with `Holder.syncBinding`.
   - Extended `DiffUtil` eligibility to libraries up to 1,500 rows when the size delta is small (`<= 16`), preserving smooth animated deletions/insertions on large galleries instead of falling back to `notifyDataSetChanged()`.
2. **Indexed MediaStore queries** ([Library.java](app/src/main/java/dev/rosper/gallery/Library.java)):
   - Split the `(media_type IN (1,3) OR _display_name LIKE '%.jxl' ...)` MediaStore selection into two indexed queries (`media_type IN (1,3)` and `media_type=0 AND _display_name LIKE ...`), allowing SQLite to use its `media_type` index instead of scanning every audio, document, and APK row on every reload.
3. **Fast `BitmapRegionDecoder` detail zooming & keyframe video scrubbing** ([Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Cached a `BitmapRegionDecoder` on `detailExecutor` for upright non-JXL / non-gainmap images (verifying both EXIF orientation and exact `sw × sh` bounds before use, falling back cleanly to `ImageDecoder` for rotated/gainmap/unsupported formats) and expanded the pan margin from 12% to 16%, making zoomed panning dramatically faster with far lower memory churn.
   - Attached a `TimeBar.OnScrubListener` on `exo_progress` to switch `ExoPlayer` to `SeekParameters.CLOSEST_SYNC` during active scrubbing and restore `SeekParameters.EXACT` on release.

### Rejected ideas (recorded so future sessions don't repeat them)
- **Hiding `±10s` skip buttons on short video clips (`< 12s`)**: Rejected because `GalleryTest.videoPanelScrubsSkipsAndChangesSpeed` explicitly tests `exo_rew` and `exo_ffwd` on the 4-second `clip.mp4` fixture, and quick-restart/skip-to-end remains useful on short clips.
- **Hijacking video double-tap left/right edges for `±10s` seek**: Rejected because in a gallery app users expect double-tap anywhere on a video to zoom into that exact region (and `GalleryTest.videoDoubleTapZoomsSurfaceAndKeepsPlaybackControls` depends on double-tap zoom).

### Verification
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (46 JVM unit tests pass, 0 code/manifest/resource lint warnings).

---

## Cycle 7 — Adversarial Diff Audit & Edge-Case Hardening

### What changed & why
Audited all 6 prior commits (`50e45d7..HEAD`) line-by-line for concurrency hazards, GPU texture limits, color-management regressions, and edge cases:
1. **Guarded `BitmapRegionDecoder` against `GL_MAX_TEXTURE_SIZE` overflow** ([Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Capped `decodeRegionFast()` output dimensions to `<= 3584px` per axis (falling back to exact-size `ImageDecoder` if `inSampleSize = 1` on a large crop would exceed GPU texture limits).
2. **Eliminated main-thread `regionLock` stall during `Viewer.close()`** ([Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Dispatched `releaseRegionDecoderNow()` onto `detailExecutor` before `detailExecutor.shutdown()` (with an immediate `closed` guard in `loadDetail` tasks) so closing a zoomed photo never blocks the UI thread waiting on an active native region decode.
3. **Hardened `ContentObserver` echo suppression** ([MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java)):
   - Only skipped observer echoes within 600 ms of `removeFromCurrentPage()` when `MediaStore.getGeneration()` still equals `lastMediaStoreGen`, preventing missed external writes occurring shortly after a delete.
4. **Hardened negative timestamps & wide-gamut RAW previews** ([Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java), [RawPreview.java](app/src/main/java/dev/rosper/gallery/RawPreview.java)):
   - Treated `t <= 0` (not just `t == 0`) as undated in `Timeline.show()` date bucketing.
   - Removed forced `ColorSpace.Named.SRGB` in `RawPreview.decodeJpeg()` so wide-gamut Display P3 embedded RAW previews keep their native color space.

### Verification
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (46 JVM unit tests pass, 0 code/manifest/resource lint warnings).

---

## Cycle 8 — High-Refresh-Rate (144 Hz LTPO / OriginOS) Smoothness & Instant Double-Tap Zoom

### What changed & why
1. **High refresh rate voting & Android 15 ARR frame-rate hints** ([DisplayRefresh.java](app/src/main/java/dev/rosper/gallery/DisplayRefresh.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java), [SwipeStage.java](app/src/main/java/dev/rosper/gallery/SwipeStage.java), [ZoomImage.java](app/src/main/java/dev/rosper/gallery/ZoomImage.java), [TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java)):
   - Added `DisplayRefresh.applyWindow()` to select the highest matching-resolution `preferredDisplayModeId` and `preferredRefreshRate` (lifting OriginOS CN's 60 Hz cap on non-whitelisted packages without ever changing resolution) and set `setFrameRateBoostOnTouchEnabled(true)` / `setFrameRatePowerSavingsBalanced(false)` on API 35+, with a scoped `DisplayManager.DisplayListener` in `onStart()`/`onStop()` guarded against redundant `setAttributes()` loops.
   - Marked animated/custom-drawn views (`Timeline`, `SwipeStage`, `ZoomImage`, `TileTransition`, `standaloneHost`, `albumFolder.view`) with `REQUESTED_FRAME_RATE_CATEGORY_HIGH` on API 35+.
2. **Eliminated redundant Window IPCs & expanded tile recycling** ([MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java), [Timeline.java](app/src/main/java/dev/rosper/gallery/Timeline.java)):
   - Deduplicated `Window.setColorMode()`, `Window.setDesiredHdrHeadroom()`, and `WindowInsetsControllerCompat` bar visibility/appearance IPC calls across viewer opens, closes, and Chrome toggles.
   - Raised `tilePool` recycled tile capacity from 40 to 64 and `RecyclerView.setItemViewCacheSize()` to `max(16, columns * 4)` to reduce ViewHolder churn on tall high-refresh screens.
3. **Sub-millisecond `Choreographer` vsync loops & optimized exit transition rendering** ([SwipeStage.java](app/src/main/java/dev/rosper/gallery/SwipeStage.java), [MediaGestures.java](app/src/main/java/dev/rosper/gallery/MediaGestures.java), [ZoomImage.java](app/src/main/java/dev/rosper/gallery/ZoomImage.java), [TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Upgraded `SwipeStage` settle springs, `MediaGestures` zoom/bounce/fling loops, and `ZoomImage` preview crossfade to `Choreographer.FrameCallback` nanosecond timestamps (eliminating 1 ms `currentAnimationTimeMillis()` quantization jitter at 120/144 Hz) and replaced integer `OverScroller` fling deltas with continuous float exponential decay.
   - Added `TileTransition.startFromBitmap()` for upright unzoomed photos (drawing once via `BitmapShader` + `drawRoundRect` instead of `clipPath` + `exitMedia.draw()` every frame) and deduplicated redundant `backdrop.setAlpha()` calls.
4. **Instant double-tap zoom while opening** ([TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java), [ZoomImage.java](app/src/main/java/dev/rosper/gallery/ZoomImage.java), [ZoomVideo.java](app/src/main/java/dev/rosper/gallery/ZoomVideo.java), [MediaGestures.java](app/src/main/java/dev/rosper/gallery/MediaGestures.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Stopped freezing `TileTransition` on `ACTION_DOWN` and tracked tap timing inside `TileTransition`: if the second tap lands mid-opening, `ZoomImage.zoomFromVisualBounds()` smoothly animates directly from the in-flight bounds to the tapped zoom target while the backdrop/chrome settle; if the transition finishes between taps, `MediaGestures.seedFirstTap()` immediately triggers zoom on the second press without firing `onSingleTapConfirmed`.
   - Made `ZoomImage.upgrade()` preserve active double-tap / transition zoom animations instead of cancelling them when full-res decode finishes.

### Verification
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (51 JVM unit tests pass, including new `DisplayRefreshTest`; 0 code/manifest/resource lint warnings).

---

## Cycle 9 — Eliminate Open/Close Frame Drops on 144 Hz LTPO & Add Simple Photo Editor

### What changed & why
1. **Eliminated frame-rate drops during photo open and swipe-down-to-close** ([MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java), [SwipeStage.java](app/src/main/java/dev/rosper/gallery/SwipeStage.java), [TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java), [DisplayRefresh.java](app/src/main/java/dev/rosper/gallery/DisplayRefresh.java)):
   - Moved `Viewer`'s 4 worker pools (`worker`, `preloader`, `detailExecutor`, `metadata`) onto shared, timeout-enabled pools on `MainActivity` so opening a photo never pays thread-pool creation/teardown overhead.
   - Cached `library` on a `LAYER_TYPE_HARDWARE` surface while viewer open/dismiss animations play over it (auto-cleared on `library` `ACTION_DOWN` so parallel grid touch-through scrolling stays sharp).
   - Enabled bitmap mipmaps (`setHasMipMap(true)`) on viewer bitmaps and deferred both `prepareToDraw()` texture uploads and secondary EXIF/motion-photo probing until `finishOpening()`, preventing RenderThread upload stalls mid-transition.
   - Cached `SwipeStage` dismiss outline bounds (updating only on 2 px quantized radius steps instead of every frame), upgraded `TileTransition` from `ValueAnimator` to a nanosecond `Choreographer.FrameCallback` loop with immediate close start when already laid out, simplified the elevation shadow to one `drawRoundRect`, and fed Android 15 `setFrameContentVelocity()` hints during active drag/settle/transition frames.
2. **Added built-in simple photo editor** ([PhotoEdit.java](app/src/main/java/dev/rosper/gallery/PhotoEdit.java), [PhotoEditor.java](app/src/main/java/dev/rosper/gallery/PhotoEditor.java), [ic_edit.xml](app/src/main/res/drawable/ic_edit.xml), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java)):
   - Added an **Edit photo** action button in `Viewer` for static photos (`Crop`, `Adjust`, `Filter` tabs).
   - Supports free and aspect-locked interactive crop (`Free`, `Original`, `1:1`, `4:3`, `16:9`), 90° rotate and horizontal flip (automatically transforming normalized crop bounds), 4 real-time adjustments (`Brightness`, `Contrast`, `Saturation`, `Warmth` via reusable `ColorMatrixColorFilter`), 8 presets (`Original`, `Vivid`, `Warm`, `Cool`, `B&W`, `Noir`, `Fade`, `Sepia`), hold-to-compare original preview, discard confirmation, and non-destructive `"Save copy"` export to `Pictures/Rosper`.

### Verification
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (57 JVM unit tests pass, including new `PhotoEditTest`; 0 code/manifest/resource lint warnings).

---

## Cycle 10 — Photo Editor Overhaul (8-Handle Crop, Straighten, Undo/Redo, Live Filter Cards, Inspect Zoom & EXIF Copy)

### What changed & why
1. **Rich transform & color math** ([PhotoEdit.java](app/src/main/java/dev/rosper/gallery/PhotoEdit.java), [PhotoEditTest.java](app/src/test/java/dev/rosper/gallery/PhotoEditTest.java)):
   - Added vertical flip (`toggleFlipVertical()`), free-angle straightening (`-45°..+45°` with `straightenScale()` auto-fill preventing black corners), `exposure`, `tint`, `fade`, `vignette` (`RadialGradient` shader shared identically between live preview and full-res export), `filterStrength` blending (`0%..100%`), histogram-based `computeAutoEnhance()`, and value equality (`equalsEdit()`) for clean history deduplication.
2. **Upgraded `PhotoEditor` UX & EXIF preservation** ([PhotoEditor.java](app/src/main/java/dev/rosper/gallery/PhotoEditor.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [strings.xml](app/src/main/res/values/strings.xml), `ic_undo`/`ic_redo`/`ic_rotate`/`ic_flip`/`ic_auto_fix`):
   - Added 32-step Undo/Redo history, top-corner Compare press-and-hold toggle, and live cropped dimension badge while cropping.
   - Upgraded `EditorCanvas` with 8 crop handles (4 corners + 4 mid-edge handles + move), reversible aspect chips (`16:9 ↔ 9:16`, `4:3 ↔ 3:4`, `3:2 ↔ 2:3`, `4:5 ↔ 5:4`, `1:1`, `Original`, `Free`), animated 90° rotation transitions synced via `Choreographer`, 9×9 alignment grid while dragging the Straighten slider, and 2.5× double-tap zoom & pan inspection in Adjust/Filter tabs.
   - Switched Adjust to a single full-width high-precision slider paired with a scrollable tool selector (**Auto**, **Exposure**, **Brightness**, **Contrast**, **Saturation**, **Warmth**, **Tint**, **Fade**, **Vignette**) showing dirty-state outlines; upgraded Filter to live thumbnail preview cards with an adjustable strength slider.
   - Copied key camera/capture/GPS EXIF metadata (resetting orientation to `ORIENTATION_NORMAL` and updating output dimensions) onto exported `Pictures/Rosper` copies and added a one-tap **"Open"** action on the saved Snackbar.

### Verification
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (60 JVM unit tests pass, including expanded `PhotoEditTest`; 0 code/manifest/resource lint warnings).

---

## Cycle 11 — Material 3 Settings Redesign & Choreographed Photo Editor Animations

### What changed & why
1. **Material 3 Settings redesign** ([GallerySettings.java](app/src/main/java/dev/rosper/gallery/GallerySettings.java)):
   - Consolidated 7 cluttered sections into **5 clean, scannable groups**: `Appearance`, `Grid & browsing`, `Viewer & motion`, `Library & Trash`, and `Home tabs`, styled with `colorSurfaceContainerLow` `20dp` rounded cards and subtle `colorOutlineVariant` borders.
   - Replaced cramped left-label / right-value rows with balanced two-line vertical rows (`15sp` medium label above `13sp` subtitle/value), gave switches matching ripple feedback and optional haptics, moved the Trash retention explanation below its card, and replaced rotated back arrows in `Home tabs` with compact `ic_dropdown` chevrons while preserving all `GalleryTest` view hierarchy contracts.
2. **Photo Editor animation engine overhaul** ([PhotoEditor.java](app/src/main/java/dev/rosper/gallery/PhotoEditor.java)):
   - Added choreographed entry/exit transitions for toolbar, bottom dock, canvas scale, and backdrop fade; smooth tab-panel crossfade/glides; animated before/after badge fades; and animated Filter strength reveal.
   - Replaced standalone rotation animation with a unified nanosecond `Choreographer.FrameCallback` canvas animation engine (`DisplayRefresh.setContentVelocity` at 2000 px/s) driving Crop ↔ Preview zoom-and-overlay transitions (`cropViewBlend`), animated `90°` rotations, smooth horizontal/vertical flip animations (`[-1..1]`), interpolated crop/aspect/reset/undo/redo bounds, smooth 2.5× double-tap inspect zoom & pan, and fading 9×9 straighten alignment grids.

### Verification
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (60 JVM unit tests pass; 0 code/manifest/resource lint warnings).

---

## Cycle 12 — Empirical iQOO Neo 9 CN (`OriginOS 7`, Android 17 / API 37) Open/Close Frametime Profiling & 120 Hz Lock

### What changed & why (backed by live `adb dumpsys gfxinfo framestats` & `dumpsys display`)
1. **Eliminated OriginOS 7 72 Hz / 90 Hz refresh-rate drops during photo open & swipe-down close** ([DisplayRefresh.java](app/src/main/java/dev/rosper/gallery/DisplayRefresh.java), [DisplayRefreshTest.java](app/src/test/java/dev/rosper/gallery/DisplayRefreshTest.java), [TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java), [SwipeStage.java](app/src/main/java/dev/rosper/gallery/SwipeStage.java), [PhotoEditor.java](app/src/main/java/dev/rosper/gallery/PhotoEditor.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - `dumpsys display` on `V2338A` (iQOO Neo 9 CN, OriginOS 7 / Android 17) revealed `FrameRateCategoryRate {normal=60.0, high=90.0}` (capping `REQUESTED_FRAME_RATE_CATEGORY_HIGH` at 90 Hz) and two separate mode groups (`modeId=1` @ `120 Hz` with seamless `alternativeRefreshRates=[60, 72, 90]`, vs `modeId=2` @ `144 Hz` with `allowGroupSwitching=false`).
   - Added `pickSeamlessPeakRefreshRate()` and `pickSeamlessPreferredMode()` in `DisplayRefresh` to stay within the active seamless mode group (`120.00001 Hz`), updated `requestHighFrameRate(View)` on API 35+ to pass the explicit numeric `targetHz` instead of `CATEGORY_HIGH`, and removed `setFrameContentVelocity()` calls.
   - Live `framestats` proved OriginOS 7's `RefreshRateAdjuster` dropped swipe-down close to 72 Hz (`13.93 ms`) exactly 4 frames after `ACTION_UP` because `TileTransition` sat stationary at `(0, 0)` while moving the photo solely inside `onDraw(Canvas)` (with chrome already at alpha 0). Syncing `TileTransition`'s `RenderNode` `translationX`/`translationY` with the moving photo bounds (compensating with `canvas.translate(-tx, -ty)` in `onDraw`) and driving `TileTransition` / `SwipeStage` settle loops via `ValueAnimator` (with nanosecond elapsed time) restored 120 Hz (`8.35 ms`) throughout swipe-down close and the end of photo open.
2. **Removed Frame-0 FBO & `library` visibility stalls on open and close** ([MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - **Removed / reverted from Cycle 9**: `MainActivity.setLibraryHardwareLayer(true)` allocated a 1260×2800 (14 MB) offscreen FBO on Frame 0 of every open and close (immediately invalidated when `tile.setVisibility(INVISIBLE)` ran), and toggling `library` `INVISIBLE → VISIBLE` on swipe-down/back-close triggered a full-subtree `Draw` stall (`9.5–18.4 ms`) and `GPU` stall (`8.6–14.0 ms`). Removed `setLibraryHardwareLayer`, kept `library` `VISIBLE` behind the opaque `viewer` (preserving `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS`), and replaced `Viewer.setChromeHardwareLayer` with `hasOverlappingRendering() == false` on `bar` and `bottom` (zero offscreen FBOs).
   - **Removed / reverted from Cycle 9**: removed `setHasMipMap(true)` on full-res viewer bitmaps in `Viewer` (avoiding expensive Adreno `glGenerateMipmap` stalls on 4K textures).
3. **Eliminated 17–25 ms Frame-0 UI construction stall & mid/end-of-open hitches** ([Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java), [Ui.java](app/src/main/java/dev/rosper/gallery/Ui.java), [TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java)):
   - Lazily created `Viewer` secondary controls (`BurstStrip`, Trash `Restore`/`Delete permanently` `MaterialButton`s, live-photo `motionButton`, and `animToggleButton`) only when needed and cached `selectableItemBackgroundBorderless` per `Resources.Theme` in `Ui`, eliminating all Frame-0 `WaitV` (`25.06 ms → 0.00 ms`, `0` missed VSyncs across all scenarios).
   - Deferred non-visual `finishOpening()` work (`applyWindowHdr()`, `probeMotionPhoto()`, `warmNeighbors()`, `viewerChrome(true)`) off Choreographer's final transition frame, kept `drawRoundRect` consistent (`corner >= 0.01f`) throughout `TileTransition` to prevent mid-animation Skia shader switches, and simplified `Viewer.shade()` to a fast 2-stop linear gradient.

### Measured On-Device Impact (`V2338A` iQOO Neo 9 CN, `dumpsys gfxinfo framestats`)
- **Open Photo 1**: `Frame 0` `70.39 ms` (`WaitV=25.06 ms`, `p99=69 ms`) → warm `max=14.16 ms` (`WaitV=0.00 ms`, `p50=6 ms`, `p90=8 ms`, `p95=8 ms`, `p99=14 ms`, `0` frames below 120 Hz).
- **Swipe-Down Close**: `Frame 0` `41.82 ms` (`Draw=18.37 ms`, `GPU=13.86 ms`), `Frame 1` `35.49 ms`, `19/22` post-release frames stuck at 72 Hz (`13.92 ms`) → `0.00%` jank (`Frame 0=12.48 ms`, `Draw=0.13 ms`, `GPU=3.58 ms`, `Frame 1=6.64 ms`, `p50=6 ms`, `p90=7 ms`, `p95=8 ms`, `p99=12 ms`, locked at 120 Hz).
- **Open Photo 2**: `Frame 0` `41.99 ms` (`WaitV=25.06 ms`), end frames `dPres=13.9–16.7 ms` (60–72 Hz), final frame `11.91 ms` → `p50=6 ms`, `p90=7 ms`, `p95=9 ms`, `p99=17 ms`, `0` missed VSyncs, `100%` 120 Hz (`dPres=8.4 ms`), final frame `6.76 ms`.
- **Back Close Photo 2**: `Frame 0` `19.83 ms` (`Draw=9.48 ms`), `Frame 1` `14.00 ms` → **`0.00%` jank** (`0/35`, `Draw=0.29 ms`, `Frame 1=7.66 ms`, `p50=6 ms`, `p90=7 ms`, `p95=8 ms`, `p99=12 ms`, `100%` 120 Hz).
- **Parallel Open → Mid-Open Swipe-Down**: `Frame 0` `36.12 ms` (`p99=36 ms`) → `Frame 0=13.78 ms`, `Frame 1=7.55 ms`, `p50=6 ms`, `p90=9 ms`, `p95=10 ms`, `p99=13 ms`, `0` missed VSyncs, `100%` 120 Hz.

### Verification
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (62 JVM unit tests pass, including new seamless mode tests in `DisplayRefreshTest`; 0 code/manifest/resource lint warnings).

---

## Cycle 13 — Real-User iQOO Neo 9 Follow-Up: Constant-Velocity 120 Hz Lock, Deferred Video Init & Early Occlusion

### What changed & why (from live user-session `framestats` & `logcat`)
1. **Unconditional constant-velocity 120 Hz lock on OriginOS 7** ([TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java)):
   - Real user traces exposed 15-frame 72 Hz drops when a dragged photo's top-left was close to its tile (mostly scaling rather than shifting `left`/`top`) and 5-frame 60 Hz drops during `EMPHASIZED`'s slow ease-out tail.
   - Replaced bounds-clamped translation with a `100 dp` overscan buffer (`onMeasure` adds `motionPad` while viewport calculations use `viewer.getWidth()`/`viewer.getHeight()`) driven linearly by `rawFrac` (`~1800 px/s` diagonal `RenderNode` velocity from Frame 0 to the final frame, cancelled pixel-exact via `canvas.translate(-tx, -ty)`).
   - Tightened opening `backdrop` opacity ramp to reach opaque (`alpha = 255`) earlier in the open curve so HWUI occlusion-culls the 250-view `library` behind it, and skipped `drawElevationShadow()` once opaque.
2. **Eliminated video open/close UI-thread freezes & high-res bitmap upload stalls** ([Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Live `logcat` showed the user opening/closing videos while `Viewer.show()` synchronously inflated `PlayerView`, built `ExoPlayer`, and called `player.prepare()` on Frame 0 of the open animation. Deferred `play(item, false)` until `finishOpening()` lands (showing the video thumbnail cleanly during `TileTransition`) and deferred `player.release()` via `main.post(...)` off the closing frame (still synchronous in `onDestroy()`).
   - Restored unconditional background-thread `still.getBitmap().prepareToDraw()` (without mipmaps) to eliminate the 7 `Slow bitmap uploads` observed during the user's real photo browsing session, and tightened default open/close durations (`325/285 ms` → `300/265 ms`).

### Verification
- On-device (`V2338A` iQOO Neo 9 CN): `0` refresh-rate drops (`intvl > 10 ms = 0`, `dPres > 11.5 ms = 0`) across all 3 grid columns on photo open and back-close (`p50=6 ms`, `p90=8 ms`, `p99=14 ms`, `0` missed VSyncs, `0` slow bitmap uploads), and `p50=7 ms`, `p90=8 ms`, `p95=8 ms` on swipe-down close.
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (62 JVM unit tests pass; 0 code/manifest/resource lint warnings).

---

## Cycle 14 — OriginOS 7 Post-Swipe 60/72 Hz Fix (`MotionLock` SurfaceFlinger Vote + Post-Touch `OverScroller` Hint)

### What changed & why (from live iQOO Neo 9 CN `framestats` & `dumpsys SurfaceFlinger`)
1. **Eliminated all 60 Hz (`16.71 ms`) and 72 Hz (`13.93 ms`) drops after swipe-down release** ([DisplayRefresh.java](app/src/main/java/dev/rosper/gallery/DisplayRefresh.java), [MainActivity.java](app/src/main/java/dev/rosper/gallery/MainActivity.java), [TileTransition.java](app/src/main/java/dev/rosper/gallery/TileTransition.java), [SwipeStage.java](app/src/main/java/dev/rosper/gallery/SwipeStage.java), [Viewer.java](app/src/main/java/dev/rosper/gallery/Viewer.java)):
   - Live `dumpsys SurfaceFlinger` and `FrameInfo` flag traces on `V2338A` (OriginOS 7 / Android 17, `user_refresh_rate=1` Smart Switch mode) revealed two distinct OS mechanisms behind post-swipe drops:
     1. SurfaceFlinger needed an explicit active `120 Hz` (`FRAME_RATE_COMPATIBILITY_FIXED_SOURCE`, `CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS`) layer vote to prevent `displayManagerPolicy` from dropping out of `120 Hz` after touch boost expired.
     2. Even while SurfaceFlinger held `activeMode = 120 Hz`, OriginOS 7's `VsyncGroup` decimated Rosper's app VSync to `60/72 Hz` on `ACTION_UP` (`0x30b` post-touch fling state) because OriginOS hooks `android.widget.OverScroller.fling()` to check fling velocity (`persist.sys.fling_curvelocity=7000`), and pure `ValueAnimator` transitions reported zero fling velocity.
   - Added `DisplayRefresh.MotionLock`, which holds a ref-counted 1×1 transparent `SurfaceControl` (`rosper-motion-hz`) on API 33+ (ping-ponging two 1×1 `HardwareBuffer`s via `AttachedSurfaceControl.applyTransactionOnDraw()` during active frames, clearing cleanly after 180 ms grace so LTPO panels idle normally) and drives a standard `OverScroller.fling()` hint **only** on post-touch drag releases (`SwipeStage.settle()` and `TileTransition` post-drag/swipe closes, never on tap-to-open or Back-close), aborting immediately on animation completion.
   - Also propagated `DisplayRefresh.requestHighFrameRate(...)` to `decorView`, `root`, `library`, `SwipeStage.content`, and viewer `bar`/`bottom`.

### Rejected / Reverted Experiments
- **`window.setFrameRatePowerSavingsBalanced(true)`**: Tested on-device and reverted back to `false` — because `V2338A` reports `hasArrSupport=false` and `frameRateCategoryRate={normal=60, high=90}`, enabling it caused `60 Hz (16.71 ms)` regressions during animations.
- **Triggering `OverScroller.fling()` on tap-to-open / Back-close**: Tested and restricted to post-touch drag releases only — running it on tap-to-open/Back-close pulled already-120 Hz animations into OriginOS's `0x30b` fling governor (`90 Hz`).
- **`View.setFrameContentVelocity(flingHint.getCurrVelocity())` on API 35+**: Tested on-device across all 9 scenarios and removed — produced zero measurable frame-interval change over `MotionLock` + `OverScroller` alone.

### Measured On-Device Impact (`V2338A` iQOO Neo 9 CN, Smart Switch `user_refresh_rate=1`)
- **All Photo Opens (`COLD OPEN`, `OPEN #2`, `OPEN #3`) & `BACK CLOSE`**: **183 / 183 frames locked at 120 Hz (`8.35 ms`), `0` drops**.
- **Normal Swipe-Down Close (`80 ms`, `160 ms`, `260 ms`)**: **`0` frames at 60 Hz, `0` frames at 72 Hz** (down from `19/19` post-UP frames stuck at 72 Hz before `MotionLock`), with only a brief ~60 ms 90 Hz (`11.14 ms`) OriginOS Smart Switch governor step before snapping to 120 Hz for the rest of the close.
- **Mid-Open Short Swipe-Down**: **`0` frames at 60 Hz, `0` frames at 72 Hz** (upgraded from `13/13` post-UP frames stuck at 60 Hz).

### Verification
- `cargo test --locked`: 29 passed, 0 failed; `cargo clippy --all-targets -- -D warnings`: 0 warnings.
- `./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest`: BUILD SUCCESSFUL (62 JVM unit tests pass; 0 code/manifest/resource lint warnings).








