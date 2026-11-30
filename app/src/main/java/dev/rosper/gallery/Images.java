package dev.rosper.gallery;

import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.MediaMetadataRetriever;
import android.os.*;
import android.util.*;
import java.io.*;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.json.*;

final class Images {
  private final Context ctx;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ThreadPoolExecutor pool =
      new ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
  private final ThreadPoolExecutor diskWriter =
      new ThreadPoolExecutor(
          1,
          1,
          5,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(8),
          task ->
              new Thread(
                  () -> {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_BACKGROUND);
                    task.run();
                  },
                  "rosper-tile-cache"),
          new ThreadPoolExecutor.DiscardPolicy());
  private final ArrayDeque<Library.Item> waiting = new ArrayDeque<>();
  private final Runnable warmNext = this::warmNext;
  private int warmEdge;
  private boolean warming, closed;
  private final LruCache<String, Bitmap> cache =
      new LruCache<>(Math.min(48 * 1024, (int) (Runtime.getRuntime().maxMemory() / 8192))) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
          return Math.max(1, b.getAllocationByteCount() / 1024);
        }
      };

  Images(Context c) {
    ctx = c.getApplicationContext();
    diskWriter.allowCoreThreadTimeOut(true);
  }

  void close() {
    closed = true;
    main.removeCallbacks(warmNext);
    waiting.clear();
    pool.shutdownNow();
    diskWriter.shutdown();
    cache.evictAll();
  }

  void cancel(Future<?> task) {
    if (task != null) {
      task.cancel(false);
      pool.remove((Runnable) task);
    }
  }

  private static String key(Library.Item item, int edge) {
    return item.uri() + "@" + item.modified() + ":" + item.size() + ":" + edge;
  }

  Bitmap cached(Library.Item item, int edge) {
    return cache.get(key(item, edge));
  }

  private File diskDirectory() {
    return new File(ctx.getCacheDir(), "jxl-tiles-v2");
  }

  private File diskFile(String key) {
    return new File(
        diskDirectory(),
        java.util.UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + ".webp");
  }

  private synchronized void saveTile(File path, Bitmap image) {
    File directory = path.getParentFile();
    if ((!directory.isDirectory() && !directory.mkdirs()) || path.isFile()) return;
    File temp = null;
    try {
      temp = File.createTempFile("tile", ".tmp", directory);
      try (FileOutputStream stream = new FileOutputStream(temp)) {
        if (!image.compress(Bitmap.CompressFormat.WEBP, 90, stream)) return;
      }
      if (!temp.renameTo(path)) return;
      if (++writes % 24 != 1) return;
      File[] entries = directory.listFiles((dir, name) -> name.endsWith(".webp"));
      if (entries == null) return;
      long bytes = 0;
      for (File file : entries) bytes += file.length();
      if (bytes > 64L * 1024 * 1024) {
        java.util.Arrays.sort(entries, java.util.Comparator.comparingLong(File::lastModified));
        for (File file : entries) {
          long size = file.length();
          if (file.delete()) bytes -= size;
          if (bytes <= 56L * 1024 * 1024) break;
        }
      }
    } catch (IOException ignored) {
    } finally {
      if (temp != null && temp.exists()) temp.delete();
    }
  }

  private int writes;

  void prefetchJxl(List<Library.Item> items, int edge) {
    if (closed) return;
    waiting.clear();
    waiting.addAll(items);
    warmEdge = edge;
    main.removeCallbacks(warmNext);
    if (!warming && !waiting.isEmpty()) main.postDelayed(warmNext, 350);
  }

  private void warmNext() {
    if (closed || waiting.isEmpty()) return;
    if (pool.getActiveCount() >= 2 || !pool.getQueue().isEmpty()) {
      main.postDelayed(warmNext, 350);
      return;
    }
    Library.Item candidate = waiting.removeFirst();
    if (cached(candidate, warmEdge) != null) {
      main.post(warmNext);
      return;
    }
    warming = true;
    thumbnail(
        candidate,
        warmEdge,
        result -> {
          warming = false;
          if (!closed && !waiting.isEmpty()) main.postDelayed(warmNext, 100);
        });
  }

  Future<?> thumbnail(Library.Item i, int edge, Consumer<Bitmap> done) {
    String key = key(i, edge);
    Bitmap cached = cache.get(key);
    if (cached != null) {
      done.accept(cached);
      return null;
    }
    return pool.submit(
        () -> {
          Bitmap b = cache.get(key);
          if (b != null) {
            Bitmap hit = b;
            main.post(() -> done.accept(hit));
            return;
          }
          File path = i.jxl() ? diskFile(key) : null;
          if (path != null && path.isFile()) {
            b = BitmapFactory.decodeFile(path.getPath());
            if (b != null) path.setLastModified(System.currentTimeMillis());
            else path.delete();
          }
          boolean fromDisk = b != null;
          if (b == null && i.jxl()) {
            try (Session s = new Session(ctx, i, edge, -2)) {
              b = s.thumbnail();
            } catch (Exception | OutOfMemoryError ex) {
              Log.w("Rosper", "JPEG XL thumbnail decode failed", ex);
            }
          }
          try {
            if (b == null)
              b = ctx.getContentResolver().loadThumbnail(i.uri(), new Size(edge, edge), null);
          } catch (Exception ignored) {
          }
          if (b != null
              && !fromDisk
              && !i.jxl()
              && !i.video()
              && Math.min(b.getWidth(), b.getHeight()) < edge * .85f) {
            try {
              b = tileBitmap(i, edge);
            } catch (Exception | OutOfMemoryError ignored) {
            }
          }
          if (b == null) {
            try {
              if (i.video()) {
                try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
                  r.setDataSource(ctx, i.uri());
                  b =
                      r.getScaledFrameAtTime(
                          -1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge);
                }
              } else {
                try {
                  b = tileBitmap(i, edge);
                } catch (Exception e) {
                  if (i.cameraRaw()) b = rawPreview(ctx, i);

                  if (b == null)
                    try (Session session = new Session(ctx, i, edge, 0)) {
                      b = session.render(0);
                    }
                }
              }
            } catch (Exception | OutOfMemoryError ignored) {
            }
          }
          if (b != null) {
            b.prepareToDraw();
            cache.put(key, b);
          }
          Bitmap result = b;
          main.post(() -> done.accept(result));
          if (path != null && !fromDisk && result != null)
            diskWriter.execute(() -> saveTile(path, result));
        });
  }

  private Bitmap tileBitmap(Library.Item i, int edge) throws IOException {
    return ImageDecoder.decodeBitmap(
        source(ctx, i),
        (dec, im, src) -> {
          Size size = im.getSize();
          int large = Math.max(size.getWidth(), size.getHeight()),
              small = Math.min(size.getWidth(), size.getHeight());
          scale(dec, size, (int) Math.min(4L * edge, ((long) edge * large + small - 1) / small));
        });
  }

  static Bitmap rawPreview(Context ctx, Library.Item item) throws IOException {
    try (InputStream in = ctx.getContentResolver().openInputStream(item.uri())) {
      if (in == null) return null;
      var exif = new androidx.exifinterface.media.ExifInterface(in);
      Bitmap b = exif.getThumbnailBitmap();
      if (b == null) return null;
      Matrix transform = new Matrix();
      if (exif.isFlipped()) transform.postScale(-1, 1);
      transform.postRotate(exif.getRotationDegrees());
      return transform.isIdentity()
          ? b
          : Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), transform, true);
    }
  }

  static Bitmap preview(Context ctx, Library.Item item, int edge) {
    try (Session preview = new Session(ctx, item, edge, -1)) {
      return preview.render(0);
    } catch (Exception | OutOfMemoryError ignored) {
      return null;
    }
  }

  static ImageDecoder.Source source(Context ctx, Library.Item i) {
    return ImageDecoder.createSource(ctx.getContentResolver(), i.uri());
  }

  static void scale(ImageDecoder decoder, Size s, int edge) {
    int longest = Math.max(s.getWidth(), s.getHeight());
    if (longest > edge)
      decoder.setTargetSize(
          Math.max(1, Math.round(s.getWidth() * (float) edge / longest)),
          Math.max(1, Math.round(s.getHeight() * (float) edge / longest)));
  }

  static void scaleForViewer(ImageDecoder decoder, Size size, int width, int height) {
    float fit = Math.min((float) width / size.getWidth(), (float) height / size.getHeight());
    int sourceEdge = Math.max(size.getWidth(), size.getHeight());
    float ratio = Math.min(fit * 1.35f, 4096f / sourceEdge);
    if (ratio <= .25f) {
      int sample = Integer.highestOneBit(Math.max(1, (int) (1f / ratio)));
      decoder.setTargetSampleSize(sample);
      return;
    }
    scale(decoder, size, Math.max(1, Math.round(sourceEdge * ratio)));
  }

  static final class Session implements AutoCloseable {
    final JSONObject info;
    private long handle;
    private final int w, h;
    private final Bitmap.Config config;
    private final ColorSpace color;
    int channel = -1;
    long delay;
    private Bitmap gainmapBitmap;

    Session(Context ctx, Library.Item i, int edge, int display) throws Exception {
      Native.configureJxlBudget(ctx);
      try (ParcelFileDescriptor fd = ctx.getContentResolver().openFileDescriptor(i.uri(), "r")) {
        if (fd == null) throw new IOException("Cannot open file");
        handle = Native.open(fd.detachFd(), i.name(), edge, display);
      }
      try {
        info = new JSONObject(Native.info(handle));
        w = info.getInt("output_width");
        h = info.getInt("output_height");
        String space = info.getString("space");
        boolean wide = info.getBoolean("half_float");
        color = ColorSpace.get(ColorSpace.Named.valueOf(space));
        config = wide ? Bitmap.Config.RGBA_F16 : Bitmap.Config.ARGB_8888;

      } catch (Exception | OutOfMemoryError failure) {
        close();
        throw failure;
      }
    }

    synchronized Bitmap thumbnail() throws IOException {
      int reduction = Math.min(info.optInt("width") / w, info.optInt("height") / h);
      if (reduction >= 4) {
        byte[] jpeg = Native.thumbnailJpeg(handle);
        if (jpeg != null) {
          BitmapFactory.Options options = new BitmapFactory.Options();
          options.inJustDecodeBounds = true;
          BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
          int width = options.outWidth, height = options.outHeight;
          long area = (long) height * w;
          if (width < w
              || height < h
              || width <= 0
              || height <= 0
              || Math.abs((long) width * h - area) > Math.max(w, area / 50)) return render(0);
          options.inJustDecodeBounds = false;
          options.inSampleSize =
              Integer.highestOneBit(Math.max(1, Math.min(width / w, height / h)));
          options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
          Bitmap sampled = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
          if (sampled != null) return Bitmap.createScaledBitmap(sampled, w, h, true);
        }
      }
      return render(0);
    }

    synchronized Bitmap detail(Rect area, int width, int height) throws IOException {
      Bitmap b = Bitmap.createBitmap(width, height, config, true, color);
      Native.region(handle, area.left, area.top, area.width(), area.height(), width, height, b);
      return b;
    }

    synchronized Bitmap render(int index) throws IOException {
      Bitmap b = Bitmap.createBitmap(w, h, config, true, color);
      delay = Native.frame(handle, index, channel, b);
      if (Build.VERSION.SDK_INT >= 34 && channel < 0 && !info.isNull("gainmap"))
        applyGainmap(b, info.optJSONObject("gainmap"));
      return b;
    }

    @androidx.annotation.RequiresApi(34)
    private void applyGainmap(Bitmap base, JSONObject config) throws IOException {
      if (gainmapBitmap == null) {
        Bitmap map =
            Bitmap.createBitmap(
                config.optInt("width"), config.optInt("height"), Bitmap.Config.ARGB_8888);
        Native.gainmap(handle, map);
        gainmapBitmap = map;
      }
      Gainmap map = new Gainmap(gainmapBitmap);
      float[] min = triple(config, "ratio_min"),
          max = triple(config, "ratio_max"),
          gamma = triple(config, "gamma");
      float[] sdr = triple(config, "epsilon_sdr"), hdr = triple(config, "epsilon_hdr");
      map.setRatioMin(min[0], min[1], min[2]);
      map.setRatioMax(max[0], max[1], max[2]);
      map.setGamma(gamma[0], gamma[1], gamma[2]);
      map.setEpsilonSdr(sdr[0], sdr[1], sdr[2]);
      map.setEpsilonHdr(hdr[0], hdr[1], hdr[2]);
      map.setDisplayRatioForFullHdr((float) config.optDouble("display_max"));
      map.setMinDisplayRatioForHdrTransition((float) config.optDouble("display_min"));
      base.setGainmap(map);
    }

    private static float[] triple(JSONObject config, String name) {
      JSONArray a = config.optJSONArray(name);
      return new float[] {(float) a.optDouble(0), (float) a.optDouble(1), (float) a.optDouble(2)};
    }

    synchronized void export(Context ctx, android.net.Uri uri) throws IOException {
      try (ParcelFileDescriptor fd = ctx.getContentResolver().openFileDescriptor(uri, "wt")) {
        if (fd == null) throw new IOException("Cannot open destination");
        Native.exportJpeg(handle, fd.detachFd());
      }
    }

    @Override
    public synchronized void close() {
      if (handle != 0) {
        Native.close(handle);
        handle = 0;
      }
    }
  }
}
