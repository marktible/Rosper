Fixed blocky/pixelated bands while fast-scrolling very tall JPEG XL images (especially on vivo phones):

- **JXL detail strip cache:** Large Modular JPEG XL strip-cache builds now use a dedicated memory ceiling instead of the small shared background tracker, so the cache builds successfully instead of failing with `failed to allocate`. Detail strips load in ~20 ms instead of falling back to slow region decoding during fast flings.
- **Smoother first scroll:** The viewer prewarms the strip cache when an extreme-aspect JXL opens, consumes strips as soon as they are written, and stops retrying failed cache builds.
