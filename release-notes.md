Reworked Trash auto-delete with prompt-free cleanup on Android 12+ and streamlined controls:

- **Silent auto-delete & trash on Android 12+ (`MANAGE_MEDIA`):** Automatically clears expired Trash items and lets you trash, restore, or delete media without repetitive Android system confirmation popups once enabled—with a 1-tap toggle in Settings and on the Trash banner.
- **Unified retention engine (`TrashRetention`):** Tracks next-expiry dates and expired storage sizes in a single background pass, with persistent 24-hour snoozing when tapping **Keep** so you aren't re-prompted on every restart.
- **1-tap expired cleanup without double prompts:** Tapping **Clean up expired** in the Trash banner or Settings goes straight to cleanup without an extra in-app confirmation modal.
- **Inline schedule controls & launch reminders:** Change your auto-delete schedule directly from the Trash banner, view live expiry status in Settings, and toggle the non-blocking home-screen **Remind on launch** snackbar.
