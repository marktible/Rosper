package dev.rosper.gallery;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.*;
import java.io.IOException;
import java.util.*;

final class Library {
  record Item(
      Uri uri,
      String name,
      String mime,
      String folder,
      long time,
      long size,
      long modified,
      boolean video,
      long expires,
      long duration) {
    Item(
        Uri uri,
        String name,
        String mime,
        String folder,
        long time,
        long size,
        long modified,
        boolean video) {
      this(uri, name, mime, folder, time, size, modified, video, 0L, 0L);
    }

    Item(
        Uri uri,
        String name,
        String mime,
        String folder,
        long time,
        long size,
        long modified,
        boolean video,
        long expires) {
      this(uri, name, mime, folder, time, size, modified, video, expires, 0L);
    }

    boolean cameraRaw() {
      int dot = name.lastIndexOf('.');
      return dot >= 0 && name.length() - dot == 4 && isRawExtension(name, dot + 1);
    }

    boolean jxl() {
      if ("image/jxl".equals(mime)) return true;
      int len = name.length();
      return (len >= 4 && name.regionMatches(true, len - 4, ".jxl", 0, 4))
          || (len >= 5 && name.regionMatches(true, len - 5, ".jpxl", 0, 5));
    }
  }

  record Stack(List<Item> members, Item motion) {
    Item cover() {
      return members.get(0);
    }

    List<Item> allItems() {
      if (motion == null) return members;
      List<Item> all = new ArrayList<>(members.size() + 1);
      all.addAll(members);
      all.add(motion);
      return all;
    }
  }

  static boolean isPhotoOrVideoUri(Uri uri) {
    if (uri == null) return false;
    return isPhotoOrVideoUri(uri.getAuthority(), uri.getPathSegments());
  }

  static boolean isPhotoOrVideoUri(String authority, List<String> path) {
    return MediaStore.AUTHORITY.equals(authority)
        && path != null
        && path.size() == 4
        && ("images".equals(path.get(1)) || "video".equals(path.get(1)))
        && "media".equals(path.get(2));
  }

  static boolean isPickerUriPath(List<String> path) {
    if (path == null || path.isEmpty()) return false;
    String first = path.get(0);
    return "picker".equals(first) || "picker_get_content".equals(first);
  }

  static <T> T resolveOriginalUri(
      T uri,
      String authority,
      List<String> path,
      boolean alreadyOriginal,
      boolean hasMediaLocationPermission,
      java.util.function.UnaryOperator<T> requireOriginal) {
    if (uri == null
        || alreadyOriginal
        || !hasMediaLocationPermission
        || !MediaStore.AUTHORITY.equals(authority)
        || isPickerUriPath(path)) {
      return uri;
    }
    try {
      T original = requireOriginal.apply(uri);
      return original != null ? original : uri;
    } catch (SecurityException
        | UnsupportedOperationException
        | IllegalArgumentException ignored) {
      return uri;
    }
  }

  static Uri originalContentUri(Context ctx, Uri uri) {
    if (ctx == null || uri == null) return uri;
    boolean granted =
        ctx.checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
            == android.content.pm.PackageManager.PERMISSION_GRANTED;
    String authority = uri.getAuthority();
    if (!granted || !MediaStore.AUTHORITY.equals(authority)) return uri;
    boolean alreadyOriginal = false;
    try {
      alreadyOriginal =
          Build.VERSION.SDK_INT >= 30
              ? MediaStore.getRequireOriginal(uri)
              : uri.getBooleanQueryParameter("requireOriginal", false);
    } catch (RuntimeException ignored) {
    }
    return resolveOriginalUri(
        uri,
        authority,
        uri.getPathSegments(),
        alreadyOriginal,
        granted,
        MediaStore::setRequireOriginal);
  }

  private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;
  private static final long SYSTEM_TRASH_WINDOW_MS = 30L * DAY_MILLIS;

  private static final Comparator<Item> NEWEST_FIRST =
      (a, b) -> {
        int cmp = Long.compare(b.time(), a.time());
        return cmp != 0 ? cmp : a.name().compareTo(b.name());
      };

  static final Comparator<Item> TRASH_ORDER =
      (a, b) -> {
        int cmp = Long.compare(trashSortTimestamp(b), trashSortTimestamp(a));
        if (cmp != 0) return cmp;
        cmp = Long.compare(b.expires(), a.expires());
        if (cmp != 0) return cmp;
        cmp = Long.compare(b.modified(), a.modified());
        if (cmp != 0) return cmp;
        cmp = Long.compare(b.time(), a.time());
        return cmp != 0 ? cmp : a.name().compareTo(b.name());
      };

  private static long trashSortTimestamp(Item item) {
    if (item.expires() > 0) return item.expires() - SYSTEM_TRASH_WINDOW_MS;
    if (item.modified() > 0) return item.modified() * 1000L;
    return item.time();
  }

  static long inferredTrashedAtMillis(Item item, long nowMs) {
    return item.expires() > 0
        ? Math.max(0L, Math.min(nowMs, item.expires() - SYSTEM_TRASH_WINDOW_MS))
        : nowMs;
  }

  static long effectiveExpiryMillis(Item item, long seenAtMs, int autoDeleteDays) {
    long systemExpiry = item.expires() > 0 ? item.expires() : 0L;
    long retentionExpiry =
        autoDeleteDays > 0 && seenAtMs > 0 ? seenAtMs + autoDeleteDays * DAY_MILLIS : 0L;
    if (systemExpiry > 0 && retentionExpiry > 0) return Math.min(systemExpiry, retentionExpiry);
    return Math.max(systemExpiry, retentionExpiry);
  }

  static long totalSizeBytes(List<Stack> stacks) {
    long total = 0L;
    for (int i = 0; i < stacks.size(); i++) {
      List<Item> items = stacks.get(i).allItems();
      for (int j = 0; j < items.size(); j++) {
        long s = items.get(j).size();
        if (s > 0) total += s;
      }
    }
    return total;
  }

  static String formatDuration(long durationMs) {
    if (durationMs <= 0L) return "";
    long totalSeconds = Math.max(1L, (durationMs + 500L) / 1000L);
    long hours = totalSeconds / 3600L;
    long minutes = (totalSeconds % 3600L) / 60L;
    long seconds = totalSeconds % 60L;
    if (hours > 0) {
      return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
    }
    return String.format(Locale.US, "%d:%02d", minutes, seconds);
  }

  static Comparator<Stack> stackComparator(int sortMode) {
    return switch (sortMode) {
      case GallerySettings.SORT_OLDEST ->
          (a, b) -> {
            int cmp = Long.compare(a.cover().time(), b.cover().time());
            return cmp != 0 ? cmp : a.cover().name().compareToIgnoreCase(b.cover().name());
          };
      case GallerySettings.SORT_NAME ->
          (a, b) -> {
            int cmp = a.cover().name().compareToIgnoreCase(b.cover().name());
            return cmp != 0 ? cmp : Long.compare(b.cover().time(), a.cover().time());
          };
      case GallerySettings.SORT_SIZE ->
          (a, b) -> {
            int cmp = Long.compare(b.cover().size(), a.cover().size());
            return cmp != 0 ? cmp : Long.compare(b.cover().time(), a.cover().time());
          };
      default ->
          (a, b) -> {
            int cmp = Long.compare(b.cover().time(), a.cover().time());
            return cmp != 0 ? cmp : a.cover().name().compareToIgnoreCase(b.cover().name());
          };
    };
  }

  static long mediaStoreGeneration(Context c) {
    if (Build.VERSION.SDK_INT < 30) return -1L;
    try {
      return MediaStore.getGeneration(c, MediaStore.VOLUME_EXTERNAL);
    } catch (RuntimeException ignored) {
      return -1L;
    }
  }

  private static final String[] MEDIA_COLUMNS = {
    "_id",
    "_display_name",
    "mime_type",
    "relative_path",
    "datetaken",
    "date_modified",
    "_size",
    "media_type",
    "volume_name",
    "duration"
  };

  private static final String[] TRASH_COLUMNS = {
    "_id",
    "_display_name",
    "mime_type",
    "relative_path",
    "datetaken",
    "date_modified",
    "_size",
    "media_type",
    "volume_name",
    "date_expires",
    "duration"
  };

  private static final String[] TREE_COLUMNS = {
    "document_id", "_display_name", "mime_type", "_size", "last_modified"
  };

  record TrashLoad(List<Stack> stacks, boolean complete) {}

  private record MediaRead(List<Item> items, boolean ok) {}

  static List<Stack> trashed(Context c) {
    return trashedWithStatus(c).stacks();
  }

  static TrashLoad trashedWithStatus(Context c) {
    if (Build.VERSION.SDK_INT < 30) return new TrashLoad(List.of(), true);
    MediaRead read = readMedia(c, true);
    if (!read.ok()) return new TrashLoad(List.of(), false);
    var items = read.items();
    if (items.isEmpty()) return new TrashLoad(List.of(), true);
    items.sort(TRASH_ORDER);
    List<Stack> stacks = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) stacks.add(new Stack(List.of(items.get(i)), null));
    return new TrashLoad(stacks, true);
  }

  private static MediaRead readMedia(Context c, boolean trashed) {
    ContentResolver resolver = c.getContentResolver();
    List<Item> items = new ArrayList<>();
    Map<String, Uri[]> collectionsByVolume = new HashMap<>(4);
    Map<String, Map<String, String>> foldersByVolume = new HashMap<>(4);
    // Split media_type IN (1,3) and media_type=0 JXL queries so SQLite uses its media_type index
    // instead of a full-table scan across audio/documents/APKs caused by OR _display_name LIKE.
    String[] selections = {
      "media_type IN (1,3) AND is_pending=0",
      "media_type=0 AND (_display_name LIKE '%.jxl' OR _display_name LIKE '%.jpxl'"
          + " OR _display_name LIKE '%.avif' OR _display_name LIKE '%.av2'"
          + " OR _display_name LIKE '%.av2f') AND is_pending=0"
    };
    String[] projection = trashed ? TRASH_COLUMNS : MEDIA_COLUMNS;
    boolean primaryOk = false;
    for (int q = 0; q < selections.length; q++) {
      var args = new Bundle();
      args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selections[q]);
      if (Build.VERSION.SDK_INT >= 30) {
        args.putInt(
            MediaStore.QUERY_ARG_MATCH_TRASHED,
            trashed ? MediaStore.MATCH_ONLY : MediaStore.MATCH_EXCLUDE);
      }
      try (Cursor cur =
          resolver.query(MediaStore.Files.getContentUri("external"), projection, args, null)) {
        if (cur == null) {
          if (q == 0) return new MediaRead(new ArrayList<>(), false);
          continue;
        }
        if (q == 0) primaryOk = true;
        appendMediaCursor(cur, trashed, items, collectionsByVolume, foldersByVolume);
      } catch (SecurityException | IllegalArgumentException ignored) {
        if (q == 0) return new MediaRead(new ArrayList<>(), false);
      }
    }
    return new MediaRead(items, primaryOk);
  }

  private static void appendMediaCursor(
      Cursor cur,
      boolean trashed,
      List<Item> items,
      Map<String, Uri[]> collectionsByVolume,
      Map<String, Map<String, String>> foldersByVolume) {
    int count = cur.getCount();
    if (count <= 0) return;
    if (items instanceof ArrayList<Item> list) list.ensureCapacity(list.size() + count);
    String lastVolume = null;
    Uri[] lastCollections = null;
    Map<String, String> lastFolders = null;
    String lastRel = null;
    String lastFolder = null;
    while (cur.moveToNext()) {
      int mediaType = cur.getInt(7);
      boolean video = mediaType == 3;
      String volume = or(cur.getString(8), "external_primary");
      if (lastCollections == null || !Objects.equals(volume, lastVolume)) {
        lastVolume = volume;
        lastCollections = collectionsByVolume.get(volume);
        if (lastCollections == null) {
          lastCollections =
              new Uri[] {
                MediaStore.Images.Media.getContentUri(volume),
                MediaStore.Video.Media.getContentUri(volume),
                MediaStore.Files.getContentUri(volume)
              };
          collectionsByVolume.put(volume, lastCollections);
        }
        lastFolders = foldersByVolume.computeIfAbsent(volume, k -> new HashMap<>());
        lastRel = null;
        lastFolder = null;
      }
      Uri collection =
          video ? lastCollections[1] : mediaType == 1 ? lastCollections[0] : lastCollections[2];
      Uri uri = ContentUris.withAppendedId(collection, cur.getLong(0));
      String rel = or(cur.getString(3), "");
      String folder;
      if (rel.equals(lastRel)) {
        folder = lastFolder;
      } else {
        folder = lastFolders.get(rel);
        if (folder == null) {
          folder = volume + "/" + rel;
          lastFolders.put(rel, folder);
        }
        lastRel = rel;
        lastFolder = folder;
      }
      String rawName = or(cur.getString(1), "Untitled");
      String name = trashed ? stripTrashedPrefix(rawName) : rawName;
      long modified = cur.getLong(5);
      long time = cur.getLong(4);
      long expires = 0L;
      if (trashed) {
        long expiresSec = cur.getLong(9);
        if (expiresSec <= 0L) expiresSec = parseTrashedExpirySeconds(rawName);
        if (expiresSec > 0L) expires = expiresSec * 1000L;
      }
      long duration = video ? Math.max(0L, cur.getLong(trashed ? 10 : 9)) : 0L;
      items.add(
          new Item(
              uri,
              name,
              or(cur.getString(2), ""),
              folder,
              time > 0 ? time : modified * 1000,
              cur.getLong(6),
              modified,
              video,
              expires,
              duration));
    }
  }

  static List<Stack> load(Context c) throws Exception {
    List<Item> items = readMedia(c, false).items();
    SharedPreferences prefs = c.getSharedPreferences("library", 0);
    for (String value : prefs.getStringSet("imports", Collections.emptySet())) {
      try {
        items.add(document(c, Uri.parse(value)));
      } catch (Exception ignored) {
        /* Grant expired or file moved. */
      }
    }
    for (String grant : prefs.getStringSet("folders", Collections.emptySet())) {
      try {
        readTree(c, Uri.parse(grant), items);
      } catch (RuntimeException ignored) {
        /* Skip unavailable or misbehaving document providers. */
      }
    }
    if (items.size() > 1) {
      deduplicate(items);
      items.sort(NEWEST_FIRST);
    }
    return groupStacks(items);
  }

  static void deduplicate(List<Item> items) {
    if (items.size() <= 1) return;
    Map<String, Map<String, Integer>> seenByFolder = new HashMap<>();
    Set<Uri> seenUntitled = null;
    List<Item> unique = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      Item item = items.get(i);
      if ("Untitled".equals(item.name()) && item.uri() != null) {
        if (seenUntitled == null) seenUntitled = new HashSet<>();
        if (seenUntitled.add(item.uri())) unique.add(item);
        continue;
      }
      Map<String, Integer> folderMap =
          seenByFolder.computeIfAbsent(item.folder(), k -> new HashMap<>());
      Integer prevIndex = folderMap.get(item.name());
      if (prevIndex == null) {
        folderMap.put(item.name(), unique.size());
        unique.add(item);
      } else {
        Item existing = unique.get(prevIndex);
        if (isGenericMediaFilesUri(existing.uri()) && !isMediaStoreUri(item.uri())) {
          unique.set(prevIndex, item);
        }
      }
    }
    if (unique.size() != items.size()) {
      items.clear();
      items.addAll(unique);
    } else {
      for (int i = 0; i < unique.size(); i++) items.set(i, unique.get(i));
    }
  }

  private static boolean isMediaStoreUri(Uri uri) {
    return uri != null && MediaStore.AUTHORITY.equals(uri.getAuthority());
  }

  private static boolean isGenericMediaFilesUri(Uri uri) {
    return isMediaStoreUri(uri) && !isPhotoOrVideoUri(uri);
  }

  static List<Stack> groupStacks(List<Item> items) {
    int n = items.size();
    if (n == 0) return List.of();
    Map<String, Map<String, Integer>> moviesByFolder = null;
    for (int i = 0; i < n; i++) {
      Item item = items.get(i);
      if (!item.video()) continue;
      String name = item.name();
      int dot = name.lastIndexOf('.');
      if (!extEquals(name, dot, "mov")) continue;
      String stem = (dot >= 0 ? name.substring(0, dot) : name).toLowerCase(Locale.ROOT);
      if (moviesByFolder == null) moviesByFolder = new HashMap<>();
      moviesByFolder.computeIfAbsent(item.folder(), k -> new HashMap<>()).put(stem, i);
    }
    int[] pairMovie = null;
    boolean[] hidden = null;
    if (moviesByFolder != null) {
      pairMovie = new int[n];
      Arrays.fill(pairMovie, -1);
      hidden = new boolean[n];
      for (int i = 0; i < n; i++) {
        Item item = items.get(i);
        if (item.video()) continue;
        Map<String, Integer> folderMovies = moviesByFolder.get(item.folder());
        if (folderMovies == null || folderMovies.isEmpty()) continue;
        String name = item.name();
        int dot = name.lastIndexOf('.');
        if (!isLivePhotoExt(name, dot)) continue;
        String stem = (dot >= 0 ? name.substring(0, dot) : name).toLowerCase(Locale.ROOT);
        Integer movie = folderMovies.remove(stem);
        if (movie != null) {
          pairMovie[i] = movie;
          hidden[movie] = true;
        }
      }
    }
    List<Stack> result = new ArrayList<>(n);
    Map<String, Map<String, ArrayList<Item>>> burstsByFolder = null;
    boolean coverPromoted = false;
    for (int i = 0; i < n; i++) {
      if (hidden != null && hidden[i]) continue;
      Item item = items.get(i);
      int movieIdx = pairMovie != null ? pairMovie[i] : -1;
      if (!item.video() && movieIdx < 0) {
        String name = item.name();
        int dot = name.lastIndexOf('.');
        int stemEnd = dot >= 0 ? dot : name.length();
        int burstPos = burstPrefixEnd(name, stemEnd);
        if (burstPos > 0) {
          String key = name.substring(0, burstPos).toLowerCase(Locale.ROOT);
          if (burstsByFolder == null) burstsByFolder = new HashMap<>();
          Map<String, ArrayList<Item>> folderBursts =
              burstsByFolder.computeIfAbsent(item.folder(), k -> new HashMap<>());
          ArrayList<Item> members = folderBursts.get(key);
          if (members == null) {
            members = new ArrayList<>(4);
            folderBursts.put(key, members);
            result.add(new Stack(members, null));
          }
          if (stemEnd >= 6 && name.regionMatches(true, stemEnd - 6, "_cover", 0, 6)) {
            if (!members.isEmpty()) coverPromoted = true;
            members.add(0, item);
          } else {
            members.add(item);
          }
          continue;
        }
      }
      result.add(new Stack(List.of(item), movieIdx >= 0 ? items.get(movieIdx) : null));
    }
    if (coverPromoted && result.size() > 1) {
      result.sort(stackComparator(GallerySettings.SORT_NEWEST));
    }
    return result;
  }

  private static int burstPrefixEnd(String name, int stemEnd) {
    for (int i = stemEnd - 5; i > 0; i--) {
      if (name.regionMatches(true, i, "burst", 0, 5)) {
        char before = name.charAt(i - 1);
        if (before != '_' && before != '-' && before != '.' && before != ' ') continue;
        int s = i + 5;
        int e = stemEnd;
        while (s < e && (name.charAt(s) == '_' || name.charAt(s) == '-')) s++;
        while (e - s >= 6 && name.regionMatches(true, e - 6, "_cover", 0, 6)) e -= 6;
        if (s >= e) return -1;
        for (int k = s; k < e; k++) {
          char ch = name.charAt(k);
          if (ch < '0' || ch > '9') return -1;
        }
        return i;
      }
    }
    return -1;
  }

  private static boolean extEquals(String name, int dot, String extLower) {
    if (dot < 0) return false;
    int len = extLower.length();
    return name.length() - dot - 1 == len && name.regionMatches(true, dot + 1, extLower, 0, len);
  }

  private static boolean isLivePhotoExt(String name, int dot) {
    if (dot < 0) return false;
    int extLen = name.length() - dot - 1;
    if (extLen == 3) return name.regionMatches(true, dot + 1, "jpg", 0, 3);
    if (extLen == 4)
      return name.regionMatches(true, dot + 1, "heic", 0, 4)
          || name.regionMatches(true, dot + 1, "heif", 0, 4)
          || name.regionMatches(true, dot + 1, "jpeg", 0, 4);
    return false;
  }

  private static char toLowerAscii(char c) {
    return (c >= 'A' && c <= 'Z') ? (char) (c + 32) : c;
  }

  private static boolean isRawExtension(String name, int offset) {
    char c0 = toLowerAscii(name.charAt(offset));
    char c1 = toLowerAscii(name.charAt(offset + 1));
    char c2 = toLowerAscii(name.charAt(offset + 2));
    if (c0 > 0x7f || c1 > 0x7f || c2 > 0x7f) return false;
    return switch ((c0 << 16) | (c1 << 8) | c2) {
      case ('d' << 16) | ('n' << 8) | 'g',
          ('c' << 16) | ('r' << 8) | '2',
          ('n' << 16) | ('e' << 8) | 'f',
          ('n' << 16) | ('r' << 8) | 'w',
          ('a' << 16) | ('r' << 8) | 'w',
          ('o' << 16) | ('r' << 8) | 'f',
          ('p' << 16) | ('e' << 8) | 'f',
          ('s' << 16) | ('r' << 8) | 'w',
          ('r' << 16) | ('a' << 8) | 'f',
          ('r' << 16) | ('w' << 8) | '2',
          ('c' << 16) | ('r' << 8) | '3' ->
          true;
      default -> false;
    };
  }

  private static boolean hasVideoExtension(String name) {
    int dot = name.lastIndexOf('.');
    return dot >= 0
        && dot + 1 < name.length()
        && videoExtensions.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
  }

  static boolean containsIgnoreCase(String text, String queryLower) {
    int qLen = queryLower.length();
    if (qLen == 0) return true;
    int tLen = text.length();
    if (qLen > tLen) return false;
    char firstLower = queryLower.charAt(0);
    char firstUpper = Character.toUpperCase(firstLower);
    int max = tLen - qLen;
    for (int i = 0; i <= max; i++) {
      char c = text.charAt(i);
      if ((c == firstLower || c == firstUpper) && text.regionMatches(true, i, queryLower, 0, qLen))
        return true;
    }
    return false;
  }

  private static final String[] MONTH_NAMES_LOWER = {
    "january",
    "february",
    "march",
    "april",
    "may",
    "june",
    "july",
    "august",
    "september",
    "october",
    "november",
    "december"
  };

  static boolean matches(Stack stack, int filter, String queryLower) {
    var cover = stack.cover();
    boolean matchesType =
        switch (filter) {
          case 1 -> !cover.video();
          case 2 -> cover.video();
          case 3 -> stack.members().size() > 1;
          case 4 -> cover.jxl();
          default -> true;
        };
    if (!matchesType) return false;
    if (queryLower.isEmpty()) return true;
    int len = queryLower.length();
    int start = 0;
    while (start < len) {
      while (start < len && Character.isWhitespace(queryLower.charAt(start))) start++;
      if (start >= len) break;
      int end = start;
      while (end < len && !Character.isWhitespace(queryLower.charAt(end))) end++;
      String token = (start == 0 && end == len) ? queryLower : queryLower.substring(start, end);
      if (!matchesToken(stack, token)) return false;
      start = end;
    }
    return true;
  }

  private static boolean matchesToken(Stack stack, String token) {
    Item cover = stack.cover();
    String folder = searchableFolder(cover.folder());
    if (containsIgnoreCase(folder, token)) return true;
    List<Item> members = stack.members();
    for (int i = 0; i < members.size(); i++) {
      if (containsIgnoreCase(members.get(i).name(), token)) return true;
    }
    return matchesDateToken(cover.time(), token);
  }

  private static String searchableFolder(String folder) {
    if (folder == null || folder.isEmpty()) return "";
    if (folder.startsWith("external_primary/")) return folder.substring("external_primary/".length());
    return folder;
  }

  private static int parseDigits(String s, int start, int end) {
    int value = 0;
    for (int i = start; i < end; i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') return -1;
      value = value * 10 + (c - '0');
    }
    return value;
  }

  static boolean isPossibleDateToken(String token) {
    if (token == null) return false;
    int len = token.length();
    if (len < 3 || len > 10) return false;
    char first = token.charAt(0);
    if (first >= '0' && first <= '9') {
      if (len != 4 && len != 7 && len != 10) return false;
      int year = parseDigits(token, 0, 4);
      if (year < 1969 || year > 2999) return false;
      if (len >= 7) {
        if (token.charAt(4) != '-') return false;
        int month = parseDigits(token, 5, 7);
        if (month < 1 || month > 12) return false;
      }
      if (len == 10) {
        if (token.charAt(7) != '-') return false;
        int day = parseDigits(token, 8, 10);
        if (day < 1 || day > 31) return false;
      }
      return true;
    }
    if (len > 9) return false;
    for (int i = 0; i < MONTH_NAMES_LOWER.length; i++) {
      if (MONTH_NAMES_LOWER[i].startsWith(token)) return true;
    }
    return false;
  }

  static boolean matchesDateToken(long timeMs, String token) {
    if (timeMs <= 0L || !isPossibleDateToken(token)) return false;
    java.time.LocalDate date =
        java.time.Instant.ofEpochMilli(timeMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate();
    char first = token.charAt(0);
    if (first >= '0' && first <= '9') {
      if (date.getYear() != parseDigits(token, 0, 4)) return false;
      if (token.length() == 4) return true;
      if (date.getMonthValue() != parseDigits(token, 5, 7)) return false;
      if (token.length() == 7) return true;
      return date.getDayOfMonth() == parseDigits(token, 8, 10);
    }
    String month = MONTH_NAMES_LOWER[date.getMonthValue() - 1];
    return month.startsWith(token);
  }

  record MediaDocumentMetadata(long time, long modified, String folder) {}

  static MediaDocumentMetadata resolveMediaStoreDocumentMetadata(
      String authority,
      String volumeName,
      String relativePath,
      long dateTakenMs,
      long dateModifiedSec,
      long fallbackLastModifiedMs) {
    long modified = dateModifiedSec > 0L ? dateModifiedSec : fallbackLastModifiedMs;
    long time =
        dateTakenMs > 0L
            ? dateTakenMs
            : (dateModifiedSec > 0L ? dateModifiedSec * 1000L : fallbackLastModifiedMs);
    String folder;
    if (relativePath != null && !relativePath.isEmpty()) {
      String volume = or(volumeName, "external_primary");
      folder = withTrailingSlash(volume, relativePath);
    } else {
      folder = authority + "/Opened files/";
    }
    return new MediaDocumentMetadata(time, modified, folder);
  }

  static Item document(Context c, Uri uri) throws IOException {
    String name = or(uri.getLastPathSegment(), "Untitled");
    String mime = or(c.getContentResolver().getType(uri), "");
    boolean mediaStore = isMediaStoreUri(uri);
    long size = 0, modified = 0, time = 0, duration = 0;
    String folder = uri.getAuthority() + "/Opened files/";
    try (Cursor cur = c.getContentResolver().query(uri, null, null, null, null)) {
      if (cur == null || !cur.moveToFirst()) throw new IOException("This file is unavailable.");
      int n = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
      int s = cur.getColumnIndex(OpenableColumns.SIZE);
      int m = cur.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
      if (n >= 0) name = or(cur.getString(n), name);
      if (s >= 0) size = cur.getLong(s);
      if (m >= 0) modified = cur.getLong(m);
      time = modified;
      if (mediaStore) {
        int mimeCol = cur.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
        if (mime.isEmpty() && mimeCol >= 0) mime = or(cur.getString(mimeCol), mime);
        int takenCol = cur.getColumnIndex("datetaken");
        int modCol = cur.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
        int relCol = cur.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH);
        int volCol = cur.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME);
        int durCol = cur.getColumnIndex("duration");
        long dateTaken = takenCol >= 0 ? cur.getLong(takenCol) : 0L;
        long dateModified = modCol >= 0 ? cur.getLong(modCol) : 0L;
        String relPath = relCol >= 0 ? cur.getString(relCol) : null;
        String volume = volCol >= 0 ? cur.getString(volCol) : null;
        MediaDocumentMetadata meta =
            resolveMediaStoreDocumentMetadata(
                String.valueOf(uri.getAuthority()),
                volume,
                relPath,
                dateTaken,
                dateModified,
                modified);
        time = meta.time();
        modified = meta.modified();
        folder = meta.folder();
        if (durCol >= 0) duration = Math.max(0L, cur.getLong(durCol));
      }
    }
    if (isTrashedDocument(uri, name)) throw new IOException("This file is in Trash.");
    if (!mediaStore && DocumentsContract.isDocumentUri(c, uri)) {
      String path = DocumentsContract.getDocumentId(uri);
      int split = path.lastIndexOf('/');
      if (split >= 0) folder = folder(uri, path.substring(0, split));
    }
    boolean video = mime.startsWith("video/") || hasVideoExtension(name);
    return new Item(uri, name, mime, folder, time, size, modified, video, 0L, video ? duration : 0L);
  }

  private static String folder(Uri uri, String parent) {
    int colon = parent.indexOf(':');
    if ("com.android.externalstorage.documents".equals(uri.getAuthority()) && colon >= 0) {
      String volume = parent.substring(0, colon);
      if (volume.equals("primary")) volume = "external_primary";
      return withTrailingSlash(volume, parent.substring(colon + 1));
    }
    return withTrailingSlash(String.valueOf(uri.getAuthority()), parent);
  }

  private static String withTrailingSlash(String root, String sub) {
    int start = 0;
    int end = sub.length();
    while (start < end && sub.charAt(start) == '/') start++;
    while (end > start && sub.charAt(end - 1) == '/') end--;
    if (start == end) return root + "/";
    return root + "/" + sub.substring(start, end) + "/";
  }

  private static final Set<String> rawExtensions =
      Set.of("dng", "cr2", "nef", "nrw", "arw", "orf", "pef", "srw", "raf", "rw2", "cr3");
  private static final Set<String> imageExtensions =
      Set.of(
          "jxl",
          "jpxl",
          "jp2",
          "j2k",
          "j2c",
          "jpc",
          "jpg",
          "jpeg",
          "png",
          "apng",
          "gif",
          "webp",
          "avif",
          "av2",
          "av2f",
          "heic",
          "heif",
          "hif",
          "bmp",
          "dib",
          "dng",
          "tiff",
          "tif",
          "ico",
          "pnm",
          "ppm",
          "pgm",
          "pam",
          "pbm",
          "qoi",
          "tga",
          "ff",
          "farbfeld",
          "exr",
          "hdr",
          "dds",
          "wbmp");
  private static final Set<String> videoExtensions =
      Set.of(
          "mov", "mp4", "m4v", "mkv", "webm", "avi", "3gp", "3g2", "ts", "m2ts", "mpeg", "mpg",
          "ogv", "flv", "wmv");

  private static final String TRASHED_PREFIX = ".trashed-";

  private static int trashedPrefixEnd(String name) {
    if (!name.startsWith(TRASHED_PREFIX)) return -1;
    int i = TRASHED_PREFIX.length();
    int len = name.length();
    int digits = 0;
    while (i < len) {
      char c = name.charAt(i);
      if (c >= '0' && c <= '9') {
        digits++;
        i++;
      } else {
        break;
      }
    }
    if (digits == 0 || i >= len - 1 || name.charAt(i) != '-') return -1;
    return i + 1;
  }

  private static String stripTrashedPrefix(String name) {
    int end = trashedPrefixEnd(name);
    return end > 0 ? name.substring(end) : name;
  }

  private static long parseTrashedExpirySeconds(String name) {
    int end = trashedPrefixEnd(name);
    if (end <= 0) return 0L;
    long value = 0L;
    for (int i = TRASHED_PREFIX.length(); i < end - 1; i++) {
      long next = value * 10L + (name.charAt(i) - '0');
      if (next < value) return 0L;
      value = next;
    }
    return value;
  }

  private static boolean isTrashedDocument(Uri uri, String name) {
    if (Build.VERSION.SDK_INT < 30) return false;
    String authority = uri.getAuthority();
    return ("com.android.externalstorage.documents".equals(authority)
            || "com.android.providers.media.documents".equals(authority))
        && trashedPrefixEnd(name) > 0;
  }

  private static void readTree(Context c, Uri tree, List<Item> items) {
    ArrayDeque<String> dirs = new ArrayDeque<>();
    Set<String> visited = new HashSet<>();
    dirs.add(DocumentsContract.getTreeDocumentId(tree));
    ContentResolver resolver = c.getContentResolver();
    while (!dirs.isEmpty() && !Thread.currentThread().isInterrupted()) {
      String parent = dirs.removeFirst();
      if (!visited.add(parent)) continue;
      String dirFolder = folder(tree, parent);
      Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent);
      try {
        try (Cursor cur = resolver.query(children, TREE_COLUMNS, null, null, null)) {
          while (cur != null && cur.moveToNext()) {
            String id = cur.getString(0),
                name = or(cur.getString(1), "Untitled"),
                mime = or(cur.getString(2), "");
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
              if (!shouldSkipTreeDir(name)) dirs.addLast(id);
              continue;
            }
            if (isTrashedDocument(tree, name)) continue;
            boolean video = mime.startsWith("video/");
            boolean supported = video || mime.startsWith("image/");
            if (!supported) {
              int dot = name.lastIndexOf('.');
              if (dot < 0 || dot + 1 >= name.length()) continue;
              String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
              video = videoExtensions.contains(ext);
              if (!video && !imageExtensions.contains(ext) && !rawExtensions.contains(ext)) {
                continue;
              }
            }
            Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
            long modified = cur.getLong(4);
            items.add(
                new Item(uri, name, mime, dirFolder, modified, cur.getLong(3), modified, video));
          }
        }
      } catch (RuntimeException e) {
        // Skip this directory; keep scanning the rest of the tree.
      }
    }
  }

  static boolean shouldSkipTreeDir(String name) {
    if (name == null || name.isEmpty() || name.charAt(0) != '.') return false;
    return name.equalsIgnoreCase(".thumbnails")
        || name.equalsIgnoreCase(".trash")
        || name.equalsIgnoreCase(".trashed")
        || name.regionMatches(true, 0, ".trash-", 0, 7)
        || name.regionMatches(true, 0, ".trashed-", 0, 9);
  }

  static String album(Item i) {
    return albumName(i.folder());
  }

  static String albumName(String folder) {
    int end = folder.length();
    while (end > 0 && folder.charAt(end - 1) == '/') end--;
    int start = folder.lastIndexOf('/', end - 1) + 1;
    return folder.substring(start, end);
  }

  static String parentFolderName(String folder) {
    if (folder == null || folder.isEmpty()) return "";
    int end = folder.length();
    while (end > 0 && folder.charAt(end - 1) == '/') end--;
    int slash = folder.lastIndexOf('/', end - 1);
    if (slash <= 0) return "";
    while (slash > 0 && folder.charAt(slash - 1) == '/') slash--;
    int prevSlash = folder.lastIndexOf('/', slash - 1);
    String parent = folder.substring(prevSlash + 1, slash);
    return "external_primary".equals(parent) ? "" : parent;
  }

  static String or(String s, String fallback) {
    return s == null || s.isEmpty() ? fallback : s;
  }
}
