package dev.rosper.gallery;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.MediaStore;
import java.util.*;
import java.util.function.Predicate;
import org.json.JSONException;
import org.json.JSONObject;

/** Single source of truth for Trash retention clocks, 24-hour snoozes, and expiry summaries. */
final class TrashRetention {
  static final long DAY_MILLIS = 24L * 60L * 60L * 1000L;
  static final long SNOOZE_MILLIS = DAY_MILLIS;
  private static final String PREFS = "trash", KEY_SEEN = "seen", KEY_SNOOZED = "snoozed";

  record UriPartition<T>(List<T> mediaUris, List<T> fileUris) {
    boolean isEmpty() {
      return mediaUris.isEmpty() && fileUris.isEmpty();
    }
  }

  static boolean isMediaStoreFileUri(Uri uri) {
    if (uri == null) return false;
    return isMediaStoreFileUri(uri.getAuthority(), uri.getPathSegments());
  }

  static boolean isMediaStoreFileUri(String authority, List<String> path) {
    return MediaStore.AUTHORITY.equals(authority)
        && path != null
        && path.size() == 3
        && !path.get(0).isEmpty()
        && "file".equals(path.get(1))
        && !path.get(2).isEmpty();
  }

  static boolean isTrashManagedUri(Uri uri) {
    return Library.isPhotoOrVideoUri(uri) || isMediaStoreFileUri(uri);
  }

  static boolean isTrashManagedUri(String authority, List<String> path) {
    return Library.isPhotoOrVideoUri(authority, path) || isMediaStoreFileUri(authority, path);
  }

  static UriPartition<Uri> partitionUris(Collection<Uri> uris) {
    return partitionUris(uris, Library::isPhotoOrVideoUri);
  }

  static <T> UriPartition<T> partitionUris(Collection<T> uris, Predicate<T> isMediaUri) {
    if (uris == null || uris.isEmpty()) return new UriPartition<>(List.of(), List.of());
    var media = new LinkedHashSet<T>();
    var files = new LinkedHashSet<T>();
    for (T uri : uris) {
      if (uri == null) continue;
      if (isMediaUri != null && isMediaUri.test(uri)) media.add(uri);
      else files.add(uri);
    }
    return new UriPartition<>(
        media.isEmpty() ? List.of() : List.copyOf(media),
        files.isEmpty() ? List.of() : List.copyOf(files));
  }

  record Summary(
      int totalStacks,
      long totalBytes,
      int expiredStacks,
      long expiredBytes,
      List<Uri> expiredUris,
      int dueStacks,
      long dueBytes,
      List<Uri> dueUris,
      List<String> dueKeys,
      long nextExpiryMs,
      int urgentStacks) {
    static final Summary EMPTY =
        new Summary(0, 0L, 0, 0L, List.of(), 0, 0L, List.of(), List.of(), 0L, 0);
  }

  record SyncResult(
      String seenRaw, Map<String, Long> seen, String snoozedRaw, Map<String, Long> snoozed) {}

  static final class Snapshot {
    private final Map<String, Long> seen;
    private final int autoDeleteDays;
    private final long nowMs;

    Snapshot(Map<String, Long> seen, int autoDeleteDays, long nowMs) {
      this.seen = seen;
      this.autoDeleteDays = autoDeleteDays;
      this.nowMs = nowMs;
    }

    long expiresAt(Library.Item item) {
      String key = item.uri() == null ? "" : item.uri().toString();
      Long ts = seen.get(key);
      return Library.effectiveExpiryMillis(item, ts != null ? ts : 0L, autoDeleteDays);
    }

    boolean isUrgent(Library.Item item) {
      long exp = expiresAt(item);
      return exp > 0L && exp - nowMs <= 3L * DAY_MILLIS;
    }

    String shortExpiry(Library.Item item) {
      long exp = expiresAt(item);
      if (exp <= 0L) return "";
      long remainingMs = exp - nowMs;
      if (remainingMs <= 0L) return "Expired";
      if (remainingMs < DAY_MILLIS) return "<1d";
      return (remainingMs / DAY_MILLIS) + "d";
    }
  }

  private final SharedPreferences prefs;
  private final Object prefsLock = new Object();
  private final Map<String, Long> seenCache = new HashMap<>();
  private final Map<String, Long> snoozedCache = new HashMap<>();
  private String lastSeenRaw, lastSnoozedRaw;
  private long revision;

  TrashRetention(Context context) {
    prefs = context.getSharedPreferences(PREFS, 0);
  }

  SyncResult syncBackground(List<Library.Stack> trash, boolean authoritative) {
    synchronized (prefsLock) {
      String existingSeenRaw = prefs.getString(KEY_SEEN, "{}");
      String existingSnoozedRaw = prefs.getString(KEY_SNOOZED, "{}");
      JSONObject seen = parseJson(existingSeenRaw);
      JSONObject snoozed = parseJson(existingSnoozedRaw);
      if (!authoritative) {
        var seenMap = new HashMap<String, Long>();
        for (var it = seen.keys(); it.hasNext(); ) {
          String key = it.next();
          long ts = seen.optLong(key, 0L);
          if (ts > 0L) seenMap.put(key, ts);
        }
        var snoozedMap = new HashMap<String, Long>();
        for (var it = snoozed.keys(); it.hasNext(); ) {
          String key = it.next();
          long until = snoozed.optLong(key, 0L);
          if (until > 0L) snoozedMap.put(key, until);
        }
        return new SyncResult(existingSeenRaw, seenMap, existingSnoozedRaw, snoozedMap);
      }
      var current = new HashSet<String>(trash.size());
      var seenMap = new HashMap<String, Long>(trash.size());
      long now = System.currentTimeMillis();
      boolean seenChanged = false;
      for (var stack : trash) {
        for (var item : stack.allItems()) {
          String key = item.uri().toString();
          current.add(key);
          long ts = seen.optLong(key, 0L);
          if (ts <= 0L) {
            ts = Library.inferredTrashedAtMillis(item, now);
            try {
              seen.put(key, ts);
              seenChanged = true;
            } catch (JSONException ignored) {
              /* Keep the previous record if this item cannot be written. */
            }
          }
          seenMap.put(key, ts);
        }
      }
      var seenKeys = new ArrayList<String>();
      for (var it = seen.keys(); it.hasNext(); ) seenKeys.add(it.next());
      for (String key : seenKeys) {
        if (!current.contains(key)) {
          seen.remove(key);
          seenChanged = true;
        }
      }

      var snoozedMap = new HashMap<String, Long>();
      boolean snoozedChanged = false;
      var snoozedKeys = new ArrayList<String>();
      for (var it = snoozed.keys(); it.hasNext(); ) snoozedKeys.add(it.next());
      for (String key : snoozedKeys) {
        long until = snoozed.optLong(key, 0L);
        if (!current.contains(key) || until <= now) {
          snoozed.remove(key);
          snoozedChanged = true;
        } else {
          snoozedMap.put(key, until);
        }
      }

      String nextSeenRaw = seenChanged ? seen.toString() : existingSeenRaw;
      String nextSnoozedRaw = snoozedChanged ? snoozed.toString() : existingSnoozedRaw;
      if (seenChanged || snoozedChanged) {
        SharedPreferences.Editor editor = prefs.edit();
        if (seenChanged) editor.putString(KEY_SEEN, nextSeenRaw);
        if (snoozedChanged) editor.putString(KEY_SNOOZED, nextSnoozedRaw);
        editor.apply();
      }
      return new SyncResult(nextSeenRaw, seenMap, nextSnoozedRaw, snoozedMap);
    }
  }

  void applySync(SyncResult sync) {
    if (sync == null) return;
    synchronized (prefsLock) {
      applySyncLocked(sync);
    }
  }

  private void applySyncLocked(SyncResult sync) {
    boolean changed = false;
    if (prefs.getString(KEY_SEEN, "{}").equals(sync.seenRaw)) {
      if (!sync.seenRaw.equals(lastSeenRaw)) {
        seenCache.clear();
        seenCache.putAll(sync.seen);
        lastSeenRaw = sync.seenRaw;
        changed = true;
      }
    } else {
      ensureSeenLoaded();
    }
    if (prefs.getString(KEY_SNOOZED, "{}").equals(sync.snoozedRaw)) {
      if (!sync.snoozedRaw.equals(lastSnoozedRaw)) {
        snoozedCache.clear();
        snoozedCache.putAll(sync.snoozed);
        lastSnoozedRaw = sync.snoozedRaw;
        changed = true;
      }
    } else {
      ensureSnoozedLoaded();
    }
    if (changed) revision++;
  }

  void ensureLoaded() {
    synchronized (prefsLock) {
      ensureSeenLoaded();
      ensureSnoozedLoaded();
    }
  }

  long revision() {
    synchronized (prefsLock) {
      ensureSeenLoaded();
      ensureSnoozedLoaded();
      return revision;
    }
  }

  private void ensureSeenLoaded() {
    String raw = prefs.getString(KEY_SEEN, "{}");
    if (raw.equals(lastSeenRaw)) return;
    seenCache.clear();
    JSONObject json = parseJson(raw);
    for (var it = json.keys(); it.hasNext(); ) {
      String key = it.next();
      long ts = json.optLong(key, 0L);
      if (ts > 0L) seenCache.put(key, ts);
    }
    lastSeenRaw = raw;
    revision++;
  }

  private void ensureSnoozedLoaded() {
    String raw = prefs.getString(KEY_SNOOZED, "{}");
    if (raw.equals(lastSnoozedRaw)) return;
    snoozedCache.clear();
    JSONObject json = parseJson(raw);
    for (var it = json.keys(); it.hasNext(); ) {
      String key = it.next();
      long until = json.optLong(key, 0L);
      if (until > 0L) snoozedCache.put(key, until);
    }
    lastSnoozedRaw = raw;
    revision++;
  }

  void snooze(Collection<String> keys, long nowMs) {
    if (keys == null || keys.isEmpty()) return;
    synchronized (prefsLock) {
      ensureSnoozedLoaded();
      long until = nowMs + SNOOZE_MILLIS;
      for (String key : keys) {
        if (key != null && !key.isEmpty()) snoozedCache.put(key, until);
      }
      snoozedCache.values().removeIf(ts -> ts == null || ts <= nowMs);
      persistSnoozedLocked();
    }
  }

  void clearSnoozes() {
    synchronized (prefsLock) {
      ensureSnoozedLoaded();
      if (snoozedCache.isEmpty() && "{}".equals(lastSnoozedRaw)) return;
      snoozedCache.clear();
      persistSnoozedLocked();
    }
  }

  private void persistSnoozedLocked() {
    JSONObject json = new JSONObject();
    for (var entry : snoozedCache.entrySet()) {
      try {
        json.put(entry.getKey(), entry.getValue().longValue());
      } catch (JSONException ignored) {
      }
    }
    String raw = json.toString();
    lastSnoozedRaw = raw;
    revision++;
    prefs.edit().putString(KEY_SNOOZED, raw).apply();
  }

  Snapshot snapshot(int autoDeleteDays, long nowMs) {
    synchronized (prefsLock) {
      ensureSeenLoaded();
      return new Snapshot(new HashMap<>(seenCache), autoDeleteDays, nowMs);
    }
  }

  long seenAt(Library.Item item) {
    synchronized (prefsLock) {
      ensureSeenLoaded();
      Long ts = seenCache.get(item.uri().toString());
      return ts != null ? ts : 0L;
    }
  }

  long expiresAt(Library.Item item, int autoDeleteDays) {
    return Library.effectiveExpiryMillis(item, seenAt(item), autoDeleteDays);
  }

  boolean isUrgent(Library.Item item, int autoDeleteDays, long nowMs) {
    long exp = expiresAt(item, autoDeleteDays);
    return exp > 0L && exp - nowMs <= 3L * DAY_MILLIS;
  }

  String expiryLabel(Library.Item item, int autoDeleteDays, long nowMs) {
    long exp = expiresAt(item, autoDeleteDays);
    if (exp <= 0L) return "";
    long remainingMs = exp - nowMs;
    if (remainingMs <= 0L) return "Expired";
    if (remainingMs < DAY_MILLIS) return "Expires today";
    long days = remainingMs / DAY_MILLIS;
    return days == 1 ? "1 day left" : days + " days left";
  }

  String shortExpiry(Library.Item item, int autoDeleteDays, long nowMs) {
    long exp = expiresAt(item, autoDeleteDays);
    if (exp <= 0L) return "";
    long remainingMs = exp - nowMs;
    if (remainingMs <= 0L) return "Expired";
    if (remainingMs < DAY_MILLIS) return "<1d";
    return (remainingMs / DAY_MILLIS) + "d";
  }

  static String nextExpiryPhrase(long nextExpiryMs, long nowMs) {
    if (nextExpiryMs <= 0L) return "";
    long remainingMs = nextExpiryMs - nowMs;
    if (remainingMs < DAY_MILLIS) return "Next expiry today";
    long days = remainingMs / DAY_MILLIS;
    return days == 1 ? "Next expiry in 1 day" : "Next expiry in " + days + " days";
  }

  Summary summarize(List<Library.Stack> trash, int autoDeleteDays, long nowMs) {
    synchronized (prefsLock) {
      return summarizeLocked(trash, autoDeleteDays, nowMs);
    }
  }

  private Summary summarizeLocked(List<Library.Stack> trash, int autoDeleteDays, long nowMs) {
    ensureSeenLoaded();
    ensureSnoozedLoaded();
    if (trash.isEmpty()) return Summary.EMPTY;
    int totalStacks = 0, expiredStacks = 0, dueStacks = 0, urgentStacks = 0;
    long totalBytes = 0L, expiredBytes = 0L, dueBytes = 0L, nextExpiryMs = 0L;
    var expiredUris = new LinkedHashSet<Uri>();
    var dueUris = new LinkedHashSet<Uri>();
    var dueKeys = new LinkedHashSet<String>();
    for (var stack : trash) {
      List<Library.Item> all = stack.allItems();
      long stackBytes = 0L;
      long stackExpiryMs = 0L;
      for (int i = 0; i < all.size(); i++) {
        Library.Item item = all.get(i);
        stackBytes += Math.max(0L, item.size());
        long exp = expiresAt(item, autoDeleteDays);
        if (exp > 0L && (stackExpiryMs == 0L || exp < stackExpiryMs)) stackExpiryMs = exp;
      }
      totalStacks++;
      totalBytes += stackBytes;
      if (stackExpiryMs > 0L && stackExpiryMs <= nowMs) {
        var stackDeletable = new ArrayList<Uri>(all.size());
        var stackKeys = new ArrayList<String>(all.size());
        boolean snoozed = false;
        for (int i = 0; i < all.size(); i++) {
          Uri uri = all.get(i).uri();
          if (!isTrashManagedUri(uri)) continue;
          String key = uri.toString();
          stackDeletable.add(uri);
          stackKeys.add(key);
          Long until = snoozedCache.get(key);
          if (until != null && until > nowMs) snoozed = true;
        }
        if (!stackDeletable.isEmpty()) {
          expiredStacks++;
          expiredBytes += stackBytes;
          expiredUris.addAll(stackDeletable);
          if (!snoozed) {
            dueStacks++;
            dueBytes += stackBytes;
            dueUris.addAll(stackDeletable);
            dueKeys.addAll(stackKeys);
          }
        }
      } else if (stackExpiryMs > nowMs) {
        if (nextExpiryMs == 0L || stackExpiryMs < nextExpiryMs) nextExpiryMs = stackExpiryMs;
        if (stackExpiryMs - nowMs <= 3L * DAY_MILLIS) urgentStacks++;
      }
    }
    return new Summary(
        totalStacks,
        totalBytes,
        expiredStacks,
        expiredBytes,
        expiredUris.isEmpty() ? List.of() : List.copyOf(expiredUris),
        dueStacks,
        dueBytes,
        dueUris.isEmpty() ? List.of() : List.copyOf(dueUris),
        dueKeys.isEmpty() ? List.of() : List.copyOf(dueKeys),
        nextExpiryMs,
        urgentStacks);
  }

  private static JSONObject parseJson(String raw) {
    try {
      return new JSONObject(raw);
    } catch (JSONException e) {
      return new JSONObject();
    }
  }
}
