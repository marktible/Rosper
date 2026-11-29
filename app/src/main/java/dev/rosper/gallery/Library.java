package dev.rosper.gallery;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.*;
import java.io.IOException;
import java.util.*;
import org.json.*;

final class Library {
  record Item(
      Uri uri,
      String name,
      String mime,
      String folder,
      long time,
      long size,
      long modified,
      boolean video) {
    boolean cameraRaw() {
      return rawExtensions.contains(
          name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
    }

    boolean jxl() {
      String lower = name.toLowerCase(Locale.ROOT);
      return lower.endsWith(".jxl") || lower.endsWith(".jpxl") || mime.equals("image/jxl");
    }
  }

  record Stack(List<Item> members, Item motion) {
    Item cover() {
      return members.get(0);
    }
  }

  static boolean isPhotoOrVideoUri(Uri uri) {
    List<String> path = uri.getPathSegments();
    return MediaStore.AUTHORITY.equals(uri.getAuthority())
        && path.size() == 4
        && ("images".equals(path.get(1)) || "video".equals(path.get(1)))
        && "media".equals(path.get(2));
  }

  private static final Comparator<Item> NEWEST_FIRST =
      Comparator.comparingLong(Item::time).reversed().thenComparing(Item::name);

  static List<Stack> trashed(Context c) {
    if (Build.VERSION.SDK_INT < 30) return List.of();
    var items = readMedia(c, true);
    items.sort(NEWEST_FIRST);
    return items.stream()
        .map(item -> new Stack(List.of(item), null))
        .collect(java.util.stream.Collectors.toList());
  }

  private static List<Item> readMedia(Context c, boolean trashed) {
    ContentResolver resolver = c.getContentResolver();
    List<Item> items = new ArrayList<>();
    String[] columns = {
      "_id",
      "_display_name",
      "mime_type",
      "relative_path",
      "datetaken",
      "date_modified",
      "_size",
      "media_type",
      "volume_name"
    };
    var args = new Bundle();
    args.putString(
        ContentResolver.QUERY_ARG_SQL_SELECTION,
        trashed
            ? "media_type IN (1,3) AND is_pending=0"
            : "(media_type IN (1,3) OR _display_name LIKE '%.jxl' OR _display_name LIKE '%.jpxl')"
                + " AND is_pending=0");
    if (Build.VERSION.SDK_INT >= 30)
      args.putInt(
          MediaStore.QUERY_ARG_MATCH_TRASHED,
          trashed ? MediaStore.MATCH_ONLY : MediaStore.MATCH_EXCLUDE);
    try (Cursor cur =
        resolver.query(MediaStore.Files.getContentUri("external"), columns, args, null)) {
      while (cur != null && cur.moveToNext()) {
        boolean video = cur.getInt(7) == 3;
        String volume = cur.getString(8);
        Uri collection =
            video
                ? MediaStore.Video.Media.getContentUri(volume)
                : cur.getInt(7) == 1
                    ? MediaStore.Images.Media.getContentUri(volume)
                    : MediaStore.Files.getContentUri(volume);
        Uri uri = ContentUris.withAppendedId(collection, cur.getLong(0));
        long modified = cur.getLong(5);
        long time = cur.getLong(4);
        items.add(
            new Item(
                uri,
                or(cur.getString(1), "Untitled"),
                or(cur.getString(2), ""),
                volume + "/" + or(cur.getString(3), ""),
                time > 0 ? time : modified * 1000,
                cur.getLong(6),
                modified,
                video));
      }
    } catch (SecurityException ignored) {
      /* Individually granted documents remain accessible. */
    }
    return items;
  }

  static List<Stack> load(Context c) throws Exception {
    List<Item> items = readMedia(c, false);
    for (String value :
        c.getSharedPreferences("library", 0).getStringSet("imports", Collections.emptySet())) {
      try {
        items.add(document(c, Uri.parse(value)));
      } catch (Exception ignored) {
        /* Grant expired or file moved. */
      }
    }
    for (String grant :
        c.getSharedPreferences("library", 0).getStringSet("folders", Collections.emptySet())) {
      try {
        readTree(c, Uri.parse(grant), items);
      } catch (SecurityException ignored) {
      }
    }
    Set<String> seen = new HashSet<>();
    items.removeIf(i -> !seen.add(i.folder() + "\u0000" + i.name()));
    items.sort(NEWEST_FIRST);
    JSONArray input = new JSONArray();
    for (Item i : items)
      input.put(
          new JSONObject().put("name", i.name()).put("folder", i.folder()).put("video", i.video()));
    JSONArray grouped = new JSONArray(Native.group(input.toString()));
    List<Stack> stacks = new ArrayList<>(grouped.length());
    for (int i = 0; i < grouped.length(); i++) {
      JSONObject group = grouped.getJSONObject(i);
      JSONArray members = group.getJSONArray("members");
      List<Item> list = new ArrayList<>(members.length());
      for (int j = 0; j < members.length(); j++) list.add(items.get(members.getInt(j)));
      stacks.add(
          new Stack(list, group.isNull("motion") ? null : items.get(group.getInt("motion"))));
    }
    return stacks;
  }

  static Item document(Context c, Uri uri) throws IOException {
    String name = or(uri.getLastPathSegment(), "Untitled");
    String mime = or(c.getContentResolver().getType(uri), "");
    long size = 0, modified = 0;
    try (Cursor cur = c.getContentResolver().query(uri, null, null, null, null)) {
      if (cur == null || !cur.moveToFirst()) throw new IOException("This file is unavailable.");
      int n = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
      int s = cur.getColumnIndex(OpenableColumns.SIZE);
      int m = cur.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
      if (n >= 0) name = or(cur.getString(n), name);
      if (s >= 0) size = cur.getLong(s);
      if (m >= 0) modified = cur.getLong(m);
    }
    if (isTrashedDocument(uri, name)) throw new IOException("This file is in Trash.");
    String folder = uri.getAuthority() + "/Opened files/";
    if (DocumentsContract.isDocumentUri(c, uri)) {
      String path = DocumentsContract.getDocumentId(uri);
      int split = path.lastIndexOf('/');
      if (split >= 0) folder = folder(uri, path.substring(0, split));
    }
    boolean video =
        mime.startsWith("video/")
            || name.toLowerCase(Locale.ROOT)
                .matches(".*\\.(mov|mp4|m4v|mkv|webm|avi|3gp|ts|m2ts|mpeg|mpg|ogv|flv|wmv)");
    return new Item(uri, name, mime, folder, modified, size, modified, video);
  }

  private static String folder(Uri uri, String parent) {
    int colon = parent.indexOf(':');
    if ("com.android.externalstorage.documents".equals(uri.getAuthority()) && colon >= 0) {
      String volume = parent.substring(0, colon);
      if (volume.equals("primary")) volume = "external_primary";
      return volume + "/" + parent.substring(colon + 1) + "/";
    }
    return uri.getAuthority() + "/" + parent + "/";
  }

  private static final Set<String> rawExtensions =
      Set.of("dng", "cr2", "nef", "nrw", "arw", "orf", "pef", "srw", "raf", "rw2");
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
          "heic",
          "heif",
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

  private static final java.util.regex.Pattern TRASHED_NAME =
      java.util.regex.Pattern.compile("\\.trashed-[0-9]+-.+");

  private static boolean isTrashedDocument(Uri uri, String name) {
    return Build.VERSION.SDK_INT >= 30
        && "com.android.externalstorage.documents".equals(uri.getAuthority())
        && TRASHED_NAME.matcher(name).matches();
  }

  private static void readTree(Context c, Uri tree, List<Item> items) {
    ArrayDeque<String> dirs = new ArrayDeque<>();
    Set<String> visited = new HashSet<>();
    dirs.add(DocumentsContract.getTreeDocumentId(tree));
    String[] columns = {"document_id", "_display_name", "mime_type", "_size", "last_modified"};
    while (!dirs.isEmpty() && !Thread.currentThread().isInterrupted()) {
      String parent = dirs.removeFirst();
      if (!visited.add(parent)) continue;
      Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent);
      try (Cursor cur = c.getContentResolver().query(children, columns, null, null, null)) {
        while (cur != null && cur.moveToNext()) {
          String id = cur.getString(0),
              name = or(cur.getString(1), "Untitled"),
              mime = or(cur.getString(2), "");
          if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
            dirs.addLast(id);
            continue;
          }
          if (isTrashedDocument(tree, name)) continue;
          String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
          boolean video = mime.startsWith("video/") || videoExtensions.contains(ext);
          if (!video
              && !mime.startsWith("image/")
              && !imageExtensions.contains(ext)
              && !rawExtensions.contains(ext)) continue;
          Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
          items.add(
              new Item(
                  uri,
                  name,
                  mime,
                  folder(tree, parent),
                  cur.getLong(4),
                  cur.getLong(3),
                  cur.getLong(4),
                  video));
        }
      }
    }
  }

  static String album(Item i) {
    String path = i.folder().replaceAll("/+$", "");
    return path.substring(path.lastIndexOf('/') + 1);
  }

  static String or(String s, String fallback) {
    return s == null || s.isEmpty() ? fallback : s;
  }
}
