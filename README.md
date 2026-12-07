# Rosper

Rosper is a local photo and video gallery for Android 10 and newer. Its Rust media core decodes JPEG XL, handles additional image formats, reads JPEG XL metadata, and groups related files. The Android interface uses Material 3 components, a recycling photo grid, the system file picker, and Media3 playback.

## Using the gallery

Allow photo access to browse the device library by date or album. Use **+** to open individual files. Choose **Library options → Add folder** to include a directory and its subdirectories. Folder access is especially useful for JPEG XL and other formats that Android may classify as generic files.

Search by file or album name at the top of the library, and use the adjacent dropdown to filter by Images, Videos, Bursts, or JPEG XL. Tap a tile to expand it as the gallery fades into the viewer. Swipe down or press Back during the transition to return to the same grid. Opening an album and going back animate between the album index and its photos. Swipe across the grid to switch between the tabs in your home layout. Open **Settings** from the library’s three-dot menu. In **Settings → Home tabs**, move tabs up or down to change their order or hide Albums and Favorites. **Settings → Theme** offers Light, Dark, and System default. The compact header hides as you scroll down and returns as you scroll up. Drag the right-side scrollbar to jump through the grid. It fades when you stop scrolling. Swipe left or right across a photo or video to browse. Swipe down to return to the grid. Tap a photo or video to hide the viewer tools and system bars. Tap again to bring them back. Pinch or double-tap a photo or video to zoom, then drag to pan or fling to move across the image. In **Settings**, choose the thumbnail size and double-tap magnification, keep the scrollbar visible, or turn off transition animations. Long-press a thumbnail to start selection, then tap more thumbnails to favorite, share, or move them to Trash together. Open **Trash** from the same three-dot menu to preview, restore, or permanently delete items. Use the trash-can action in the Trash header to permanently delete everything, or choose **Settings → Trash → Auto-delete after** to have Rosper offer to delete items that have been in Trash for 1, 7, 14, or 30 days. System Trash supports photos and videos indexed by Android on Android 11 and later. A burst opens with a strip of frames you can tap. Permanent deletion requires confirmation. The information button opens file details. Bursts have individual frames you can browse and favorite. **Play live** plays a paired movie or the clip inside a supported Motion Photo.

## Media support

| Media | Behavior |
| --- | --- |
| JPEG XL | Reads raw codestreams and containers, lossless Modular and lossy VarDCT images, progressive images, grayscale, transparency, orientation, spot colors, composited layers, and animations with frame durations and loop counts. Accepts the standard `.jxl` extension and the `.jpxl` spelling. |
| JPEG XL color and HDR | Pure-Rust `moxcms` handles embedded ICC color profiles and CMYK conversion. The viewer uses half-float bitmaps for high bit depths and wide gamut. On HDR-capable Android 14+ devices, PQ and HLG frames use their BT.2020 color spaces. SDR-base JPEG XL gain maps using the base color space can be attached to Android bitmaps. |
| JPEG XL inspection and export | File details include dimensions, sample depth, intensity target, Exif, XMP, and extra channels. **View channels** displays individual channels. **Save original JPEG** reconstructs a JPEG when the file contains reconstruction data. |
| Other photos | Android ImageDecoder handles supported JPEG, Ultra HDR JPEG, PNG, animated GIF, WebP, HEIF/HEIC, AVIF, and other platform formats. The Rust fallback adds JPEG 2000, TIFF, TGA, PNM, BMP, ICO, QOI, farbfeld, Radiance HDR, OpenEXR, and supported DDS variants. The fallback presents still images in SDR. |
| Camera RAW | Rosper first tries the platform decoder. For DNG, CR2, NEF, NRW, ARW, ORF, PEF, SRW, RAF, and RW2, it can also display an embedded preview that AndroidX ExifInterface can extract. |
| Bursts and Live Photos | Numbered `BURST` filenames in one folder form a stack. A JPEG or HEIC/HEIF still pairs with a same-stem MOV in the same folder. Supported JPEG Motion Photos use their embedded video track. |
| Video | The video controls include a scrubber with elapsed time and duration, 10-second skip buttons, and playback speed. MP4/MOV, Matroska/WebM, transport streams, and other supported containers use the decoders available on the device. Codec, audio, and HDR capabilities vary by phone. |

JPEG XL viewing is limited by available memory and the app's decode limits. Full-image decoding accepts up to 256 MiB of input and 160 megapixels, with a shared 384–768 MiB budget for tracked JPEG XL allocations. The budget remains 384 MiB on low-RAM or 32-bit Android devices; other 64-bit devices use one quarter of total device RAM, bounded by those limits. The viewer keeps nearby photo previews in memory and decodes the initial image up to 1.5 times the screen’s long edge, capped at 4096 pixels. When you zoom a supported still, it decodes the visible area at higher resolution, up to the source pixel density. Native JPEG XL extra-channel and gain-map views use the initial resolution. JPEG XL gain maps that require alternate-color-space processing or an HDR base use the base image. Burst and Live Photo grouping uses the filename conventions above.

## Build

The build uses JDK 17, Android SDK 35, NDK `28.2.13676358`, and Rust 1.93 or newer. Set `JAVA_HOME` and `ANDROID_HOME` to the JDK and SDK locations. On a Linux or macOS build host with the Android command-line tools and rustup installed, run the following from the project root.

```sh
sdkmanager "platforms;android-35" "build-tools;35.0.0" "platform-tools" "ndk;28.2.13676358"
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
./gradlew assembleDebug
```

The installable APK is `app/build/outputs/apk/debug/app-debug.apk`. Gradle builds optimized Rust libraries for ARM64, 32-bit ARM, and x86-64 and packages them into the APK.

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Performance and verification

Library queries and image decoding run off the UI thread. The home pager keeps adjacent tabs ready to follow the drag and keeps each grid’s scroll position. The grid requests tile-sized thumbnails, caches them by byte size, and cancels queued work for recycled cells. JPEG XL decoding uses a shared pool of up to four threads, reads compressed input incrementally, and writes pixels directly into locked Android bitmaps. JPEG XL thumbnails use the first complete frame. For compatible SDR camera files, the grid can use an embedded EXIF thumbnail or decode a recoverable JPEG at reduced resolution. Large JPEG XL frames render in strips to limit working memory. The grid sizes previews for the short edge. When the decode queue has room, Rosper prepares upcoming JPEG XL thumbnails in the background and writes them to a bounded private disk cache. The fullscreen viewer can show a progressive preview while the complete frame loads and samples very large platform-decoded photos to the current viewport. Animation playback prepares the next frame in the background and pauses when the activity loses focus.

```sh
cargo test --locked
./gradlew lintDebug
./gradlew connectedDebugAndroidTest
```

The Rust tests exercise premultiplied output, extra channels, timed animation, JPEG recovery, trailing metadata, PQ, HLG, gain maps, JPEG 2000, and file grouping. The Android tests check rendered photo pixels, JPEG XL thumbnails, photo and video gestures, favorites, sharing, deletion, embedded Motion Photo playback, immersive controls, theme changes, and tab customization.

On a 64-bit test host with FFmpeg built with `libjxl`, run `bash scripts/test-large-jxl.sh` to generate and decode a synthetic 38.54-megapixel lossless Modular image.

For an additional decode smoke test, set `ROSPER_JXL_CORPUS` to a directory of `.jxl` files and run `cargo test --release decode_corpus -- --ignored --nocapture`. It renders every displayed frame. Formal pixel-tolerance comparisons and physical-panel HDR measurements require separate validation. [JPEG XL conformance test corpus](https://github.com/libjxl/conformance)

The project uses the license in [LICENSE](LICENSE).
