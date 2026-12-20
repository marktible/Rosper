Hi-res JPEG/JPEG XL streaming, smoother extreme-aspect transitions, Live Photo button animation fixes, and File location details:

- **Hi-res JPEG & JPEG XL performance:** Direct parallel 8-bit Modular JXL decoding and cropped `render_region`, persisted true dimensions and overview cache, pre-warmed center zoom strips for instant sharp double-tap zoom, and predictive fling-lead 4-screen lookahead streaming eliminating low-res seams while fast-scrolling tall/ultra-high-res photos.
- **Transitions & Live Photo button polish:** Smooth square-to-photo cross-fade transitions for extreme-aspect images, fixed quick double-tap zoom cap on hi-res JPEGs, pre-probed neighbor Motion Photo XMP headers with probe-pending hold eliminating Live Photo → Live Photo popups, decoupled action-bar FLIP animations (preserving in-flight header crossfades), and smooth Play↔Stop pill reversal & swipe-away fade.
- **File Details:** Added a selectable **File location** path row in the File Details sheet.
