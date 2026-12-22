Fixed large lossless Modular JPEG XL images failing to open with `failed to allocate` errors:

- **Large Modular JXL decoding:** Restored a RAM-scaled on-demand JXL allocation ceiling (up to 2560 MiB on high-memory devices, still 512 MiB on low-RAM/non-64-bit devices) and expand directly to the ceiling on the single retry, so tall/high-resolution Modular JXL panoramas such as `1272×61826` decode without `modular stream error: failed to allocate` failures.
- **Unchanged memory savings:** Initial foreground/background JXL budgets and band sizes stay small for normal images; the larger ceiling is only made available after an allocation failure in a dedicated foreground viewer session.
