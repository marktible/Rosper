package dev.rosper.gallery;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.Path;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.provider.MediaStore;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.widget.NestedScrollView;
import androidx.exifinterface.media.ExifInterface;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.ExoPlayer;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.IOException;
import java.io.InputStream;
import java.text.DateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** File details bottom sheet with EXIF, video stream metadata, GPS Maps link, and RGB histogram. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class MediaInfoSheet {
  static final int HISTOGRAM_BINS = 64;
  private static final int HISTOGRAM_SAMPLE_EDGE = 160;

  private MediaInfoSheet() {}

  static BottomSheetDialog create(
      MainActivity a,
      Library.Item selected,
      JSONObject nativeInfo,
      int activeChannel,
      int knownWidth,
      int knownHeight,
      Bitmap displayBitmap,
      ExoPlayer player,
      ExecutorService metadataExecutor,
      Handler main,
      IntConsumer onSelectChannel) {
    BottomSheetDialog dialog = new BottomSheetDialog(a);
    NestedScrollView scroll = new NestedScrollView(a);
    scroll.setNestedScrollingEnabled(true);
    DisplayRefresh.requestHighFrameRate(scroll);
    LinearLayout list = Ui.column(a);
    Ui.pad(list, 24, 20, 24, 28);
    scroll.addView(
        list,
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    dialog.setContentView(scroll);
    // Skip collapsed state and expand smoothly so tall EXIF sheets scroll cleanly; nested
    // scrolling ensures drag-to-dismiss only engages when NestedScrollView reaches scrollY == 0.
    BottomSheetBehavior<FrameLayout> behavior = dialog.getBehavior();
    behavior.setDraggable(true);
    behavior.setSkipCollapsed(true);
    behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    DisplayRefresh.applyWindow(dialog.getWindow(), a);
    // Track detachment on the content view rather than dialog.setOnDismissListener, which
    // Viewer.trackDialog() overwrites after create() returns.
    AtomicBoolean cancelled = new AtomicBoolean();
    scroll.addOnAttachStateChangeListener(
        new View.OnAttachStateChangeListener() {
          @Override
          public void onViewAttachedToWindow(View v) {
            DisplayRefresh.applyWindow(dialog.getWindow(), a);
          }

          @Override
          public void onViewDetachedFromWindow(View v) {
            cancelled.set(true);
          }
        });
    Context appCtx = a.getApplicationContext();
    BooleanSupplier isCancelled = () -> cancelled.get() || a.isFinishing() || a.isDestroyed();

    var headerRow = Ui.row(a);
    TextView title = Ui.label(a, "File details", 26, a.color(R.color.ink));
    headerRow.addView(title, Ui.weight());
    var copyButton =
        Ui.button(
            a,
            "Copy name",
            () -> {
              var clipboard =
                  (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
              if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("File name", selected.name()));
                a.toast("File name copied");
              }
            });
    headerRow.addView(copyButton);
    list.addView(headerRow, -1, -2);

    TextView cameraCard = Ui.label(a, "", 13, a.color(R.color.ink));
    cameraCard.setBackground(Ui.shape(a.color(R.color.tile), a.dp(12)));
    Ui.pad(cameraCard, 14, 10, 14, 10);
    cameraCard.setVisibility(View.GONE);
    var cardParams = new LinearLayout.LayoutParams(-1, -2);
    cardParams.topMargin = a.dp(12);
    list.addView(cameraCard, cardParams);

    HistogramView histogramView = null;
    if (!selected.video()) {
      histogramView = new HistogramView(a);
      histogramView.setBackground(Ui.shape(a.color(R.color.tile), a.dp(12)));
      histogramView.setVisibility(View.GONE);
      var histParams = new LinearLayout.LayoutParams(-1, a.dp(74));
      histParams.topMargin = a.dp(10);
      list.addView(histogramView, histParams);
    }

    boolean inTrash = a.inTrash();
    field(a, list, "Name", selected.name());
    if (inTrash) {
      field(a, list, "Status", "In Trash");
      String album = Library.album(selected);
      if (!album.isEmpty()) field(a, list, "Original album", album);
      long trashedAt = a.trashSeenAt(selected);
      if (trashedAt > 0) {
        field(a, list, "Trashed", DateFormat.getDateTimeInstance().format(new Date(trashedAt)));
      }
      long expiresAt = a.trashExpiresAt(selected);
      String expiryLabel = a.trashExpiryLabel(selected);
      if (expiresAt > 0) {
        String dateText = DateFormat.getDateTimeInstance().format(new Date(expiresAt));
        field(
            a,
            list,
            "Expires",
            expiryLabel != null && !expiryLabel.isEmpty()
                ? expiryLabel + " (" + dateText + ")"
                : dateText);
      } else if (expiryLabel != null && !expiryLabel.isEmpty()) {
        field(a, list, "Expires", expiryLabel);
      }
    } else {
      field(a, list, "Album", Library.album(selected));
    }
    String initialLocation =
        formatFileLocation(null, null, null, selected.folder(), selected.name());
    final TextView locationView =
        initialLocation.isEmpty() ? null : field(a, list, "File location", initialLocation);
    if (selected.size() > 0) {
      field(a, list, "File size", Formatter.formatFileSize(a, selected.size()));
    }
    if (selected.time() > 0) {
      field(a, list, "Date", DateFormat.getDateTimeInstance().format(new Date(selected.time())));
    }
    if (!selected.mime().isEmpty()) field(a, list, "Media type", selected.mime());

    if (locationView != null && selected.uri() != null) {
      executeSafely(
          metadataExecutor,
          () -> {
            if (isCancelled.getAsBoolean()) return;
            String resolved = queryFileLocation(appCtx, selected);
            if (resolved == null
                || resolved.isEmpty()
                || resolved.equals(initialLocation)
                || isCancelled.getAsBoolean()) {
              return;
            }
            main.post(
                () -> {
                  if (!cancelled.get()
                      && dialog.isShowing()
                      && !a.isFinishing()
                      && !a.isDestroyed()) {
                    locationView.setText(resolved);
                  }
                });
          });
    }

    // Capture ExoPlayer formats on main thread before handing off to background executor.
    Format videoFormat = player != null ? player.getVideoFormat() : null;
    Format audioFormat = player != null ? player.getAudioFormat() : null;

    if (histogramView != null) {
      final HistogramView targetHist = histogramView;
      executeSafely(
          metadataExecutor,
          () -> {
            if (isCancelled.getAsBoolean()) return;
            int[][] bins = computeHistogramForItem(appCtx, selected, displayBitmap, isCancelled);
            if (bins == null || isCancelled.getAsBoolean()) return;
            main.post(
                () -> {
                  if (!cancelled.get()
                      && dialog.isShowing()
                      && !a.isFinishing()
                      && !a.isDestroyed()) {
                    targetHist.setData(bins[0], bins[1], bins[2], bins[3]);
                    targetHist.setVisibility(View.VISIBLE);
                  }
                });
          });
    }

    if (nativeInfo != null) {
      int nw = nativeInfo.optInt("width"), nh = nativeInfo.optInt("height");
      if (nw > 0 && nh > 0) {
        field(a, list, "Dimensions", formatDimensions(nw, nh));
      }
      JSONArray rows = nativeInfo.optJSONArray("details");
      if (rows != null) {
        for (int i = 0; i < rows.length(); i++) {
          JSONArray row = rows.optJSONArray(i);
          if (row == null) continue;
          String k = row.optString(0);
          String v = row.optString(1);
          if ("XMP".equals(k)) {
            if (!v.isEmpty()) {
              field(
                  a,
                  list,
                  "XMP metadata",
                  Formatter.formatShortFileSize(a, v.length()));
            }
            continue;
          }
          if (!v.isEmpty()) field(a, list, k, v);
        }
      }
      JSONArray channels = nativeInfo.optJSONArray("channels");
      if (channels != null && channels.length() > 0 && onSelectChannel != null) {
        list.addView(
            Ui.button(
                a,
                "View channels",
                () -> {
                  String[] names = new String[channels.length() + 1];
                  names[0] = "Composite";
                  for (int i = 1; i < names.length; i++) names[i] = channels.optString(i - 1);
                  int checked = Math.max(0, Math.min(names.length - 1, activeChannel + 1));
                  dialog.dismiss();
                  new MaterialAlertDialogBuilder(a)
                      .setTitle("Image channels")
                      .setSingleChoiceItems(
                          names,
                          checked,
                          (d, which) -> {
                            onSelectChannel.accept(which - 1);
                            d.dismiss();
                          })
                      .show();
                }));
      }
      if (nativeInfo.optBoolean("reconstruct")) {
        list.addView(
            Ui.button(
                a,
                "Save original JPEG",
                () -> {
                  dialog.dismiss();
                  a.exportJpeg(selected);
                }));
      }
      String nativeSummary = nativeInfo.optString("camera_summary", "");
      if (!nativeSummary.isEmpty()) {
        cameraCard.setText(nativeSummary);
        cameraCard.setVisibility(View.VISIBLE);
      }
      JSONArray gps = nativeInfo.optJSONArray("gps");
      if (gps != null && gps.length() >= 2) {
        double lat = gps.optDouble(0, Double.NaN), lon = gps.optDouble(1, Double.NaN);
        if (Double.isFinite(lat) && Double.isFinite(lon)) {
          addMapsButton(a, list, new double[] {lat, lon});
        }
      }
    } else {
      executeSafely(
          metadataExecutor,
          () -> {
            if (isCancelled.getAsBoolean()) return;
            Map<String, String> fields = new LinkedHashMap<>();
            String[] summaryHolder = {""};
            double[][] gpsHolder = {null};
            try {
              if (selected.video()) {
                readVideoMetadata(appCtx, selected, videoFormat, audioFormat, fields, gpsHolder);
              } else {
                try (InputStream in = openExifInputStream(appCtx, selected.uri())) {
                  ExifInterface ex = new ExifInterface(Objects.requireNonNull(in));
                  ExifFormat.Details details = ExifFormat.read(ex, knownWidth, knownHeight);
                  summaryHolder[0] = details.cameraSummary();
                  fields.putAll(details.fields());
                  gpsHolder[0] = details.latLong();
                }
              }
            } catch (Exception ignored) {
              if (!selected.video() && knownWidth > 0 && knownHeight > 0) {
                fields.put("Dimensions", formatDimensions(knownWidth, knownHeight));
              }
            }
            if (isCancelled.getAsBoolean()) return;
            main.post(
                () -> {
                  if (cancelled.get()
                      || !dialog.isShowing()
                      || a.isFinishing()
                      || a.isDestroyed()) {
                    return;
                  }
                  if (!summaryHolder[0].isEmpty()) {
                    cameraCard.setText(summaryHolder[0]);
                    cameraCard.setVisibility(View.VISIBLE);
                  }
                  fields.forEach(
                      (k, v) -> {
                        if (v != null && !v.isEmpty()) field(a, list, k, v);
                      });
                  double[] latLong = gpsHolder[0];
                  if (latLong != null) addMapsButton(a, list, latLong);
                });
          });
    }
    return dialog;
  }

  static void executeSafely(ExecutorService executor, Runnable task) {
    if (executor == null || task == null || executor.isShutdown()) return;
    try {
      executor.execute(task);
    } catch (RejectedExecutionException ignored) {
    }
  }

  private static InputStream openExifInputStream(Context ctx, Uri uri) throws IOException {
    ContentResolver resolver = ctx.getContentResolver();
    Uri original = Library.originalContentUri(ctx, uri);
    if (!Objects.equals(original, uri)) {
      try {
        InputStream in = resolver.openInputStream(original);
        if (in != null) return in;
      } catch (SecurityException
          | UnsupportedOperationException
          | IllegalArgumentException ignored) {
        // Fall back to standard URI when provider rejects requireOriginal.
      }
    }
    return resolver.openInputStream(uri);
  }

  private static void readVideoMetadata(
      Context ctx,
      Library.Item selected,
      Format videoFormat,
      Format audioFormat,
      Map<String, String> fields,
      double[][] gpsHolder)
      throws Exception {
    try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
      Uri original = Library.originalContentUri(ctx, selected.uri());
      if (!Objects.equals(original, selected.uri())) {
        try {
          r.setDataSource(ctx, original);
        } catch (RuntimeException ignored) {
          r.setDataSource(ctx, selected.uri());
        }
      } else {
        r.setDataSource(ctx, selected.uri());
      }
      int vw = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
      int vh = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
      int rot = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
      if (rot == 90 || rot == 270) {
        int tmp = vw;
        vw = vh;
        vh = tmp;
      }
      if (vw > 0 && vh > 0) {
        fields.put("Dimensions", vw + " × " + vh);
      }
      String ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
      if (ms != null) {
        long durationMs = Long.parseLong(ms);
        if (durationMs > 0) {
          fields.put("Duration", DateUtils.formatElapsedTime(durationMs / 1000L));
        }
      }
      float fps =
          videoFormat != null && videoFormat.frameRate > 0f
              ? videoFormat.frameRate
              : parseFloat(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE));
      if (fps > 0f) {
        long rounded = Math.round(fps);
        fields.put(
            "Frame rate",
            Math.abs(fps - rounded) < 0.05f
                ? rounded + " fps"
                : String.format(Locale.US, "%.2f fps", fps));
      }
      if (videoFormat != null) {
        String codec = friendlyCodec(videoFormat.sampleMimeType);
        if (!codec.isEmpty()) fields.put("Video codec", codec);
        if (videoFormat.colorInfo != null && ColorInfo.isTransferHdr(videoFormat.colorInfo)) {
          String hdrName =
              videoFormat.colorInfo.colorTransfer == C.COLOR_TRANSFER_ST2084
                  ? "HDR (PQ / HDR10)"
                  : videoFormat.colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG
                      ? "HDR (HLG)"
                      : "HDR";
          fields.put("Dynamic range", hdrName);
        }
      }
      if (audioFormat != null) {
        StringBuilder audioDesc = new StringBuilder();
        String audioCodec = friendlyCodec(audioFormat.sampleMimeType);
        if (!audioCodec.isEmpty()) audioDesc.append(audioCodec);
        if (audioFormat.channelCount > 0) {
          if (audioDesc.length() > 0) audioDesc.append(" · ");
          audioDesc.append(
              audioFormat.channelCount == 1
                  ? "Mono"
                  : audioFormat.channelCount == 2 ? "Stereo" : audioFormat.channelCount + " ch");
        }
        if (audioFormat.sampleRate > 0) {
          if (audioDesc.length() > 0) audioDesc.append(" · ");
          audioDesc.append(String.format(Locale.US, "%.1f kHz", audioFormat.sampleRate / 1000f));
        }
        if (audioDesc.length() > 0) fields.put("Audio", audioDesc.toString());
      }
      int bitrate = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE));
      if (bitrate > 0) {
        fields.put(
            "Bitrate",
            bitrate >= 1_000_000
                ? String.format(Locale.US, "%.1f Mbps", bitrate / 1_000_000.0)
                : (bitrate / 1000) + " kbps");
      }
      String loc = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION);
      double[] latLong = ExifFormat.parseIso6709(loc);
      if (latLong != null) {
        gpsHolder[0] = latLong;
        fields.put("Location", String.format(Locale.US, "%.5f, %.5f", latLong[0], latLong[1]));
      }
    }
  }

  private static String friendlyCodec(String mime) {
    if (mime == null || mime.isEmpty()) return "";
    return switch (mime) {
      case "video/avc" -> "H.264 / AVC";
      case "video/hevc" -> "H.265 / HEVC";
      case "video/av01" -> "AV1";
      case "video/x-vnd.on2.vp9" -> "VP9";
      case "video/x-vnd.on2.vp8" -> "VP8";
      case "video/dolby-vision" -> "Dolby Vision";
      case "audio/mp4a-latm" -> "AAC";
      case "audio/opus" -> "Opus";
      case "audio/vorbis" -> "Vorbis";
      case "audio/flac" -> "FLAC";
      case "audio/raw" -> "PCM";
      default -> mime;
    };
  }

  private static String formatDimensions(int w, int h) {
    double mp = (w * (double) h) / 1_000_000.0;
    String mpStr =
        mp >= 1.0 ? String.format(Locale.US, "%.1f MP", mp) : String.format(Locale.US, "%.2f MP", mp);
    return w + " × " + h + " (" + mpStr + ")";
  }

  private static int parseInt(String raw) {
    if (raw == null || raw.isEmpty()) return 0;
    try {
      return Integer.parseInt(raw.trim());
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static float parseFloat(String raw) {
    if (raw == null || raw.isEmpty()) return 0f;
    try {
      return Float.parseFloat(raw.trim());
    } catch (NumberFormatException e) {
      return 0f;
    }
  }

  private static boolean isReadableSoftwareBitmap(Bitmap b) {
    return b != null
        && !b.isRecycled()
        && b.getConfig() != Bitmap.Config.HARDWARE
        && b.getWidth() > 0
        && b.getHeight() > 0;
  }

  private static int[][] computeHistogramForItem(
      Context ctx, Library.Item item, Bitmap displayBitmap, BooleanSupplier isCancelled) {
    if (isCancelled != null && isCancelled.getAsBoolean()) return null;
    if (isReadableSoftwareBitmap(displayBitmap)) {
      int[][] bins = computeHistogram(displayBitmap, isCancelled);
      if (bins != null) return bins;
      if (isCancelled != null && isCancelled.getAsBoolean()) return null;
      // Avoid re-decoding from disk when a still-valid software bitmap produced no visible pixels
      // (e.g., an all-transparent PNG). Fall through only if displayBitmap was recycled mid-scan.
      if (!displayBitmap.isRecycled()) return null;
    }
    if (isCancelled != null && isCancelled.getAsBoolean()) return null;
    Bitmap sample = decodeHistogramSample(ctx, item);
    if (sample == null) return null;
    try {
      if (isCancelled != null && isCancelled.getAsBoolean()) return null;
      return computeHistogram(sample, isCancelled);
    } finally {
      sample.recycle();
    }
  }

  private static Bitmap decodeHistogramSample(Context ctx, Library.Item item) {
    if (ctx == null || item == null || item.uri() == null) return null;
    try {
      Bitmap sample =
          ImageDecoder.decodeBitmap(
              Images.source(ctx, item),
              (decoder, info, src) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM);
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                Images.scale(decoder, info.getSize(), HISTOGRAM_SAMPLE_EDGE);
              });
      Images.stripGainmap(sample);
      return sample;
    } catch (Exception | OutOfMemoryError ignored) {
      return null;
    }
  }

  static int[][] computeHistogramFromPixels(int[] pixels) {
    if (pixels == null || pixels.length == 0) return null;
    int[][] bins = new int[4][HISTOGRAM_BINS];
    int counted = accumulateHistogramPixels(pixels, pixels.length, 1, bins);
    return counted > 0 ? bins : null;
  }

  static int accumulateHistogramPixels(int[] row, int width, int step, int[][] bins) {
    if (row == null || bins == null || bins.length < 4 || width <= 0 || step <= 0) return 0;
    int[] rBins = bins[0];
    int[] gBins = bins[1];
    int[] bBins = bins[2];
    int[] lBins = bins[3];
    int limit = Math.min(width, row.length);
    int shift = 8 - 6; // 256 -> 64 bins
    int counted = 0;
    for (int x = 0; x < limit; x += step) {
      int c = row[x];
      if ((c >>> 24) == 0) continue;
      int r = (c >> 16) & 0xff;
      int g = (c >> 8) & 0xff;
      int bl = c & 0xff;
      int lum = (54 * r + 183 * g + 19 * bl) >> 8;
      rBins[r >> shift]++;
      gBins[g >> shift]++;
      bBins[bl >> shift]++;
      lBins[lum >> shift]++;
      counted++;
    }
    return counted;
  }

  private static int[][] computeHistogram(Bitmap b, BooleanSupplier isCancelled) {
    if (!isReadableSoftwareBitmap(b)) return null;
    try {
      int w = b.getWidth(), h = b.getHeight();
      int step = Math.max(1, Math.max(w, h) / HISTOGRAM_SAMPLE_EDGE);
      int[][] bins = new int[4][HISTOGRAM_BINS];
      int[] row = new int[w];
      int counted = 0;
      for (int y = 0; y < h; y += step) {
        if (b.isRecycled() || (isCancelled != null && isCancelled.getAsBoolean())) return null;
        b.getPixels(row, 0, w, 0, y, w, 1);
        counted += accumulateHistogramPixels(row, w, step, bins);
      }
      return counted > 0 ? bins : null;
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  static String formatFileLocation(
      String dataPath, String relativePath, String volumeName, String folder, String name) {
    if (dataPath != null) {
      String trimmed = dataPath.trim();
      if (trimmed.startsWith("/")) return trimmed;
    }
    String fileName = name == null ? "" : name.trim();
    if (relativePath != null && !relativePath.trim().isEmpty()) {
      String rel = normalizeSlashes(relativePath.trim());
      String root =
          volumeName == null || volumeName.trim().isEmpty() || "external_primary".equals(volumeName.trim())
              ? "/storage/emulated/0/"
              : "/storage/" + volumeName.trim() + "/";
      return joinPath(root + rel, fileName);
    }
    if (folder != null && !folder.trim().isEmpty()) {
      String dir = normalizeSlashes(folder.trim());
      if (dir.equals("external_primary") || dir.startsWith("external_primary/")) {
        String sub = dir.equals("external_primary") ? "" : dir.substring("external_primary/".length());
        return joinPath("/storage/emulated/0/" + sub, fileName);
      }
      int slash = dir.indexOf('/');
      String first = slash >= 0 ? dir.substring(0, slash) : dir;
      if (!first.isEmpty() && first.indexOf('.') < 0 && !"Opened files".equals(first)) {
        return joinPath("/storage/" + dir, fileName);
      }
      if (first.contains(".") && slash >= 0) {
        String rest = dir.substring(slash + 1);
        if (!rest.isEmpty()) return joinPath(rest, fileName);
      }
      return joinPath(dir, fileName);
    }
    return fileName;
  }

  private static String normalizeSlashes(String raw) {
    String s = raw;
    while (s.startsWith("/")) s = s.substring(1);
    while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
    while (s.contains("//")) s = s.replace("//", "/");
    return s;
  }

  private static String joinPath(String dir, String name) {
    String d = dir;
    while (d.endsWith("/") && d.length() > 1) d = d.substring(0, d.length() - 1);
    if (name.isEmpty()) return d;
    if (d.isEmpty()) return name;
    return d.endsWith("/") ? d + name : d + "/" + name;
  }

  @SuppressWarnings("deprecation")
  private static String queryFileLocation(Context ctx, Library.Item item) {
    Uri uri = item.uri();
    if (uri == null) return formatFileLocation(null, null, null, item.folder(), item.name());
    if ("file".equals(uri.getScheme()) && uri.getPath() != null && !uri.getPath().isEmpty()) {
      return uri.getPath();
    }
    if ("content".equals(uri.getScheme())) {
      try (Cursor cur =
          ctx.getContentResolver()
              .query(
                  uri,
                  new String[] {
                    MediaStore.MediaColumns.DATA,
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    MediaStore.MediaColumns.VOLUME_NAME
                  },
                  null,
                  null,
                  null)) {
        if (cur != null && cur.moveToFirst()) {
          String data = cur.isNull(0) ? null : cur.getString(0);
          String rel = cur.isNull(1) ? null : cur.getString(1);
          String vol = cur.isNull(2) ? null : cur.getString(2);
          return formatFileLocation(data, rel, vol, item.folder(), item.name());
        }
      } catch (Exception ignored) {
      }
    }
    return formatFileLocation(null, null, null, item.folder(), item.name());
  }

  private static TextView field(MainActivity a, LinearLayout list, String key, String value) {
    TextView k = Ui.label(a, key, 12, a.color(R.color.muted));
    Ui.pad(k, 0, 14, 0, 3);
    list.addView(k);
    TextView v = Ui.label(a, value, 16, a.color(R.color.ink));
    v.setTextIsSelectable(true);
    list.addView(v);
    return v;
  }

  private static void addMapsButton(MainActivity a, LinearLayout list, double[] latLong) {
    var mapBtn =
        Ui.button(
            a,
            "Open in Maps",
            () -> {
              try {
                String uri =
                    String.format(
                        Locale.US,
                        "geo:%.6f,%.6f?q=%.6f,%.6f",
                        latLong[0],
                        latLong[1],
                        latLong[0],
                        latLong[1]);
                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(uri)));
              } catch (android.content.ActivityNotFoundException e) {
                a.toast("No maps app installed.");
              }
            });
    var btnParams = new LinearLayout.LayoutParams(-2, -2);
    btnParams.topMargin = a.dp(12);
    list.addView(mapBtn, btnParams);
  }

  private static final class HistogramView extends View {
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final int padH, padV, lumColor;
    private int[] r, g, b, lum;
    private int peak = 1;

    HistogramView(MainActivity a) {
      super(a);
      padH = a.dp(10);
      padV = a.dp(8);
      lumColor = (a.color(R.color.ink) & 0x00ffffff) | 0x44000000;
      fillPaint.setStyle(Paint.Style.FILL);
      strokePaint.setStyle(Paint.Style.STROKE);
      strokePaint.setStrokeWidth(Math.max(1f, a.dp(1.2f)));
      setContentDescription("Color histogram");
    }

    void setData(int[] r, int[] g, int[] b, int[] lum) {
      this.r = r;
      this.g = g;
      this.b = b;
      this.lum = lum;
      int max = 1;
      for (int i = 1; i < r.length - 1; i++) {
        max = Math.max(max, Math.max(Math.max(r[i], g[i]), Math.max(b[i], lum[i])));
      }
      // Allow clipped edge bins to dominate only when the interior is near-empty.
      int edgeMax =
          Math.max(
              Math.max(r[0], r[r.length - 1]),
              Math.max(Math.max(g[0], g[g.length - 1]), Math.max(b[0], b[b.length - 1])));
      peak = Math.max(max, edgeMax / 3);
      invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
      if (r == null || getWidth() <= padH * 2 || getHeight() <= padV * 2) return;
      drawChannel(canvas, lum, lumColor, 0);
      drawChannel(canvas, r, 0x4CE04B4B, 0xAAE04B4B);
      drawChannel(canvas, g, 0x4C46B362, 0xAA46B362);
      drawChannel(canvas, b, 0x4C4A88E8, 0xAA4A88E8);
    }

    private void drawChannel(Canvas canvas, int[] bins, int fill, int stroke) {
      float left = padH;
      float right = getWidth() - padH;
      float bottom = getHeight() - padV;
      float chartH = bottom - padV;
      float step = (right - left) / (bins.length - 1);
      path.rewind();
      path.moveTo(left, bottom);
      for (int i = 0; i < bins.length; i++) {
        float ratio = Math.min(1f, (float) bins[i] / peak);
        float x = left + i * step;
        float y = bottom - ratio * chartH;
        path.lineTo(x, y);
      }
      path.lineTo(right, bottom);
      path.close();
      fillPaint.setColor(fill);
      canvas.drawPath(path, fillPaint);
      if (stroke != 0) {
        strokePaint.setColor(stroke);
        canvas.drawPath(path, strokePaint);
      }
    }
  }
}
