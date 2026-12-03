Major improvements to Rosper's Trash experience, retention tracking, and deletion reliability:

- **Accurate expiry & newest-trashed-first sorting:** Reads Android MediaStore `DATE_EXPIRES` timestamps and file sizes, strips `.trashed-` filename prefixes, and orders Trash by most recently trashed first.
- **Trash summary banner & countdown badges:** Shows total item count, reclaimed storage size, retention policy, and inline expired-item cleanup directly in Trash, alongside per-tile expiry countdown badges.
- **Faster bulk & undo workflows:** Added 1-tap **Restore all** and **Select all** actions in Trash, **Undo** snackbar recovery on move-to-trash/restore, and a live Trash summary inside Settings.
- **Paired media & mixed-selection safety:** Keeps paired Live Photo `.mov` files together when trashing, restoring, or permanently deleting (including mixed burst selections) and handles mixed SAF/folder selections cleanly.
- **Clean permanent deletion & smooth animations:** Purges both in-memory and disk thumbnail caches when items are permanently deleted, with smooth optimistic grid and fullscreen viewer removal animations.
- **Fullscreen Trash viewer:** Displays original folder, file size, and expiry details in the info sheet with dedicated Restore and Delete permanently actions.
