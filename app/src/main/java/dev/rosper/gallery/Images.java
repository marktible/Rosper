package dev.rosper.gallery;

import android.content.*;
import android.content.res.Configuration;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.util.*;
import androidx.exifinterface.media.ExifInterface;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.*;

final class Images {
  private static final int PRIORITY_PREFETCH = 0;
  private static final int PRIORITY_VISIBLE = 1;
  private static final int POOL_SIZE =
      Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 2));
  private static final long DISK_TOUCH_INTERVAL_MS = 60L * 60 * 1000;
  private static final int[] CACHE_BUCKETS = {192, 256, 384, 512, 768};
  static final int DETAIL_STRIP_HEIGHT = 2048;
  static final int PNG_STRIP_HEIGHT = DETAIL_STRIP_HEIGHT;
  private static final long DETAIL_STRIP_CACHE_MAX_BYTES = 128L * 1024 * 1024;
  private static final long VIEWER_DISK_CACHE_MAX_BYTES = 96L * 1024 * 1024;
  private static final Set<String> SLOW_FALLBACK_EXTS =
      Set.of(
          "avif", "av2", "av2f", "jp2", "j2k", "j2c", "jpc", "exr", "hdr", "tif", "tiff", "dds",
          "tga", "qoi", "ff", "farbfeld", "pnm", "ppm", "pgm", "pam", "pbm");

  private record CacheKey(Uri uri, long modified, long size, int edge) {
    String diskKey() {
      return uri + "@" + modified + ":" + size + ":" + edge;
    }
  }

  private record DiskEntry(File file, long modified, long size) {}

  static final class ViewerBitmapEntry {
    final Bitmap bitmap;
    final int sourceWidth, sourceHeight;
    final boolean hasGainmap;
    final JSONObject jxlInfo;
    final long size, modified;
    final int hdrMode;

    ViewerBitmapEntry(
        Bitmap bitmap,
        int sourceWidth,
        int sourceHeight,
        boolean hasGainmap,
        JSONObject jxlInfo,
        long size,
        long modified,
        int hdrMode) {
      this.bitmap = bitmap;
      this.sourceWidth = sourceWidth;
      this.sourceHeight = sourceHeight;
      this.hasGainmap = hasGainmap;
      this.jxlInfo = jxlInfo;
      this.size = size;
      this.modified = modified;
      this.hdrMode = hdrMode;
    }
  }

  private static final class DetailStripJob {
    final CountDownLatch finished = new CountDownLatch(1);
    volatile boolean failed;
  }

  private final Context ctx;
  private final File diskDir;
  private final File overviewDir;
  private final File pngStripDir;
  private final File detailStripDir;
  private final File viewerDiskDir;
  private final ConcurrentHashMap<String, File> knownViewerDiskFiles = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> viewerDiskLastTouched = new ConcurrentHashMap<>();
  private final ConcurrentLinkedQueue<Library.Item> pendingOverviewWarms =
      new ConcurrentLinkedQueue<>();
  private final Set<String> overviewWarmInFlight = ConcurrentHashMap.newKeySet();
  private volatile boolean diskIndexReady;
  private int viewerDiskWrites = 1;
  private final ConcurrentHashMap<String, DetailStripJob> detailStripJobs =
      new ConcurrentHashMap<>();
  private final Set<String> detailStripFailures = ConcurrentHashMap.newKeySet();
  private final AtomicInteger stripThreadId = new AtomicInteger();
  private final ThreadPoolExecutor detailStripExec =
      new ThreadPoolExecutor(
          2,
          2,
          15L,
          TimeUnit.SECONDS,
          new LinkedBlockingQueue<>(),
          task ->
              new Thread(
                  () -> {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_DEFAULT + 4);
                    task.run();
                  },
                  "rosper-detail-strips-" + stripThreadId.incrementAndGet()));
  private final ConcurrentHashMap<Uri, int[]> trueDims = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, int[]> knownTrueDims = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, File> knownOverviewFiles = new ConcurrentHashMap<>();
  private final LruCache<String, Bitmap> overviewCache =
      new LruCache<>(
          Math.min(
              20 * 1024,
              Math.max(12 * 1024, (int) (Runtime.getRuntime().maxMemory() / 16 / 1024)))) {
        @Override
        protected int sizeOf(String k, Bitmap b) {
          return Math.max(1, b.getAllocationByteCount() / 1024);
        }
      };
  private final LruCache<String, ViewerBitmapEntry> viewerCache =
      new LruCache<>(
          Math.min(
              36 * 1024,
              Math.max(12 * 1024, (int) (Runtime.getRuntime().maxMemory() / 10 / 1024)))) {
        @Override
        protected int sizeOf(String k, ViewerBitmapEntry entry) {
          return Math.max(1, entry.bitmap.getAllocationByteCount() / 1024);
        }
      };
  private final Handler main = new Handler(Looper.getMainLooper());
  private final AtomicInteger threadId = new AtomicInteger();
  private final AtomicLong sequence = new AtomicLong();
  private final ThreadPoolExecutor pool =
      new ThreadPoolExecutor(
          POOL_SIZE,
          POOL_SIZE,
          0L,
          TimeUnit.SECONDS,
          new PriorityBlockingQueue<>(),
          task ->
              new Thread(
                  () -> {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_DEFAULT + 4);
                    task.run();
                  },
                  "rosper-thumb-" + threadId.incrementAndGet()));
  private static final int JXL_POOL_SIZE = 1;
  private final Semaphore largeThumbGate = new Semaphore(1);
  private final ThreadPoolExecutor jxlPool =
      new ThreadPoolExecutor(
          JXL_POOL_SIZE,
          JXL_POOL_SIZE,
          0L,
          TimeUnit.SECONDS,
          new PriorityBlockingQueue<>(),
          task ->
              new Thread(
                  () -> {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_DEFAULT + 6);
                    task.run();
                  },
                  "rosper-jxl-" + threadId.incrementAndGet()));
  private final ConcurrentHashMap<CacheKey, DecodeJob> inFlight = new ConcurrentHashMap<>();
  private final ThreadPoolExecutor diskWriter =
      new ThreadPoolExecutor(
          1,
          1,
          5,
          TimeUnit.SECONDS,
          new LinkedBlockingQueue<>(),
          task ->
              new Thread(
                  () -> {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_BACKGROUND);
                    task.run();
                  },
                  "rosper-tile-cache"));
  private final AtomicInteger pendingDiskSaves = new AtomicInteger();
  private final Set<String> knownDiskTiles = ConcurrentHashMap.newKeySet();
  private final Object jxlRetryLock = new Object();
  private final ArrayDeque<Library.Item> waiting = new ArrayDeque<>();
  private final Runnable warmNext = this::warmNext;
  private Future<?> warmJob;
  private int warmEdge;
  private boolean warming;
  private volatile boolean closed;
  private final LruCache<CacheKey, Bitmap> cache =
      new LruCache<>(
          Math.min(
              32 * 1024, Math.max(8 * 1024, (int) (Runtime.getRuntime().maxMemory() / 12 / 1024)))) {
        @Override
        protected int sizeOf(CacheKey k, Bitmap b) {
          return Math.max(1, b.getAllocationByteCount() / 1024);
        }
      };
  private final ComponentCallbacks2 memoryCallbacks =
      new ComponentCallbacks2() {
        @Override
        public void onTrimMemory(int level) {
          if (level >= TRIM_MEMORY_BACKGROUND) {
            evictAllMemory();
          } else if (level >= TRIM_MEMORY_UI_HIDDEN) {
            trimForBackground();
          } else if (level >= TRIM_MEMORY_RUNNING_LOW) {
            cache.trimToSize(cache.maxSize() / 2);
            overviewCache.trimToSize(overviewCache.maxSize() / 2);
            viewerCache.trimToSize(viewerCache.maxSize() / 2);
            if (!closed) submitDiskTask(Native::tryPurgeMemory, false);
          }
        }

        @Override
        public void onConfigurationChanged(Configuration newConfig) {}

        @Override
        public void onLowMemory() {
          evictAllMemory();
        }
      };

  Images(Context c) {
    ctx = c.getApplicationContext();
    diskDir = new File(ctx.getCacheDir(), "jxl-tiles-v2");
    overviewDir = new File(ctx.getCacheDir(), "overviews");
    pngStripDir = new File(ctx.getCacheDir(), "png-strips");
    detailStripDir = new File(ctx.getCacheDir(), "detail-strips");
    viewerDiskDir = new File(ctx.getCacheDir(), "viewer-disk");
    diskWriter.allowCoreThreadTimeOut(true);
    detailStripExec.allowCoreThreadTimeOut(true);
    ctx.registerComponentCallbacks(memoryCallbacks);
    submitDiskTask(this::indexDiskCache, true);
  }

  private void indexDiskCache() {
    // Index overview metadata only (no eager RAM decode of hi-res extreme-aspect overviews).
    if (overviewDir.isDirectory()) {
      File[] files = overviewDir.listFiles();
      if (files != null) {
        for (File f : files) {
          if (!f.isFile()) continue;
          String name = f.getName();
          int us = name.lastIndexOf('_');
          if (us <= 0) continue;
          String tag = name.substring(0, us);
          if (name.endsWith(".webp")) {
            knownOverviewFiles.put(tag, f);
            int[] parsed = parseOverviewDims(name);
            if (parsed != null) knownTrueDims.put(tag, parsed);
          } else if (name.endsWith(".dims")) {
            int[] parsed = parseOverviewDims(name);
            if (parsed != null) knownTrueDims.putIfAbsent(tag, parsed);
          }
        }
      }
    }
    // Index and pre-warm the most recently viewed screen-sized images into RAM.
    if (viewerDiskDir.isDirectory()) {
      File[] vfiles = viewerDiskDir.listFiles();
      if (vfiles != null) {
        ArrayList<DiskEntry> recentViewed = new ArrayList<>();
        for (File f : vfiles) {
          if (!f.isFile()) continue;
          String name = f.getName();
          if (!name.endsWith(".webp")) continue;
          int us = name.indexOf('_');
          if (us > 0) {
            knownViewerDiskFiles.put(name.substring(0, us), f);
            recentViewed.add(new DiskEntry(f, f.lastModified(), f.length()));
          }
        }
        if (!recentViewed.isEmpty() && !closed) {
          recentViewed.sort(Comparator.comparingLong(DiskEntry::modified).reversed());
          final int maxPrewarm = Math.min(4, recentViewed.size());
          final int kbBudget = Math.min(12 * 1024, viewerCache.maxSize() / 3);
          final AtomicInteger usedKb = new AtomicInteger();
          for (int i = 0; i < maxPrewarm; i++) {
            File f = recentViewed.get(i).file;
            String name = f.getName();
            int us = name.indexOf('_');
            if (us <= 0) continue;
            String key = name.substring(0, us);
            int[] dims = parseViewerDiskDims(name);
            if (dims == null || viewerCache.get(key) != null) continue;
            boolean p3 = isViewerDiskP3(name);
            try {
              detailStripExec.execute(
                  () -> {
                    if (closed || usedKb.get() >= kbBudget || viewerCache.get(key) != null) return;
                    Bitmap decoded =
                        decodeHardwareWebp(
                            f.getPath(),
                            ColorSpace.get(p3 ? ColorSpace.Named.DISPLAY_P3 : ColorSpace.Named.SRGB));
                    if (decoded == null) return;
                    int kb = Math.max(1, decoded.getAllocationByteCount() / 1024);
                    while (true) {
                      int cur = usedKb.get();
                      if (cur + kb > kbBudget) {
                        decoded.recycle();
                        return;
                      }
                      if (usedKb.compareAndSet(cur, cur + kb)) break;
                    }
                    decoded.prepareToDraw();
                    viewerCache.put(
                        key, new ViewerBitmapEntry(decoded, dims[0], dims[1], false, null, -1L, -1L, -1));
                  });
            } catch (RejectedExecutionException ignored) {
              break;
            }
          }
        }
      }
    }
    if (diskDir.isDirectory()) {
      String[] names = diskDir.list();
      if (names != null) {
        for (String name : names) {
          if (name != null && name.endsWith(".webp")) knownDiskTiles.add(name);
        }
      }
    }
    diskIndexReady = true;
    Library.Item queued;
    while (!closed && (queued = pendingOverviewWarms.poll()) != null) {
      warmOverviewIfDiskCached(queued);
    }
  }

  void trimForBackground() {
    viewerCache.evictAll();
    overviewCache.evictAll();
    cache.trimToSize(Math.min(cache.maxSize() / 4, 8 * 1024));
    if (!closed) submitDiskTask(Native::tryPurgeMemory, false);
  }

  void evictAllMemory() {
    cache.evictAll();
    overviewCache.evictAll();
    viewerCache.evictAll();
    if (!closed) submitDiskTask(Native::tryPurgeMemory, false);
  }

  void close() {
    if (closed) return;
    closed = true;
    ctx.unregisterComponentCallbacks(memoryCallbacks);
    main.removeCallbacks(warmNext);
    waiting.clear();
    if (warmJob != null) {
      warmJob.cancel(false);
      warmJob = null;
    }
    warming = false;
    for (DecodeJob job : inFlight.values()) job.abortOnClose();
    inFlight.clear();
    pool.shutdownNow();
    jxlPool.shutdownNow();
    detailStripExec.shutdownNow();
    diskWriter.shutdown();
    cache.evictAll();
    overviewCache.evictAll();
    viewerCache.evictAll();
    Native.tryPurgeMemory();
  }

  private ThreadPoolExecutor executorFor(Library.Item item, CacheKey key) {
    if (!item.jxl()) return pool;
    // Dispatch disk-cached JXL tiles onto the fast pool so they never wait behind cold JXL decodes.
    if (knownDiskTiles.contains(diskFileName(key))
        || knownDiskTiles.contains(legacyDiskFileName(key))) {
      return pool;
    }
    return jxlPool;
  }

  long diskCacheSizeBytes() {
    if (!diskDir.isDirectory()) return 0L;
    File[] files = diskDir.listFiles();
    if (files == null) return 0L;
    long total = 0L;
    for (File file : files) {
      if (file.isFile()) total += file.length();
    }
    return total;
  }

  void clearDiskCache(Runnable done) {
    cache.evictAll();
    overviewCache.evictAll();
    viewerCache.evictAll();
    trueDims.clear();
    knownTrueDims.clear();
    if (closed) {
      if (done != null) done.run();
      return;
    }
    boolean queued =
        submitDiskTask(
            () -> {
              knownDiskTiles.clear();
              knownOverviewFiles.clear();
              knownViewerDiskFiles.clear();
              if (diskDir.isDirectory()) {
                File[] files = diskDir.listFiles();
                if (files != null) {
                  for (File file : files) file.delete();
                }
              }
              if (overviewDir.isDirectory()) {
                File[] files = overviewDir.listFiles();
                if (files != null) {
                  for (File file : files) file.delete();
                }
              }
              if (viewerDiskDir.isDirectory()) {
                File[] files = viewerDiskDir.listFiles();
                if (files != null) {
                  for (File file : files) file.delete();
                }
              }
              if (pngStripDir.isDirectory()) {
                deleteTree(pngStripDir);
              }
              if (detailStripDir.isDirectory()) {
                deleteTree(detailStripDir);
              }
              detailStripFailures.clear();
              if (done != null && !closed) main.post(done);
            },
            true);
    if (!queued && done != null) {
      if (closed) done.run();
      else main.post(done);
    }
  }

  /**
   * Queues work on the single disk thread. Non-essential tasks are skipped when too many are
   * pending; essential tasks always run. Returns false if the task was not queued.
   */
  private boolean submitDiskTask(Runnable task, boolean essential) {
    if (!essential && pendingDiskSaves.get() >= 128) return false;
    pendingDiskSaves.incrementAndGet();
    try {
      diskWriter.execute(
          () -> {
            try {
              task.run();
            } finally {
              pendingDiskSaves.decrementAndGet();
            }
          });
      return true;
    } catch (RejectedExecutionException ignored) {
      pendingDiskSaves.decrementAndGet();
      return false;
    }
  }

  void cancel(Future<?> task) {
    if (task != null) task.cancel(false);
  }

  void evict(Collection<Uri> uris, boolean purgeDisk) {
    if (uris == null || uris.isEmpty()) return;
    Set<Uri> targets = new HashSet<>(uris);
    List<CacheKey> removedKeys = new ArrayList<>();
    for (CacheKey k : cache.snapshot().keySet()) {
      if (targets.contains(k.uri())) {
        cache.remove(k);
        removedKeys.add(k);
      }
    }
    for (DecodeJob job : inFlight.values()) {
      if (targets.contains(job.key.uri())) {
        inFlight.remove(job.key, job);
        job.abortOnClose();
      }
    }
    Runnable pruneWaiting =
        () -> {
          waiting.removeIf(item -> targets.contains(item.uri()));
          if (warmJob instanceof RequestHandle rh && targets.contains(rh.job.key.uri())) {
            warmJob = null;
            warming = false;
            if (!closed && !waiting.isEmpty()) main.postDelayed(warmNext, 30);
          }
        };
    if (Looper.myLooper() == Looper.getMainLooper()) pruneWaiting.run();
    else if (!closed) main.post(pruneWaiting);
    if (purgeDisk && !closed) {
      submitDiskTask(() -> purgeDiskTiles(targets, removedKeys), true);
    }
  }

  static int cacheBucket(int edge) {
    for (int bucket : CACHE_BUCKETS) {
      if (edge <= bucket) return bucket;
    }
    return CACHE_BUCKETS[CACHE_BUCKETS.length - 1];
  }

  static boolean shouldDiskCache(Library.Item item) {
    return shouldDiskCache(item, item.uri() != null && !Library.isPhotoOrVideoUri(item.uri()));
  }

  static boolean shouldDiskCache(Library.Item item, boolean nonPhotoOrVideoUri) {
    if (item.jxl() || item.cameraRaw()) return true;
    if (!item.video() && item.size() >= 8L * 1024 * 1024) return true;
    String name = item.name();
    int dot = name.lastIndexOf('.');
    if (dot >= 0 && dot + 1 < name.length()) {
      String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
      if (SLOW_FALLBACK_EXTS.contains(ext)) return true;
    }
    return nonPhotoOrVideoUri;
  }

  static int tileAllocator(boolean softwareForDisk) {
    return softwareForDisk
        ? ImageDecoder.ALLOCATOR_SOFTWARE
        : ImageDecoder.ALLOCATOR_DEFAULT;
  }

  static boolean shouldPersistDiskTile(
      boolean hasDiskPath, boolean fromDisk, Bitmap.Config config) {
    return hasDiskPath && !fromDisk && config != Bitmap.Config.HARDWARE;
  }

  private static CacheKey key(Library.Item item, int edge) {
    return new CacheKey(item.uri(), item.modified(), item.size(), cacheBucket(edge));
  }

  Bitmap cached(Library.Item item, int edge) {
    int minBucket = cacheBucket(edge);
    Bitmap exact = cache.get(new CacheKey(item.uri(), item.modified(), item.size(), minBucket));
    if (exact != null) return exact;
    for (int bucket : CACHE_BUCKETS) {
      if (bucket <= minBucket) continue;
      Bitmap larger = cache.get(new CacheKey(item.uri(), item.modified(), item.size(), bucket));
      if (larger != null) return larger;
    }
    return null;
  }

  private static String uriTag(Uri uri) {
    return UUID.nameUUIDFromBytes(uri.toString().getBytes(StandardCharsets.UTF_8)).toString();
  }

  static int viewerEdge(int viewportW, int viewportH, int srcW, int srcH) {
    if (srcW > 0 && srcH > 0 && isExtremeAspect(srcW, srcH)) {
      return 4096;
    }
    int maxVp = Math.max(1080, Math.max(viewportW, viewportH));
    if (srcW > 0 && srcH > 0) {
      float fit =
          Math.min((float) Math.max(1, viewportW) / srcW, (float) Math.max(1, viewportH) / srcH);
      int srcLongest = Math.max(srcW, srcH);
      int fittedLongest = Math.round(srcLongest * fit * 1.25f);
      return Math.min(srcLongest, Math.min(4096, Math.max(2048, fittedLongest)));
    }
    return Math.min(2560, maxVp);
  }

  static int viewerJxlEdge(int viewportW, int viewportH, int srcW, int srcH) {
    return viewerEdge(viewportW, viewportH, srcW, srcH);
  }

  static boolean shouldUsePngStripCache(String mime, String name, int sw, int sh) {
    if (sw <= 0 || sh <= 0) return false;
    boolean isPng =
        "image/png".equalsIgnoreCase(mime)
            || (name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".png"));
    return isPng && (isExtremeAspect(sw, sh) || (long) sw * sh >= 12_000_000L);
  }

  static boolean shouldUseJxlStripCache(boolean isJxl, int sw, int sh) {
    return isJxl && isExtremeAspect(sw, sh);
  }

  static boolean shouldUseAndroidStripCache(String mime, String name, int sw, int sh) {
    if (sw <= 0 || sh <= 0) return false;
    String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
    if ("image/gif".equalsIgnoreCase(mime) || lower.endsWith(".gif")) return false;
    if (isExtremeAspect(sw, sh) && Math.max(sw, sh) > 4096) return true;
    boolean isAvif = AvifDecoder.isAvifOrAv2Name(mime, name);
    return isAvif && (long) sw * sh >= 12_000_000L;
  }

  static boolean shouldDiskCacheViewer(Library.Item item) {
    if (item == null || item.video()) return false;
    String mime = item.mime();
    if ("image/gif".equalsIgnoreCase(mime)) return false;
    String name = item.name();
    return name == null || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".gif");
  }

  private static String viewerDiskKey(Library.Item item, int hdrMode) {
    String raw =
        item.uri() + "@" + item.modified() + ":" + item.size() + ":" + hdrMode;
    return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
  }

  static int[] parseViewerDiskDims(String fileName) {
    if (fileName == null || !fileName.endsWith(".webp")) return null;
    int first = fileName.indexOf('_');
    int last = fileName.lastIndexOf('_');
    if (first <= 0 || last <= first + 3) return null;
    int x = fileName.indexOf('x', first + 1);
    if (x <= first + 1 || x >= last - 1) return null;
    try {
      int w = Integer.parseInt(fileName.substring(first + 1, x));
      int h = Integer.parseInt(fileName.substring(x + 1, last));
      return w > 0 && h > 0 ? new int[] {w, h} : null;
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  static boolean isViewerDiskP3(String fileName) {
    return fileName != null && fileName.endsWith("_P3.webp");
  }

  private static Bitmap decodeHardwareWebp(String path, ColorSpace preferredColorSpace) {
    BitmapFactory.Options opts = new BitmapFactory.Options();
    opts.inPreferredConfig = Bitmap.Config.HARDWARE;
    opts.inMutable = false;
    if (preferredColorSpace != null) opts.inPreferredColorSpace = preferredColorSpace;
    Bitmap decoded = BitmapFactory.decodeFile(path, opts);
    if (decoded != null) return decoded;
    opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
    return BitmapFactory.decodeFile(path, opts);
  }

  Bitmap readViewerDiskCache(Library.Item item, int hdrMode, int[] outDims) {
    if (closed || !shouldDiskCacheViewer(item)) return null;
    String key = viewerDiskKey(item, hdrMode);
    File f = knownViewerDiskFiles.get(key);
    if (f == null || !f.isFile()) return null;
    int[] dims = parseViewerDiskDims(f.getName());
    if (dims == null) return null;
    Bitmap decoded =
        decodeHardwareWebp(
            f.getPath(),
            ColorSpace.get(
                isViewerDiskP3(f.getName()) ? ColorSpace.Named.DISPLAY_P3 : ColorSpace.Named.SRGB));
    if (decoded == null) {
      knownViewerDiskFiles.remove(key, f);
      f.delete();
      return null;
    }
    if (outDims != null && outDims.length >= 2) {
      outDims[0] = dims[0];
      outDims[1] = dims[1];
    }
    decoded.prepareToDraw();
    long now = System.currentTimeMillis();
    Long last = viewerDiskLastTouched.get(key);
    if ((last == null || now - last > 5_000L) && pendingDiskSaves.get() < 16) {
      viewerDiskLastTouched.put(key, now);
      submitDiskTask(
          () -> {
            if (f.isFile()) f.setLastModified(now);
          },
          false);
    }
    return decoded;
  }

  void touchViewerDiskCache(Library.Item item, int hdrMode) {
    if (closed || !shouldDiskCacheViewer(item)) return;
    String key = viewerDiskKey(item, hdrMode);
    File f = knownViewerDiskFiles.get(key);
    if (f == null) return;
    long now = System.currentTimeMillis();
    Long last = viewerDiskLastTouched.get(key);
    if ((last == null || now - last > 5_000L) && pendingDiskSaves.get() < 16) {
      viewerDiskLastTouched.put(key, now);
      submitDiskTask(
          () -> {
            if (f.isFile()) f.setLastModified(now);
          },
          false);
    }
  }

  void saveViewerDiskCache(
      Library.Item item, int hdrMode, Bitmap bitmap, int srcW, int srcH) {
    if (closed
        || !shouldDiskCacheViewer(item)
        || isExtremeAspect(srcW, srcH)
        || srcW <= 0
        || srcH <= 0
        || bitmap == null
        || bitmap.isRecycled()
        || bitmap.getConfig() != Bitmap.Config.ARGB_8888
        || (Build.VERSION.SDK_INT >= 34 && bitmap.hasGainmap())) {
      return;
    }
    String key = viewerDiskKey(item, hdrMode);
    boolean p3 =
        bitmap.getColorSpace() != null
            && bitmap.getColorSpace().equals(ColorSpace.get(ColorSpace.Named.DISPLAY_P3));
    File target =
        new File(viewerDiskDir, key + "_" + srcW + "x" + srcH + "_" + (p3 ? "P3" : "SRGB") + ".webp");
    File existing = knownViewerDiskFiles.get(key);
    if (existing != null && existing.equals(target)) return;
    submitDiskTask(
        () -> {
          if (closed || bitmap.isRecycled()) return;
          if (!viewerDiskDir.isDirectory() && !viewerDiskDir.mkdirs()) return;
          if (target.isFile()) {
            knownViewerDiskFiles.put(key, target);
            return;
          }
          File temp = null;
          try {
            temp = File.createTempFile("viewer", ".tmp", viewerDiskDir);
            try (FileOutputStream out = new FileOutputStream(temp)) {
              if (!bitmap.compress(webpFormat(), 88, out)) return;
            }
            if (!temp.renameTo(target)) return;
            File prev = knownViewerDiskFiles.put(key, target);
            if (prev != null && !prev.equals(target)) prev.delete();
            if (++viewerDiskWrites % 12 != 0) return;
            File[] files = viewerDiskDir.listFiles((dir, name) -> name.endsWith(".webp"));
            if (files == null) return;
            long bytes = 0L;
            long[] sizes = new long[files.length];
            for (int i = 0; i < files.length; i++) {
              long len = files[i].length();
              sizes[i] = len;
              bytes += len;
            }
            if (bytes > VIEWER_DISK_CACHE_MAX_BYTES) {
              DiskEntry[] entries = new DiskEntry[files.length];
              for (int i = 0; i < files.length; i++) {
                entries[i] = new DiskEntry(files[i], files[i].lastModified(), sizes[i]);
              }
              Arrays.sort(entries, Comparator.comparingLong(DiskEntry::modified));
              for (DiskEntry e : entries) {
                if (e.file.delete()) {
                  String name = e.file.getName();
                  int us = name.indexOf('_');
                  if (us > 0) knownViewerDiskFiles.remove(name.substring(0, us), e.file);
                  bytes -= e.size;
                }
                if (bytes <= VIEWER_DISK_CACHE_MAX_BYTES * 3 / 4) break;
              }
            }
          } catch (IOException ignored) {
          } finally {
            if (temp != null && temp.exists()) temp.delete();
          }
        },
        false);
  }

  static boolean shouldUseDetailStripCache(Library.Item item, int sw, int sh) {
    if (item == null || item.video()) return false;
    return shouldUsePngStripCache(item.mime(), item.name(), sw, sh)
        || shouldUseJxlStripCache(item.jxl(), sw, sh)
        || (!item.jxl() && shouldUseAndroidStripCache(item.mime(), item.name(), sw, sh));
  }

  ViewerBitmapEntry viewerCacheGet(Library.Item item, int hdrMode) {
    if (item == null || closed) return null;
    ViewerBitmapEntry entry = viewerCache.get(viewerDiskKey(item, hdrMode));
    if (entry == null || entry.bitmap == null || entry.bitmap.isRecycled()) {
      return null;
    }
    return entry;
  }

  void viewerCachePut(
      Library.Item item,
      int hdrMode,
      Bitmap bitmap,
      int srcW,
      int srcH,
      boolean hasGainmap,
      JSONObject jxlInfo) {
    if (item == null || bitmap == null || bitmap.isRecycled() || closed) return;
    int kb = Math.max(1, bitmap.getAllocationByteCount() / 1024);
    if (kb > viewerCache.maxSize() / 2) return;
    viewerCache.put(
        viewerDiskKey(item, hdrMode),
        new ViewerBitmapEntry(
            bitmap, srcW, srcH, hasGainmap, jxlInfo, item.size(), item.modified(), hdrMode));
  }

  Bitmap readDiskTileSync(Library.Item item, int edge) {
    if (item == null || closed || !shouldDiskCache(item)) return null;
    CacheKey key = new CacheKey(item.uri(), item.modified(), item.size(), cacheBucket(edge));
    File primary = diskFile(key);
    File existing = null;
    if (knownDiskTiles.contains(primary.getName()) && primary.isFile()) {
      existing = primary;
    } else if (item.jxl()) {
      File legacy = legacyDiskFile(key);
      if (knownDiskTiles.contains(legacy.getName()) && legacy.isFile()) {
        existing = legacy;
      } else if (primary.isFile()) {
        existing = primary;
      } else if (legacy.isFile()) {
        existing = legacy;
      }
    } else if (primary.isFile()) {
      existing = primary;
    }
    if (existing == null) return null;
    Bitmap b = BitmapFactory.decodeFile(existing.getPath());
    if (b != null && isBlurryExtremeAspectTile(b.getWidth(), b.getHeight(), edge)) {
      b.recycle();
      return null;
    }
    return b;
  }

  private String detailStripKey(Library.Item item) {
    String raw =
        item.uri() + "@" + item.modified() + ":" + item.size() + ":" + DETAIL_STRIP_HEIGHT;
    return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
  }

  boolean hasDetailStrips(Library.Item item) {
    if (item == null || closed) return false;
    return new File(new File(detailStripDir, detailStripKey(item)), "meta.txt").isFile();
  }

  boolean detailStripsAvailable(Library.Item item) {
    if (item == null || closed) return false;
    String key = detailStripKey(item);
    if (new File(new File(detailStripDir, key), "meta.txt").isFile()) return true;
    DetailStripJob job = detailStripJobs.get(key);
    return job != null && !job.failed;
  }

  private static void deleteTree(File dir) {
    File[] children = dir.listFiles();
    if (children != null) {
      for (File c : children) {
        if (c.isDirectory()) deleteTree(c);
        else c.delete();
      }
    }
    dir.delete();
  }

  private static long dirSize(File dir) {
    long total = 0L;
    File[] children = dir.listFiles();
    if (children == null) return 0L;
    for (File c : children) {
      total += c.isDirectory() ? dirSize(c) : c.length();
    }
    return total;
  }

  private void pruneDetailStripCache() {
    File[] dirs = detailStripDir.listFiles(File::isDirectory);
    if (dirs == null || dirs.length <= 1) return;
    long total = 0L;
    DiskEntry[] entries = new DiskEntry[dirs.length];
    for (int i = 0; i < dirs.length; i++) {
      long sz = dirSize(dirs[i]);
      total += sz;
      entries[i] = new DiskEntry(dirs[i], dirs[i].lastModified(), sz);
    }
    if (total <= DETAIL_STRIP_CACHE_MAX_BYTES) return;
    Arrays.sort(entries, Comparator.comparingLong(DiskEntry::modified));
    for (DiskEntry e : entries) {
      if (detailStripJobs.containsKey(e.file.getName())) continue;
      deleteTree(e.file);
      total -= e.size;
      if (total <= DETAIL_STRIP_CACHE_MAX_BYTES * 3 / 4) break;
    }
  }

  void warmPngStrips(Library.Item item, int sw, int sh) {
    warmDetailStrips(item, sw, sh, null);
  }

  void warmDetailStrips(Library.Item item, int sw, int sh) {
    warmDetailStrips(item, sw, sh, null);
  }

  void warmDetailStrips(Library.Item item, int sw, int sh, Session activeSession) {
    if (closed || item == null || !shouldUseDetailStripCache(item, sw, sh)) return;
    String key = detailStripKey(item);
    if (detailStripFailures.contains(key)) return;
    File dir = new File(detailStripDir, key);
    if (new File(dir, "meta.txt").isFile()) {
      long now = System.currentTimeMillis();
      if (now - dir.lastModified() > DISK_TOUCH_INTERVAL_MS) dir.setLastModified(now);
      return;
    }
    DetailStripJob job = new DetailStripJob();
    if (detailStripJobs.putIfAbsent(key, job) != null) return;
    boolean isJxl = item.jxl();
    boolean isPng = !isJxl && shouldUsePngStripCache(item.mime(), item.name(), sw, sh);
    boolean perfLog = Log.isLoggable("RosperPerf", Log.DEBUG);
    try {
      detailStripExec.execute(
          () -> {
            long t0 = perfLog ? SystemClock.elapsedRealtime() : 0L;
            String via = isJxl ? "jxl" : isPng ? "png" : "android";
            try {
              if (closed) {
                job.failed = true;
                return;
              }
              if (new File(dir, "meta.txt").isFile()) return;
              if (!detailStripDir.isDirectory() && !detailStripDir.mkdirs()) {
                job.failed = true;
                detailStripFailures.add(key);
                return;
              }
              if (isJxl) {
                Native.configureJxlBudget(ctx);
                if (activeSession != null
                    && activeSession.tryBuildStripsFromCache(dir, DETAIL_STRIP_HEIGHT)) {
                  via = "cache";
                  dir.setLastModified(System.currentTimeMillis());
                  pruneDetailStripCache();
                  if (perfLog) {
                    Log.d(
                        "RosperPerf",
                        "strips_built item="
                            + item.name()
                            + " ms="
                            + (SystemClock.elapsedRealtime() - t0)
                            + " via="
                            + via);
                  }
                  return;
                }
              }
              if (!isJxl && !isPng) {
                if (!buildAndroidStrips(item, sw, sh, dir)) {
                  job.failed = true;
                  detailStripFailures.add(key);
                  return;
                }
                dir.setLastModified(System.currentTimeMillis());
                pruneDetailStripCache();
                if (perfLog) {
                  Log.d(
                      "RosperPerf",
                      "strips_built item="
                          + item.name()
                          + " ms="
                          + (SystemClock.elapsedRealtime() - t0)
                          + " via="
                          + via);
                }
                return;
              }
              try (ParcelFileDescriptor pfd =
                  ctx.getContentResolver().openFileDescriptor(item.uri(), "r")) {
                if (pfd == null) {
                  job.failed = true;
                  detailStripFailures.add(key);
                  return;
                }
                if (isJxl) {
                  Native.buildJxlStrips(pfd.detachFd(), dir.getAbsolutePath(), DETAIL_STRIP_HEIGHT);
                } else {
                  Native.buildPngStrips(pfd.detachFd(), dir.getAbsolutePath(), DETAIL_STRIP_HEIGHT);
                }
                dir.setLastModified(System.currentTimeMillis());
                pruneDetailStripCache();
                if (perfLog) {
                  Log.d(
                      "RosperPerf",
                      "strips_built item="
                          + item.name()
                          + " ms="
                          + (SystemClock.elapsedRealtime() - t0)
                          + " via="
                          + via);
                }
              }
            } catch (Exception | OutOfMemoryError ex) {
              job.failed = true;
              detailStripFailures.add(key);
              Log.w("Rosper", via + " strip cache build failed", ex);
            } finally {
              job.finished.countDown();
              detailStripJobs.remove(key, job);
            }
          });
    } catch (RejectedExecutionException ignored) {
      job.failed = true;
      job.finished.countDown();
      detailStripJobs.remove(key, job);
    }
  }

  private static boolean isBitmapOpaque(Bitmap b) {
    if (!b.hasAlpha()) return true;
    int w = b.getWidth(), h = b.getHeight();
    int[] row = new int[w];
    for (int y = 0; y < h; y++) {
      b.getPixels(row, 0, w, 0, y, w, 1);
      for (int x = 0; x < w; x++) {
        if ((row[x] >>> 24) != 255) return false;
      }
    }
    return true;
  }

  private static boolean writeAndroidStrip(File outDir, int idx, Bitmap strip) throws IOException {
    if (strip == null || strip.isRecycled()) return false;
    int w = strip.getWidth(), h = strip.getHeight();
    if (w <= 0 || h <= 0) return false;
    File tmp = new File(outDir, "s" + idx + ".tmp");
    try {
      if (isBitmapOpaque(strip)) {
        File dst = new File(outDir, "s" + idx + ".jpg");
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 64 * 1024)) {
          if (!strip.compress(Bitmap.CompressFormat.JPEG, 90, out)) return false;
        }
        return tmp.renameTo(dst);
      }
      Bitmap argb =
          strip.getConfig() == Bitmap.Config.ARGB_8888
              ? strip
              : strip.copy(Bitmap.Config.ARGB_8888, false);
      if (argb == null) return false;
      try {
        File dst = new File(outDir, "s" + idx + ".r8");
        int byteCount = w * h * 4;
        ByteBuffer buf = ByteBuffer.allocate(byteCount);
        argb.copyPixelsToBuffer(buf);
        byte[] hdr = new byte[8];
        ByteBuffer.wrap(hdr).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(w).putInt(h);
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 64 * 1024)) {
          out.write(hdr);
          out.write(buf.array(), 0, byteCount);
        }
        return tmp.renameTo(dst);
      } finally {
        if (argb != strip && !argb.isRecycled()) argb.recycle();
      }
    } finally {
      if (tmp.exists()) tmp.delete();
    }
  }

  private static boolean writeStripMeta(File outDir, int w, int h, int stripH, int count)
      throws IOException {
    File tmp = new File(outDir, "meta.tmp");
    File dst = new File(outDir, "meta.txt");
    try (OutputStream out = new FileOutputStream(tmp)) {
      String text = w + " " + h + " " + stripH + " " + count + "\n";
      out.write(text.getBytes(StandardCharsets.UTF_8));
    }
    boolean ok = tmp.renameTo(dst);
    if (!ok && tmp.exists()) tmp.delete();
    return ok;
  }

  @SuppressWarnings("deprecation")
  private boolean buildAndroidStrips(Library.Item item, int sw, int sh, File outDir) {
    if (closed || sw <= 0 || sh <= 0) return false;
    if (!outDir.isDirectory() && !outDir.mkdirs()) return false;
    int orientation = ExifInterface.ORIENTATION_NORMAL;
    try (InputStream in = ctx.getContentResolver().openInputStream(item.uri())) {
      if (in != null) {
        orientation =
            new ExifInterface(in)
                .getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
      }
    } catch (IOException | RuntimeException ignored) {
    }
    BitmapRegionDecoder brd = null;
    try {
      if (Build.VERSION.SDK_INT >= 31) {
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(item.uri(), "r")) {
          if (pfd != null) brd = BitmapRegionDecoder.newInstance(pfd);
        }
      } else {
        try (InputStream in = ctx.getContentResolver().openInputStream(item.uri())) {
          if (in != null) brd = BitmapRegionDecoder.newInstance(in, false);
        }
      }
      if (brd != null) {
        int rawW = brd.getWidth(), rawH = brd.getHeight();
        boolean swapped = orientation >= 5 && orientation <= 8;
        int dispW = swapped ? rawH : rawW;
        int dispH = swapped ? rawW : rawH;
        if (dispW == sw && dispH == sh) {
          BitmapFactory.Options opts = new BitmapFactory.Options();
          opts.inSampleSize = 1;
          opts.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
          int idx = 0;
          for (int y = 0; y < sh; y += DETAIL_STRIP_HEIGHT, idx++) {
            if (closed) return false;
            int stripH = Math.min(DETAIL_STRIP_HEIGHT, sh - y);
            Rect rawArea =
                mapOrientedRectToRaw(new Rect(0, y, sw, y + stripH), rawW, rawH, orientation);
            if (rawArea.isEmpty()) return false;
            Bitmap raw = brd.decodeRegion(rawArea, opts);
            if (raw == null) return false;
            Bitmap oriented = orientation > 1 ? applyExifOrientation(raw, orientation) : raw;
            try {
              stripGainmap(oriented);
              if (!writeAndroidStrip(outDir, idx, oriented)) return false;
            } finally {
              if (oriented != null && !oriented.isRecycled()) oriented.recycle();
            }
          }
          return writeStripMeta(outDir, sw, sh, DETAIL_STRIP_HEIGHT, idx);
        }
      }
    } catch (Exception | OutOfMemoryError ignored) {
    } finally {
      if (brd != null) brd.recycle();
    }
    if (closed || (long) sw * sh > 36_000_000L) return false;
    Bitmap full = null;
    try {
      try {
        full =
            ImageDecoder.decodeBitmap(
                source(ctx, item),
                (dec, im, src) -> {
                  dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                  dec.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                  dec.setTargetSize(sw, sh);
                });
      } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
        full = null;
      }
      if (full == null && AvifDecoder.isHeifFamily(item.mime(), item.name())) {
        full = AvifDecoder.decodeFullSoftware(ctx, item, Math.max(sw, sh), null);
      }
      if (full == null || full.getWidth() != sw || full.getHeight() != sh) return false;
      stripGainmap(full);
      int idx = 0;
      for (int y = 0; y < sh; y += DETAIL_STRIP_HEIGHT, idx++) {
        if (closed) return false;
        int stripH = Math.min(DETAIL_STRIP_HEIGHT, sh - y);
        Bitmap slice = Bitmap.createBitmap(full, 0, y, sw, stripH);
        try {
          if (!writeAndroidStrip(outDir, idx, slice)) return false;
        } finally {
          if (slice != full && !slice.isRecycled()) slice.recycle();
        }
      }
      return writeStripMeta(outDir, sw, sh, DETAIL_STRIP_HEIGHT, idx);
    } catch (Exception | OutOfMemoryError ignored) {
      return false;
    } finally {
      if (full != null && !full.isRecycled()) full.recycle();
    }
  }

  private static File findStripFile(File dir, int index) {
    File jpg = new File(dir, "s" + index + ".jpg");
    if (jpg.isFile()) return jpg;
    File r8 = new File(dir, "s" + index + ".r8");
    if (r8.isFile()) return r8;
    return null;
  }

  private static Bitmap decodeR8Strip(File r8File) throws IOException {
    try (DataInputStream in =
        new DataInputStream(new BufferedInputStream(new FileInputStream(r8File), 64 * 1024))) {
      byte[] hdr = new byte[8];
      in.readFully(hdr);
      ByteBuffer hb = ByteBuffer.wrap(hdr).order(java.nio.ByteOrder.LITTLE_ENDIAN);
      int w = hb.getInt();
      int h = hb.getInt();
      if (w <= 0 || h <= 0) return null;
      byte[] data = new byte[w * h * 4];
      in.readFully(data);
      Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
      b.copyPixelsFromBuffer(ByteBuffer.wrap(data));
      return b;
    }
  }

  Bitmap decodePngStripRegion(
      Library.Item item,
      Rect area,
      int sample,
      int sw,
      int sh,
      BooleanSupplier cancelled) {
    return decodeDetailStripRegion(item, area, sample, sw, sh, true, cancelled);
  }

  @SuppressWarnings("deprecation")
  Bitmap decodeDetailStripRegion(
      Library.Item item,
      Rect area,
      int sample,
      int sw,
      int sh,
      boolean waitForBuild,
      BooleanSupplier cancelled) {
    if (closed
        || item == null
        || area == null
        || area.isEmpty()
        || !shouldUseDetailStripCache(item, sw, sh)) {
      return null;
    }
    int left = Math.max(0, Math.min(sw - 1, area.left));
    int top = Math.max(0, Math.min(sh - 1, area.top));
    int right = Math.max(left + 1, Math.min(sw, area.right));
    int bottom = Math.max(top + 1, Math.min(sh, area.bottom));
    int safeSample = Math.max(1, Integer.highestOneBit(Math.max(1, sample)));
    String key = detailStripKey(item);
    File dir = new File(detailStripDir, key);
    if (waitForBuild) warmDetailStrips(item, sw, sh);

    int s0 = top / DETAIL_STRIP_HEIGHT;
    int s1 = (bottom - 1) / DETAIL_STRIP_HEIGHT;
    long deadline = waitForBuild ? SystemClock.uptimeMillis() + 4000L : 0L;
    File[] stripFiles = new File[s1 - s0 + 1];
    for (int i = s0; i <= s1; i++) {
      File f = findStripFile(dir, i);
      while (f == null) {
        if (!waitForBuild || closed || (cancelled != null && cancelled.getAsBoolean())) {
          return null;
        }
        DetailStripJob job = detailStripJobs.get(key);
        if (job == null || job.failed || SystemClock.uptimeMillis() >= deadline) {
          f = findStripFile(dir, i);
          break;
        }
        try {
          Thread.sleep(15L);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return null;
        }
        f = findStripFile(dir, i);
      }
      if (f == null) return null;
      stripFiles[i - s0] = f;
    }

    try {
      if (stripFiles.length == 1) {
        File sf = stripFiles[0];
        int stripTop = s0 * DETAIL_STRIP_HEIGHT;
        int relTop = top - stripTop;
        int relBottom = bottom - stripTop;
        if (sf.getName().endsWith(".jpg")) {
          if (left == 0 && right == sw) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = safeSample;
            Bitmap full = BitmapFactory.decodeFile(sf.getPath(), opts);
            if (full == null) return null;
            int expectedH = Math.min(DETAIL_STRIP_HEIGHT, sh - stripTop);
            if (relTop == 0 && relBottom >= expectedH) {
              return full;
            }
            int ct = Math.max(0, Math.min(full.getHeight() - 1, Math.round(relTop / (float) safeSample)));
            int cb = Math.min(full.getHeight(), Math.max(ct + 1, Math.round(relBottom / (float) safeSample)));
            if (ct == 0 && cb == full.getHeight()) return full;
            Bitmap cropped = Bitmap.createBitmap(full, 0, ct, full.getWidth(), cb - ct);
            if (cropped != full) full.recycle();
            return cropped;
          }
          BitmapRegionDecoder brd =
              Build.VERSION.SDK_INT >= 31
                  ? BitmapRegionDecoder.newInstance(sf.getPath())
                  : BitmapRegionDecoder.newInstance(sf.getPath(), false);
          try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = safeSample;
            return brd.decodeRegion(
                new Rect(
                    left,
                    Math.max(0, relTop),
                    Math.min(brd.getWidth(), right),
                    Math.min(brd.getHeight(), relBottom)),
                opts);
          } finally {
            brd.recycle();
          }
        }
        Bitmap full = decodeR8Strip(sf);
        if (full == null) return null;
        int cw = Math.max(1, Math.min(full.getWidth() - left, right - left));
        int ch = Math.max(1, Math.min(full.getHeight() - relTop, relBottom - relTop));
        if (left == 0 && relTop == 0 && cw == full.getWidth() && ch == full.getHeight()) {
          return full;
        }
        Bitmap cropped = Bitmap.createBitmap(full, left, relTop, cw, ch);
        if (cropped != full) full.recycle();
        return cropped;
      }

      int outW = Math.max(1, Math.round((right - left) / (float) safeSample));
      int outH = Math.max(1, Math.round((bottom - top) / (float) safeSample));
      Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
      Canvas canvas = new Canvas(out);
      Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
      Rect srcRect = new Rect();
      Rect dstRect = new Rect();
      for (int i = s0; i <= s1; i++) {
        File sf = stripFiles[i - s0];
        int stripTop = i * DETAIL_STRIP_HEIGHT;
        int interT = Math.max(top, stripTop);
        int interB = Math.min(bottom, stripTop + DETAIL_STRIP_HEIGHT);
        int relT = interT - stripTop;
        int relB = interB - stripTop;
        Bitmap chunk = null;
        try {
          if (sf.getName().endsWith(".jpg")) {
            if (left == 0 && right == sw) {
              BitmapFactory.Options opts = new BitmapFactory.Options();
              opts.inSampleSize = safeSample;
              Bitmap full = BitmapFactory.decodeFile(sf.getPath(), opts);
              if (full != null) {
                int st = Math.max(0, Math.min(full.getHeight() - 1, Math.round(relT / (float) safeSample)));
                int sb = Math.min(full.getHeight(), Math.max(st + 1, Math.round(relB / (float) safeSample)));
                srcRect.set(0, st, full.getWidth(), sb);
                int dstT = Math.round((interT - top) / (float) safeSample);
                int dstB = Math.min(outH, Math.round((interB - top) / (float) safeSample));
                dstRect.set(0, dstT, outW, Math.max(dstT + 1, dstB));
                canvas.drawBitmap(full, srcRect, dstRect, paint);
                full.recycle();
              }
              continue;
            }
            BitmapRegionDecoder brd =
                Build.VERSION.SDK_INT >= 31
                    ? BitmapRegionDecoder.newInstance(sf.getPath())
                    : BitmapRegionDecoder.newInstance(sf.getPath(), false);
            try {
              BitmapFactory.Options opts = new BitmapFactory.Options();
              opts.inSampleSize = safeSample;
              chunk =
                  brd.decodeRegion(
                      new Rect(
                          left,
                          Math.max(0, relT),
                          Math.min(brd.getWidth(), right),
                          Math.min(brd.getHeight(), relB)),
                      opts);
            } finally {
              brd.recycle();
            }
          } else {
            Bitmap full = decodeR8Strip(sf);
            if (full != null) {
              int cw = Math.max(1, Math.min(full.getWidth() - left, right - left));
              int ch = Math.max(1, Math.min(full.getHeight() - relT, relB - relT));
              chunk = Bitmap.createBitmap(full, left, relT, cw, ch);
              if (chunk != full) full.recycle();
            }
          }
          if (chunk != null) {
            srcRect.set(0, 0, chunk.getWidth(), chunk.getHeight());
            int dstT = Math.round((interT - top) / (float) safeSample);
            int dstB = Math.min(outH, Math.round((interB - top) / (float) safeSample));
            dstRect.set(0, dstT, outW, Math.max(dstT + 1, dstB));
            canvas.drawBitmap(chunk, srcRect, dstRect, paint);
          }
        } finally {
          if (chunk != null && !chunk.isRecycled()) chunk.recycle();
        }
      }
      return out;
    } catch (Exception | OutOfMemoryError ignored) {
      return null;
    }
  }

  private static String keyTag(CacheKey key) {
    return UUID.nameUUIDFromBytes(key.diskKey().getBytes(StandardCharsets.UTF_8)).toString();
  }

  private static String diskFileName(CacheKey key) {
    return uriTag(key.uri()) + "_" + keyTag(key) + ".webp";
  }

  private static String legacyDiskFileName(CacheKey key) {
    return keyTag(key) + ".webp";
  }

  private File diskFile(CacheKey key) {
    return new File(diskDir, diskFileName(key));
  }

  private File legacyDiskFile(CacheKey key) {
    return new File(diskDir, legacyDiskFileName(key));
  }

  private void purgeDiskTiles(Set<Uri> targets, List<CacheKey> legacyKeys) {
    if (!diskDir.isDirectory()) return;
    for (int i = 0; i < legacyKeys.size(); i++) {
      File legacy = legacyDiskFile(legacyKeys.get(i));
      if (legacy.isFile() && legacy.delete()) knownDiskTiles.remove(legacy.getName());
    }
    File[] files = diskDir.listFiles();
    if (files == null || files.length == 0) return;
    Set<String> uriTags = new HashSet<>(targets.size() * 2);
    for (Uri uri : targets) uriTags.add(uriTag(uri));
    for (File file : files) {
      String name = file.getName();
      int sep = name.indexOf('_');
      if (sep > 0 && uriTags.contains(name.substring(0, sep)) && file.delete()) {
        knownDiskTiles.remove(name);
      }
    }
    if (viewerDiskDir.isDirectory()) {
      for (Uri uri : targets) {
        for (int hdr = 0; hdr <= 2; hdr++) {
          String k =
              UUID.nameUUIDFromBytes(
                      (uri + "@" + 0 + ":" + 0 + ":" + hdr).getBytes(StandardCharsets.UTF_8))
                  .toString();
          knownViewerDiskFiles.remove(k);
        }
      }
    }
  }

  @SuppressWarnings("deprecation")
  private static Bitmap.CompressFormat webpFormat() {
    return Build.VERSION.SDK_INT >= 30
        ? Bitmap.CompressFormat.WEBP_LOSSY
        : Bitmap.CompressFormat.WEBP;
  }

  private void saveTile(File path, Bitmap image) {
    if (!diskDir.isDirectory() && !diskDir.mkdirs()) return;
    if (path.isFile()) {
      knownDiskTiles.add(path.getName());
      return;
    }
    File temp = null;
    try {
      temp = File.createTempFile("tile", ".tmp", diskDir);
      try (FileOutputStream stream = new FileOutputStream(temp)) {
        if (!image.compress(webpFormat(), 80, stream)) return;
      }
      if (!temp.renameTo(path)) return;
      knownDiskTiles.add(path.getName());
      if (++writes % 24 != 0) return;
      File[] files = diskDir.listFiles((dir, name) -> name.endsWith(".webp"));
      if (files == null) return;
      long bytes = 0;
      long[] sizes = new long[files.length];
      for (int i = 0; i < files.length; i++) {
        long len = files[i].length();
        sizes[i] = len;
        bytes += len;
      }
      if (bytes > 96L * 1024 * 1024) {
        DiskEntry[] entries = new DiskEntry[files.length];
        for (int i = 0; i < files.length; i++)
          entries[i] = new DiskEntry(files[i], files[i].lastModified(), sizes[i]);
        Arrays.sort(entries, Comparator.comparingLong(DiskEntry::modified));
        for (DiskEntry entry : entries) {
          if (entry.file.delete()) {
            knownDiskTiles.remove(entry.file.getName());
            bytes -= entry.size;
          }
          if (bytes <= 80L * 1024 * 1024) break;
        }
      }
    } catch (IOException ignored) {
    } finally {
      if (temp != null && temp.exists()) temp.delete();
    }
  }

  private int writes = 1;

  void prefetchJxl(List<Library.Item> items, int edge) {
    if (closed) return;
    waiting.clear();
    waiting.addAll(items);
    warmEdge = edge;
    main.removeCallbacks(warmNext);
    if (!warming && !waiting.isEmpty()) main.postDelayed(warmNext, 180);
  }

  private void warmNext() {
    if (closed || waiting.isEmpty()) return;
    if (pool.getActiveCount() >= POOL_SIZE
        || !pool.getQueue().isEmpty()
        || jxlPool.getActiveCount() >= JXL_POOL_SIZE
        || !jxlPool.getQueue().isEmpty()) {
      main.postDelayed(warmNext, 200);
      return;
    }
    Library.Item candidate = null;
    while (!waiting.isEmpty()) {
      Library.Item next = waiting.removeFirst();
      if (cached(next, warmEdge) == null) {
        candidate = next;
        break;
      }
    }
    if (candidate == null) return;
    final boolean[] completed = {false};
    warming = true;
    warmJob =
        submit(
            candidate,
            warmEdge,
            PRIORITY_PREFETCH,
            result -> {
              completed[0] = true;
              warming = false;
              warmJob = null;
              if (!closed && !waiting.isEmpty()) main.postDelayed(warmNext, 30);
            });
    if (warmJob == null && !completed[0]) warming = false;
  }

  Future<?> thumbnail(Library.Item i, int edge, Consumer<Bitmap> done) {
    warmOverviewIfDiskCached(i);
    return submit(i, edge, PRIORITY_VISIBLE, done);
  }

  private Future<?> submit(Library.Item i, int edge, int priority, Consumer<Bitmap> done) {
    int bucket = cacheBucket(edge);
    Bitmap hit = cached(i, bucket);
    if (hit != null) {
      done.accept(hit);
      return null;
    }
    if (closed) return null;
    CacheKey key = new CacheKey(i.uri(), i.modified(), i.size(), bucket);
    ThreadPoolExecutor executor = executorFor(i, key);
    for (; ; ) {
      DecodeJob existing = inFlight.get(key);
      if (existing != null) {
        RequestHandle joined = existing.tryJoin(done, priority);
        if (joined != null) return joined;
        Bitmap cached = cache.get(key);
        if (cached != null) {
          done.accept(cached);
          return null;
        }
        if (closed) return null;
        continue;
      }
      DecodeJob job =
          new DecodeJob(key, i, bucket, priority, sequence.incrementAndGet(), executor);
      RequestHandle handle = new RequestHandle(job, done);
      job.waiters.add(handle);
      if (inFlight.putIfAbsent(key, job) == null) {
        try {
          executor.execute(job);
        } catch (RejectedExecutionException ignored) {
          inFlight.remove(key, job);
          job.abortOnClose();
          return null;
        }
        return handle;
      }
    }
  }

  private Bitmap decode(Library.Item i, int edge, CacheKey key, DecodeJob job) {
    Bitmap b = cache.get(key);
    if (b != null || closed || job.cancelled) return b;
    boolean isJxl = i.jxl();
    boolean diskCached = shouldDiskCache(i);
    File path = diskCached ? diskFile(key) : null;
    boolean softwareForDisk = path != null;
    File existing = null;
    if (path != null) {
      if (path.isFile()) {
        existing = path;
      } else if (isJxl) {
        File legacy = legacyDiskFile(key);
        if (legacy.isFile()) existing = legacy;
      }
    } else if (!i.video()) {
      File candidate = diskFile(key);
      if (knownDiskTiles.contains(candidate.getName()) && candidate.isFile()) {
        existing = candidate;
      }
    }
    if (existing != null) {
      b = BitmapFactory.decodeFile(existing.getPath());
      if (b != null && isBlurryExtremeAspectTile(b.getWidth(), b.getHeight(), edge)) {
        b.recycle();
        b = null;
        knownDiskTiles.remove(existing.getName());
        existing.delete();
      } else if (b != null) {
        knownDiskTiles.add(existing.getName());
        long now = System.currentTimeMillis();
        if (now - existing.lastModified() > DISK_TOUCH_INTERVAL_MS
            && !closed
            && pendingDiskSaves.get() < 16) {
          File touch = existing;
          submitDiskTask(() -> touch.setLastModified(now), false);
        }
      } else {
        knownDiskTiles.remove(existing.getName());
        existing.delete();
      }
    }
    boolean fromDisk = b != null;
    if (b == null && isJxl) {
      if (closed || job.cancelled) return null;
      try (Session s = new Session(ctx, i, edge, -2)) {
        b = s.thumbnail();
        if (isExtremeAspect(s.srcW, s.srcH)) recordTrueDims(i.uri(), s.srcW, s.srcH);
      } catch (Exception | OutOfMemoryError ex) {
        Log.w("Rosper", "JPEG XL thumbnail decode failed, retrying", ex);
      }
      if (b == null && !closed && !job.cancelled) {
        // One serialized retry with a dedicated per-session budget (-3) recovers from transient
        // AllocTracker contention or Modular+squeeze images needing extra temporary planes.
        synchronized (jxlRetryLock) {
          if (closed || job.cancelled) return null;
          try (Session s = new Session(ctx, i, edge, -3)) {
            b = s.thumbnail();
            if (isExtremeAspect(s.srcW, s.srcH)) recordTrueDims(i.uri(), s.srcW, s.srcH);
          } catch (Exception | OutOfMemoryError ex) {
            Log.w("Rosper", "JPEG XL thumbnail retry failed", ex);
          }
        }
      }
    }
    boolean acquiredLargeGate = false;
    try {
      if (b == null && !fromDisk && !isJxl && !i.video() && i.size() >= 8L * 1024 * 1024) {
        if (closed || job.cancelled) return null;
        try {
          largeThumbGate.acquire();
          acquiredLargeGate = true;
        } catch (InterruptedException ignored) {
          Thread.currentThread().interrupt();
          return null;
        }
        if (closed || job.cancelled) return null;
      }
      if (b == null && !isJxl && "content".equals(i.uri().getScheme())) {
        if (closed || job.cancelled) return null;
        int requestEdge = i.video() ? edge : Math.min(1280, Math.round(edge * 1.25f));
        try {
          b =
              ctx.getContentResolver()
                  .loadThumbnail(i.uri(), new Size(requestEdge, requestEdge), job.signal);
        } catch (OperationCanceledException ignored) {
          return null;
        } catch (Exception ignored) {
        }
      }
      if (b != null
          && !fromDisk
          && !isJxl
          && !i.video()
          && Math.min(b.getWidth(), b.getHeight()) < Math.min(240, Math.round(edge * 0.65f))) {
        if (closed || job.cancelled) return null;
        try {
          Bitmap sharper =
              isBlurryExtremeAspectTile(b.getWidth(), b.getHeight(), edge)
                  ? decodeExtremeCenterSquare(i, edge)
                  : null;
          if (sharper == null) sharper = tileBitmap(i, edge, softwareForDisk);
          if (sharper != null) {
            if (b.getConfig() != Bitmap.Config.HARDWARE) b.recycle();
            b = sharper;
          }
        } catch (Exception | OutOfMemoryError ignored) {
        }
      }
      if (b == null) {
        if (closed || job.cancelled) return null;
        try {
          if (i.video()) {
            try (MediaMetadataRetriever r = new MediaMetadataRetriever()) {
              r.setDataSource(ctx, i.uri());
              b = r.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, edge, edge);
            }
          } else {
            try {
              b = tileBitmap(i, edge, softwareForDisk);
            } catch (Exception e) {
              if (closed || job.cancelled) return null;
              if (i.cameraRaw()) b = rawPreview(ctx, i, edge);
              if (b == null && !isJxl && AvifDecoder.isHeifFamily(i.mime(), i.name())) {
                int[] dims = new int[2];
                b = AvifDecoder.decodeThumbnail(ctx, i, edge, dims);
                if (b != null && isExtremeAspect(dims[0], dims[1])) {
                  recordTrueDims(i.uri(), dims[0], dims[1]);
                }
              }
              if (b == null && !isJxl && !closed && !job.cancelled) {
                try (Session session = new Session(ctx, i, edge, -2)) {
                  b = session.render(0);
                }
              }
            }
          }
        } catch (Exception | OutOfMemoryError ignored) {
        }
      }
    } finally {
      if (acquiredLargeGate) largeThumbGate.release();
    }
    if (closed) return null;
    if (b != null) {
      if (!job.cancelled) b.prepareToDraw();
      cache.put(key, b);
      if (closed) {
        cache.evictAll();
        return null;
      }
      if (b != null && !fromDisk && !i.video() && isCroppedExtremeTileMemory(i, b) && path == null) {
        path = diskFile(key);
      }
      if (shouldPersistDiskTile(path != null, fromDisk, b.getConfig())) {
        File savePath = path;
        Bitmap toSave = b;
        submitDiskTask(() -> saveTile(savePath, toSave), false);
      }
    }
    return b;
  }

  private final class DecodeJob implements Runnable, Comparable<DecodeJob> {
    final CacheKey key;
    final Library.Item item;
    final int edge;
    final ThreadPoolExecutor executor;
    final CancellationSignal signal = new CancellationSignal();
    final ArrayList<RequestHandle> waiters = new ArrayList<>(2);
    volatile int priority;
    volatile long order;
    volatile boolean cancelled;
    volatile boolean finished;

    DecodeJob(
        CacheKey key,
        Library.Item item,
        int edge,
        int priority,
        long order,
        ThreadPoolExecutor executor) {
      this.key = key;
      this.item = item;
      this.edge = edge;
      this.priority = priority;
      this.order = order;
      this.executor = executor;
    }

    @Override
    public int compareTo(DecodeJob other) {
      int p = Integer.compare(other.priority, this.priority);
      if (p != 0) return p;
      return this.priority == PRIORITY_VISIBLE
          ? Long.compare(other.order, this.order)
          : Long.compare(this.order, other.order);
    }

    RequestHandle tryJoin(Consumer<Bitmap> done, int requestedPriority) {
      boolean promote = false;
      RequestHandle handle;
      synchronized (this) {
        if (finished || cancelled) return null;
        handle = new RequestHandle(this, done);
        waiters.add(handle);
        if (requestedPriority > priority) promote = true;
      }
      if (promote && executor.remove(this)) {
        synchronized (this) {
          if (!finished && !cancelled && requestedPriority > priority) {
            priority = requestedPriority;
            order = sequence.incrementAndGet();
          }
        }
        if (!closed && !cancelled) {
          try {
            executor.execute(this);
          } catch (RejectedExecutionException ignored) {
            inFlight.remove(key, this);
            abortOnClose();
          }
        }
      }
      return handle;
    }

    void cancelWaiter(RequestHandle handle) {
      boolean cancelJob = false;
      synchronized (this) {
        waiters.remove(handle);
        if (!finished && !cancelled && waiters.isEmpty()) {
          cancelled = true;
          cancelJob = true;
          notifyAll();
        }
      }
      if (cancelJob) {
        inFlight.remove(key, this);
        signal.cancel();
      }
    }

    void abortOnClose() {
      synchronized (this) {
        cancelled = true;
        finished = true;
        waiters.clear();
        notifyAll();
      }
      signal.cancel();
    }

    @Override
    public void run() {
      Bitmap result = null;
      try {
        if (closed || cancelled) return;
        result = decode(item, edge, key, this);
      } finally {
        inFlight.remove(key, this);
        List<RequestHandle> targets = null;
        synchronized (this) {
          finished = true;
          if (!closed && !cancelled && !waiters.isEmpty()) targets = new ArrayList<>(waiters);
          waiters.clear();
          notifyAll();
        }
        if (targets != null) {
          Bitmap delivered = result;
          List<RequestHandle> callbacks = targets;
          main.post(
              () -> {
                if (closed) return;
                for (int idx = 0; idx < callbacks.size(); idx++) {
                  RequestHandle waiter = callbacks.get(idx);
                  if (!waiter.cancelled) waiter.done.accept(delivered);
                }
              });
        }
      }
    }
  }

  private static final class RequestHandle implements Future<Void> {
    final DecodeJob job;
    final Consumer<Bitmap> done;
    volatile boolean cancelled;

    RequestHandle(DecodeJob job, Consumer<Bitmap> done) {
      this.job = job;
      this.done = done;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      if (cancelled) return false;
      cancelled = true;
      job.cancelWaiter(this);
      return true;
    }

    @Override
    public boolean isCancelled() {
      return cancelled;
    }

    @Override
    public boolean isDone() {
      return cancelled || job.finished;
    }

    @Override
    public Void get() throws InterruptedException {
      synchronized (job) {
        while (!job.finished && !cancelled) job.wait();
      }
      return null;
    }

    @Override
    public Void get(long timeout, TimeUnit unit) throws InterruptedException, TimeoutException {
      long deadline = System.nanoTime() + unit.toNanos(timeout);
      synchronized (job) {
        while (!job.finished && !cancelled) {
          long remaining = deadline - System.nanoTime();
          if (remaining <= 0) throw new TimeoutException();
          job.wait(remaining / 1_000_000L, (int) (remaining % 1_000_000L));
        }
      }
      return null;
    }
  }

  static int[] parseOverviewDims(String fileName) {
    if (fileName == null || (!fileName.endsWith(".webp") && !fileName.endsWith(".dims"))) {
      return null;
    }
    int us = fileName.lastIndexOf('_');
    int dot = fileName.lastIndexOf('.');
    if (us < 0 || dot <= us + 3) return null;
    int x = fileName.indexOf('x', us + 1);
    if (x <= us + 1 || x >= dot - 1) return null;
    try {
      int w = Integer.parseInt(fileName.substring(us + 1, x));
      int h = Integer.parseInt(fileName.substring(x + 1, dot));
      return w > 0 && h > 0 ? new int[] {w, h} : null;
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  int[] trueDimensionsMemory(Library.Item item) {
    if (item == null || item.uri() == null) return null;
    int[] mem = trueDims.get(item.uri());
    if (mem != null) return mem;
    String tag = uriTag(item.uri());
    int[] persisted = knownTrueDims.get(tag);
    if (persisted != null) {
      trueDims.put(item.uri(), persisted);
      return persisted;
    }
    File f = knownOverviewFiles.get(tag);
    if (f != null) {
      int[] parsed = parseOverviewDims(f.getName());
      if (parsed != null) {
        knownTrueDims.put(tag, parsed);
        trueDims.put(item.uri(), parsed);
        return parsed;
      }
    }
    return null;
  }

  int[] trueDimensions(Library.Item item) {
    int[] mem = trueDimensionsMemory(item);
    if (mem != null) return mem;
    if (item == null || item.uri() == null) return null;
    if (!item.video() && Library.isPhotoOrVideoUri(item.uri())) {
      try (android.database.Cursor cur =
          ctx.getContentResolver()
              .query(
                  item.uri(),
                  new String[] {
                    android.provider.MediaStore.MediaColumns.WIDTH,
                    android.provider.MediaStore.MediaColumns.HEIGHT
                  },
                  null,
                  null,
                  null)) {
        if (cur != null && cur.moveToFirst()) {
          int w = cur.getInt(0);
          int h = cur.getInt(1);
          if (w > 0 && h > 0) {
            int[] dims = new int[] {w, h};
            trueDims.put(item.uri(), dims);
            if (isExtremeAspect(w, h)) recordTrueDims(item.uri(), w, h);
            return dims;
          }
        }
      } catch (Exception ignored) {
      }
    }
    return null;
  }

  boolean isCroppedExtremeTileMemory(Library.Item item, Bitmap tile) {
    if (item == null || tile == null || isExtremeAspect(tile.getWidth(), tile.getHeight())) {
      return false;
    }
    int[] d = trueDimensionsMemory(item);
    return d != null && isExtremeAspect(d[0], d[1]);
  }

  boolean isCroppedExtremeTile(Library.Item item, Bitmap tile) {
    if (item == null || tile == null || isExtremeAspect(tile.getWidth(), tile.getHeight())) {
      return false;
    }
    int[] d = trueDimensions(item);
    return d != null && isExtremeAspect(d[0], d[1]);
  }

  boolean hasDiskOverview(Library.Item item) {
    if (item == null || item.uri() == null) return false;
    return knownOverviewFiles.containsKey(uriTag(item.uri()));
  }

  Bitmap cachedOverviewMemory(Library.Item item) {
    if (item == null || item.uri() == null) return null;
    Bitmap mem = overviewCache.get(uriTag(item.uri()));
    return mem != null && !mem.isRecycled() ? mem : null;
  }

  void warmOverviewIfDiskCached(Library.Item item) {
    if (closed || item == null || item.video() || item.uri() == null) return;
    if (!diskIndexReady) {
      if (pendingOverviewWarms.size() < 64) pendingOverviewWarms.offer(item);
      return;
    }
    String tag = uriTag(item.uri());
    if (overviewCache.get(tag) != null) return;
    File f = knownOverviewFiles.get(tag);
    if (f == null) return;
    if (!overviewWarmInFlight.add(tag)) return;
    try {
      detailStripExec.execute(
          () -> {
            try {
              if (closed || overviewCache.get(tag) != null || !f.isFile()) return;
              Bitmap decoded = decodeHardwareWebp(f.getPath(), null);
              if (decoded == null) return;
              decoded.prepareToDraw();
              overviewCache.put(tag, decoded);
            } catch (OutOfMemoryError ignored) {
            } finally {
              overviewWarmInFlight.remove(tag);
            }
          });
    } catch (RejectedExecutionException ignored) {
      overviewWarmInFlight.remove(tag);
    }
  }

  Bitmap cachedOverview(Library.Item item) {
    if (item == null || item.uri() == null) return null;
    String tag = uriTag(item.uri());
    Bitmap mem = overviewCache.get(tag);
    if (mem != null && !mem.isRecycled()) return mem;
    File f = knownOverviewFiles.get(tag);
    if (f == null || !f.isFile()) return null;
    int[] parsed = parseOverviewDims(f.getName());
    if (parsed != null) {
      knownTrueDims.put(tag, parsed);
      trueDims.put(item.uri(), parsed);
    }
    Bitmap decoded = decodeHardwareWebp(f.getPath(), null);
    if (decoded != null) {
      decoded.prepareToDraw();
      overviewCache.put(tag, decoded);
      long now = System.currentTimeMillis();
      if (now - f.lastModified() > 60_000L && pendingDiskSaves.get() < 16) {
        submitDiskTask(() -> f.setLastModified(now), false);
      }
      return decoded;
    }
    knownOverviewFiles.remove(tag, f);
    f.delete();
    return null;
  }

  private void saveOverviewFile(File target, Bitmap image) {
    if (!overviewDir.isDirectory() && !overviewDir.mkdirs()) return;
    if (target.isFile()) return;
    File temp = null;
    try {
      temp = File.createTempFile("overview", ".tmp", overviewDir);
      try (FileOutputStream stream = new FileOutputStream(temp)) {
        if (!image.compress(webpFormat(), 85, stream)) return;
      }
      temp.renameTo(target);
    } catch (IOException ignored) {
    } finally {
      if (temp != null && temp.exists()) temp.delete();
    }
  }

  void cacheOverview(Library.Item item, Bitmap bitmap, int srcW, int srcH) {
    if (item == null || item.uri() == null || bitmap == null || bitmap.isRecycled()) return;
    if (!isExtremeAspect(srcW, srcH)) return;
    String tag = uriTag(item.uri());
    int[] dims = new int[] {srcW, srcH};
    trueDims.put(item.uri(), dims);
    knownTrueDims.put(tag, dims);
    overviewCache.put(tag, bitmap);
    File existing = knownOverviewFiles.get(tag);
    if (existing != null && existing.isFile()) {
      int[] d = parseOverviewDims(existing.getName());
      if (d != null && d[0] == srcW && d[1] == srcH) return;
    }
    if (bitmap.getConfig() == Bitmap.Config.HARDWARE || closed) return;
    File target = new File(overviewDir, tag + "_" + srcW + "x" + srcH + ".webp");
    submitDiskTask(
        () -> {
          if (!overviewDir.isDirectory() && !overviewDir.mkdirs()) return;
          File prev = knownOverviewFiles.get(tag);
          if (prev != null && !prev.equals(target)) prev.delete();
          saveOverviewFile(target, bitmap);
          if (target.isFile()) knownOverviewFiles.put(tag, target);
        },
        false);
  }

  private void recordTrueDims(Uri uri, int w, int h) {
    if (uri == null || w <= 0 || h <= 0) return;
    String tag = uriTag(uri);
    int[] dims = new int[] {w, h};
    trueDims.put(uri, dims);
    int[] prev = knownTrueDims.put(tag, dims);
    if (!isExtremeAspect(w, h) || closed) return;
    if (prev != null && prev[0] == w && prev[1] == h) return;
    File existing = knownOverviewFiles.get(tag);
    if (existing != null && existing.isFile()) {
      int[] d = parseOverviewDims(existing.getName());
      if (d != null && d[0] == w && d[1] == h) return;
    }
    File marker = new File(overviewDir, tag + "_" + w + "x" + h + ".dims");
    submitDiskTask(
        () -> {
          if (!overviewDir.isDirectory() && !overviewDir.mkdirs()) return;
          File[] stale =
              overviewDir.listFiles(
                  (dir, name) -> name.startsWith(tag + "_") && name.endsWith(".dims"));
          if (stale != null) {
            for (File f : stale) {
              if (!f.equals(marker)) f.delete();
            }
          }
          if (!marker.isFile()) {
            try {
              marker.createNewFile();
            } catch (IOException ignored) {
            }
          }
        },
        false);
  }

  static boolean isExtremeAspect(int width, int height) {
    if (width <= 0 || height <= 0) return false;
    int large = Math.max(width, height);
    int small = Math.min(width, height);
    return large > small * 4L;
  }

  static int[] extremeAspectCenterCropBounds(int width, int height) {
    if (width <= 0 || height <= 0) return new int[] {0, 0, 0, 0};
    int side = Math.min(width, height);
    int left = (width - side) / 2;
    int top = (height - side) / 2;
    return new int[] {left, top, left + side, top + side};
  }

  static boolean isBlurryExtremeAspectTile(int tileW, int tileH, int requestedEdge) {
    if (tileW <= 0 || tileH <= 0 || requestedEdge <= 0) return false;
    int large = Math.max(tileW, tileH);
    int small = Math.min(tileW, tileH);
    return large >= small * 4L && small < Math.min(200, Math.round(requestedEdge * 0.65f));
  }

  @SuppressWarnings("deprecation")
  private Bitmap decodeExtremeCenterSquare(Library.Item i, int edge) {
    BitmapRegionDecoder decoder = null;
    try {
      int orientation = ExifInterface.ORIENTATION_NORMAL;
      try (InputStream in = ctx.getContentResolver().openInputStream(i.uri())) {
        if (in != null) {
          orientation =
              new ExifInterface(in)
                  .getAttributeInt(
                      ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        }
      } catch (IOException | RuntimeException ignored) {
      }
      if (Build.VERSION.SDK_INT >= 31) {
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(i.uri(), "r")) {
          if (pfd != null) decoder = BitmapRegionDecoder.newInstance(pfd);
        }
      } else {
        try (InputStream in = ctx.getContentResolver().openInputStream(i.uri())) {
          if (in != null) decoder = BitmapRegionDecoder.newInstance(in, false);
        }
      }
      if (decoder == null) return null;
      int rawW = decoder.getWidth(), rawH = decoder.getHeight();
      boolean swapped = orientation >= 5 && orientation <= 8;
      int dispW = swapped ? rawH : rawW;
      int dispH = swapped ? rawW : rawH;
      if (!isExtremeAspect(dispW, dispH)) return null;
      recordTrueDims(i.uri(), dispW, dispH);
      int[] crop = extremeAspectCenterCropBounds(dispW, dispH);
      Rect rawArea =
          mapOrientedRectToRaw(
              new Rect(crop[0], crop[1], crop[2], crop[3]), rawW, rawH, orientation);
      if (rawArea.isEmpty()) return null;
      int side = Math.min(dispW, dispH);
      int sample = detailRegionSampleSize(side, side, (float) edge / side, edge * 2);
      BitmapFactory.Options opts = new BitmapFactory.Options();
      opts.inSampleSize = sample;
      opts.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
      Bitmap raw = decoder.decodeRegion(rawArea, opts);
      if (raw == null) return null;
      Bitmap oriented = orientation > 1 ? applyExifOrientation(raw, orientation) : raw;
      stripGainmap(oriented);
      if (oriented.getWidth() > edge || oriented.getHeight() > edge) {
        Bitmap scaled = Bitmap.createScaledBitmap(oriented, edge, edge, true);
        if (scaled != oriented) oriented.recycle();
        return scaled;
      }
      return oriented;
    } catch (Exception | OutOfMemoryError ignored) {
      return null;
    } finally {
      if (decoder != null) decoder.recycle();
    }
  }

  private Bitmap tileBitmap(Library.Item i, int edge, boolean softwareForDisk) throws IOException {
    try {
      Bitmap b =
          ImageDecoder.decodeBitmap(
              source(ctx, i),
              (dec, im, src) -> {
                if (softwareForDisk) dec.setAllocator(tileAllocator(true));
                dec.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM);
                dec.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                Size size = im.getSize();
                int large = Math.max(size.getWidth(), size.getHeight()),
                    small = Math.min(size.getWidth(), size.getHeight());
                if (isExtremeAspect(size.getWidth(), size.getHeight())) {
                  throw new IllegalStateException("Extreme aspect ratio");
                }
                scale(
                    dec,
                    size,
                    (int) Math.min(4L * edge, ((long) edge * large + small - 1) / small));
              });
      stripGainmap(b);
      return b;
    } catch (IllegalStateException extreme) {
      Bitmap center = decodeExtremeCenterSquare(i, edge);
      if (center != null) return center;
      Bitmap fallback =
          ImageDecoder.decodeBitmap(
              source(ctx, i),
              (dec, im, src) -> {
                if (softwareForDisk) dec.setAllocator(tileAllocator(true));
                dec.setMemorySizePolicy(ImageDecoder.MEMORY_POLICY_LOW_RAM);
                dec.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                Size size = im.getSize();
                int large = Math.max(size.getWidth(), size.getHeight()),
                    small = Math.min(size.getWidth(), size.getHeight());
                scale(
                    dec,
                    size,
                    (int) Math.min(4L * edge, ((long) edge * large + small - 1) / small));
              });
      stripGainmap(fallback);
      return fallback;
    }
  }

  static void stripGainmap(Bitmap bitmap) {
    if (Build.VERSION.SDK_INT >= 34 && bitmap != null && bitmap.hasGainmap()) {
      try {
        bitmap.setGainmap(null);
      } catch (RuntimeException ignored) {
      }
    }
  }

  static void applyHdrCap(Bitmap bitmap, int hdrMode, float headroomCap) {
    if (Build.VERSION.SDK_INT < 34 || bitmap == null || !bitmap.hasGainmap()) return;
    if (hdrMode == GallerySettings.HDR_OFF) {
      stripGainmap(bitmap);
      return;
    }
    // On API 35+, Window.setDesiredHdrHeadroom scales HDR gainmaps natively and losslessly.
    // On API 34, clamp the Gainmap peak ratio directly so reduced HDR levels take visible effect.
    if (Build.VERSION.SDK_INT == 34 && headroomCap > 1f) {
      try {
        Gainmap src = bitmap.getGainmap();
        if (src == null) return;
        float[] rMax = src.getRatioMax();
        float[] rMin = src.getRatioMin();
        float[] gamma = src.getGamma();
        float[] eSdr = src.getEpsilonSdr();
        float[] eHdr = src.getEpsilonHdr();
        float minDisp = src.getMinDisplayRatioForHdrTransition();
        float fullDisp = src.getDisplayRatioForFullHdr();
        float maxR0 = Math.min(rMax[0], headroomCap);
        float maxR1 = Math.min(rMax[1], headroomCap);
        float maxR2 = Math.min(rMax[2], headroomCap);
        float minR0 = Math.min(rMin[0], maxR0);
        float minR1 = Math.min(rMin[1], maxR1);
        float minR2 = Math.min(rMin[2], maxR2);
        float clampedMinDisp = Math.max(1f, Math.min(minDisp, headroomCap - 0.05f));
        float clampedFullDisp = Math.max(clampedMinDisp + 0.01f, Math.min(fullDisp, headroomCap));
        Gainmap capped = new Gainmap(src.getGainmapContents());
        capped.setRatioMin(minR0, minR1, minR2);
        capped.setRatioMax(maxR0, maxR1, maxR2);
        capped.setGamma(gamma[0], gamma[1], gamma[2]);
        capped.setEpsilonSdr(eSdr[0], eSdr[1], eSdr[2]);
        capped.setEpsilonHdr(eHdr[0], eHdr[1], eHdr[2]);
        capped.setMinDisplayRatioForHdrTransition(clampedMinDisp);
        capped.setDisplayRatioForFullHdr(clampedFullDisp);
        bitmap.setGainmap(capped);
      } catch (RuntimeException ignored) {
      }
    }
  }

  static Bitmap rawPreview(Context ctx, Library.Item item) throws IOException {
    return rawPreview(ctx, item, 2048);
  }

  static Bitmap rawPreview(Context ctx, Library.Item item, int maxEdge) throws IOException {
    return RawPreview.decode(ctx, item.uri(), maxEdge);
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

  static int viewerSampleSize(int sourceEdge, float ratio) {
    if (ratio > .25f) return 1;
    int sample = Integer.highestOneBit(Math.max(1, (int) (1f / ratio)));
    if ((sourceEdge + sample - 1) / sample > 4096) return 0;
    return sample;
  }

  static void scaleForViewer(ImageDecoder decoder, Size size, int width, int height) {
    int sw = size.getWidth(), sh = size.getHeight();
    float fit = Math.min((float) width / sw, (float) height / sh);
    int sourceEdge = Math.max(sw, sh);
    int shortEdge = Math.max(1, Math.min(sw, sh));
    float maxRatio = 4096f / sourceEdge;
    float ratio = Math.min(fit * 1.35f, maxRatio);
    // Extreme aspect-ratio images (e.g. 1272x24901) shrink to a tiny short side under fit*1.35;
    // allow up to the 4096px texture cap so the initial overview stays crisp at low RAM cost.
    if (sourceEdge >= shortEdge * 4 && ratio < maxRatio) {
      ratio = Math.min(1f, maxRatio);
    }
    int sample = viewerSampleSize(sourceEdge, ratio);
    if (sample > 1) {
      decoder.setTargetSampleSize(sample);
      return;
    }
    scale(decoder, size, Math.min(4096, Math.max(1, Math.round(sourceEdge * ratio))));
  }

  static int[] mapOrientedRectToRaw(
      int l, int t, int r, int b, int rawWidth, int rawHeight, int exifOrientation) {
    if (rawWidth <= 0 || rawHeight <= 0) return new int[] {0, 0, 0, 0};
    int rl, rt, rr, rb;
    switch (exifOrientation) {
      case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
        rl = rawWidth - r;
        rt = t;
        rr = rawWidth - l;
        rb = b;
      }
      case ExifInterface.ORIENTATION_ROTATE_180 -> {
        rl = rawWidth - r;
        rt = rawHeight - b;
        rr = rawWidth - l;
        rb = rawHeight - t;
      }
      case ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
        rl = l;
        rt = rawHeight - b;
        rr = r;
        rb = rawHeight - t;
      }
      case ExifInterface.ORIENTATION_TRANSPOSE -> {
        rl = t;
        rt = l;
        rr = b;
        rb = r;
      }
      case ExifInterface.ORIENTATION_ROTATE_90 -> {
        rl = t;
        rt = rawHeight - r;
        rr = b;
        rb = rawHeight - l;
      }
      case ExifInterface.ORIENTATION_TRANSVERSE -> {
        rl = rawWidth - b;
        rt = rawHeight - r;
        rr = rawWidth - t;
        rb = rawHeight - l;
      }
      case ExifInterface.ORIENTATION_ROTATE_270 -> {
        rl = rawWidth - b;
        rt = l;
        rr = rawWidth - t;
        rb = r;
      }
      default -> {
        rl = l;
        rt = t;
        rr = r;
        rb = b;
      }
    }
    return new int[] {
      Math.max(0, Math.min(rawWidth, rl)),
      Math.max(0, Math.min(rawHeight, rt)),
      Math.max(0, Math.min(rawWidth, rr)),
      Math.max(0, Math.min(rawHeight, rb))
    };
  }

  static Rect mapOrientedRectToRaw(
      Rect oriented, int rawWidth, int rawHeight, int exifOrientation) {
    if (oriented == null || rawWidth <= 0 || rawHeight <= 0) return new Rect();
    int[] mapped =
        mapOrientedRectToRaw(
            oriented.left,
            oriented.top,
            oriented.right,
            oriented.bottom,
            rawWidth,
            rawHeight,
            exifOrientation);
    return new Rect(mapped[0], mapped[1], mapped[2], mapped[3]);
  }

  static Bitmap applyExifOrientation(Bitmap bitmap, int exifOrientation) {
    if (bitmap == null) return null;
    Matrix transform = new Matrix();
    switch (exifOrientation) {
      case ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.postScale(-1f, 1f);
      case ExifInterface.ORIENTATION_ROTATE_180 -> transform.postRotate(180f);
      case ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.postScale(1f, -1f);
      case ExifInterface.ORIENTATION_TRANSPOSE -> {
        transform.postRotate(90f);
        transform.postScale(-1f, 1f);
      }
      case ExifInterface.ORIENTATION_ROTATE_90 -> transform.postRotate(90f);
      case ExifInterface.ORIENTATION_TRANSVERSE -> {
        transform.postRotate(270f);
        transform.postScale(-1f, 1f);
      }
      case ExifInterface.ORIENTATION_ROTATE_270 -> transform.postRotate(270f);
      default -> {
        return bitmap;
      }
    }
    Bitmap rotated =
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), transform, true);
    if (rotated != bitmap) bitmap.recycle();
    return rotated;
  }

  static int detailRegionSampleSize(
      int regionWidth, int regionHeight, float targetScale, int maxOutputEdge) {
    int limit = Math.max(1, maxOutputEdge);
    int sample =
        Math.max(1, Integer.highestOneBit(Math.max(1, (int) (1f / Math.max(targetScale, 1e-4f)))));
    while (sample < (1 << 20)
        && (((regionWidth + sample - 1) / sample) > limit
            || ((regionHeight + sample - 1) / sample) > limit)) {
      sample <<= 1;
    }
    return sample;
  }

  static int[] fitDetailOutputSize(int areaWidth, int areaHeight, float scale, int maxOutputEdge) {
    int aw = Math.max(1, areaWidth);
    int ah = Math.max(1, areaHeight);
    int limit = Math.max(1, maxOutputEdge);
    float s = Math.min(1f, Math.max(1e-4f, scale));
    int longest = Math.max(aw, ah);
    if (longest * s > limit) s = (float) limit / longest;
    int outW = Math.max(1, Math.min(aw, Math.min(limit, Math.round(aw * s))));
    int outH = Math.max(1, Math.min(ah, Math.min(limit, Math.round(ah * s))));
    return new int[] {outW, outH};
  }

  static final class Session implements AutoCloseable {
    volatile JSONObject info;
    private long handle;
    private final int w, h, srcW, srcH, orientation, previewW, previewH, requestedEdge;
    private final boolean wide;
    private boolean reconstruct;
    private boolean pendingProgressive;
    private final Bitmap.Config config;
    private final ColorSpace color;
    int channel = -1;
    long delay;
    private Bitmap gainmapBitmap;
    private BitmapRegionDecoder reconstructedRegionDecoder;
    private boolean reconstructedRegionFailed;
    private float[] gmMin, gmMax, gmGamma, gmSdr, gmHdr;
    private float gmDisplayMin, gmDisplayMax;
    private boolean gmParsed;

    private static ParcelFileDescriptor openSessionFd(
        Context ctx, Uri uri, boolean wantOriginal) throws IOException {
      ContentResolver resolver = ctx.getContentResolver();
      if (wantOriginal) {
        Uri original = Library.originalContentUri(ctx, uri);
        if (!Objects.equals(original, uri)) {
          try {
            ParcelFileDescriptor fd = resolver.openFileDescriptor(original, "r");
            if (fd != null) return fd;
          } catch (Exception ignored) {
            // Fall back to standard URI when provider rejects requireOriginal (e.g. MediaStore.Files).
          }
        }
      }
      return resolver.openFileDescriptor(uri, "r");
    }

    Session(Context ctx, Library.Item i, int edge, int display) throws Exception {
      this(ctx, i, edge, display, false);
    }

    Session(Context ctx, Library.Item i, int edge, int display, boolean progressive)
        throws Exception {
      requestedEdge = edge;
      Native.configureJxlBudget(ctx);
      try (ParcelFileDescriptor fd = openSessionFd(ctx, i.uri(), display >= 0)) {
        if (fd == null) throw new IOException("Cannot open file");
        handle =
            progressive
                ? Native.openProgressive(fd.detachFd(), i.name(), edge, display)
                : Native.open(fd.detachFd(), i.name(), edge, display);
      }
      try {
        info = new JSONObject(Native.info(handle));
        w = info.getInt("output_width");
        h = info.getInt("output_height");
        srcW = info.optInt("width", w);
        srcH = info.optInt("height", h);
        orientation = info.optInt("orientation", 1);
        previewW = info.optInt("preview_width", 0);
        previewH = info.optInt("preview_height", 0);
        pendingProgressive = previewW > 0 && previewH > 0;
        reconstruct = info.optBoolean("reconstruct", false);
        String space = info.getString("space");
        wide = info.getBoolean("half_float");
        color = ColorSpace.get(ColorSpace.Named.valueOf(space));
        config = wide ? Bitmap.Config.RGBA_F16 : Bitmap.Config.ARGB_8888;
      } catch (Exception | OutOfMemoryError failure) {
        close();
        throw failure;
      }
    }

    private void requireOpen() throws IOException {
      if (handle == 0) throw new IOException("Image session is closed");
    }

    private void ensureLoaded() throws IOException {
      if (!pendingProgressive) return;
      boolean updated = Native.finishLoading(handle);
      pendingProgressive = false;
      if (updated) {
        try {
          info = new JSONObject(Native.info(handle));
          reconstruct = info.optBoolean("reconstruct", false);
        } catch (JSONException e) {
          throw new IOException("Invalid image metadata", e);
        }
      }
    }

    /**
     * Renders a fast 1/8-resolution LF preview from a progressive VarDCT JXL session without
     * reading or decoding HF pass groups. Returns null when not applicable or already loaded.
     * Calling {@link #render(int)} afterward cleanly reuses the same session and LF caches.
     */
    synchronized Bitmap renderFastPreview() throws IOException {
      requireOpen();
      if (!pendingProgressive || previewW <= 0 || previewH <= 0) return null;
      Bitmap b = Bitmap.createBitmap(previewW, previewH, config, true, color);
      if (Native.fastPreview(handle, b)) return b;
      b.recycle();
      return null;
    }

    synchronized Bitmap thumbnail() throws IOException {
      requireOpen();
      ensureLoaded();
      if (isExtremeAspect(srcW, srcH) && requestedEdge > 0) {
        int[] crop = extremeAspectCenterCropBounds(srcW, srcH);
        try {
          Bitmap center =
              detail(
                  new Rect(crop[0], crop[1], crop[2], crop[3]), requestedEdge, requestedEdge);
          if (center != null) {
            stripGainmap(center);
            return center;
          }
        } catch (Exception | OutOfMemoryError ignored) {
        }
      }
      if (w > 0 && h > 0) {
        byte[] jpeg = Native.thumbnailJpeg(handle);
        if (jpeg != null) {
          BitmapFactory.Options options = new BitmapFactory.Options();
          options.inJustDecodeBounds = true;
          BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
          int jw = options.outWidth, jh = options.outHeight;
          boolean swapped = orientation >= 5 && orientation <= 8;
          int orientedW = swapped ? jh : jw;
          int orientedH = swapped ? jw : jh;
          long area = (long) orientedH * w;
          if (orientedW >= w
              && orientedH >= h
              && orientedW > 0
              && orientedH > 0
              && Math.abs((long) orientedW * h - area) <= Math.max(w, area / 50)) {
            options.inJustDecodeBounds = false;
            options.inSampleSize =
                Integer.highestOneBit(Math.max(1, Math.min(orientedW / w, orientedH / h)));
            options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
            Bitmap sampled = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
            if (sampled != null) {
              if (orientation > 1) sampled = applyExifOrientation(sampled, orientation);
              if (sampled.getWidth() == w && sampled.getHeight() == h) return sampled;
              Bitmap scaled = Bitmap.createScaledBitmap(sampled, w, h, true);
              if (scaled != sampled) sampled.recycle();
              return scaled;
            }
          }
        }
      }
      return render(0);
    }

    @SuppressWarnings("deprecation")
    private BitmapRegionDecoder ensureReconstructedRegionDecoderLocked() throws IOException {
      if (reconstructedRegionFailed
          || !reconstruct
          || wide
          || channel >= 0
          || info.optInt("frames", 1) != 1
          || !info.isNull("gainmap")) {
        return null;
      }
      if (reconstructedRegionDecoder != null && !reconstructedRegionDecoder.isRecycled()) {
        return reconstructedRegionDecoder;
      }
      try {
        byte[] jpeg = Native.reconstructJpeg(handle);
        if (jpeg == null || jpeg.length == 0) {
          reconstructedRegionFailed = true;
          return null;
        }
        BitmapRegionDecoder opened =
            Build.VERSION.SDK_INT >= 31
                ? BitmapRegionDecoder.newInstance(new ByteArrayInputStream(jpeg))
                : BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.length, false);
        boolean swapped = orientation >= 5 && orientation <= 8;
        int expectedRawW = swapped ? srcH : srcW;
        int expectedRawH = swapped ? srcW : srcH;
        if (opened == null
            || opened.getWidth() != expectedRawW
            || opened.getHeight() != expectedRawH) {
          if (opened != null) opened.recycle();
          reconstructedRegionFailed = true;
          return null;
        }
        reconstructedRegionDecoder = opened;
        return opened;
      } catch (Exception | OutOfMemoryError ignored) {
        reconstructedRegionFailed = true;
        return null;
      }
    }

    /** Pre-warms the reconstructed JPEG region decoder for instant zoom-in panning. */
    synchronized void warmDetail() {
      if (handle == 0 || reconstructedRegionFailed || !reconstruct || wide || channel >= 0) return;
      try {
        ensureLoaded();
        ensureReconstructedRegionDecoderLocked();
      } catch (Exception | OutOfMemoryError ignored) {
      }
    }

    /**
     * Attempts to build random-access strip files directly from this session's decoded RGBA cache
     * without holding the Java monitor during JPEG encoding.
     */
    boolean tryBuildStripsFromCache(File outDir, int stripHeight) {
      long id;
      synchronized (this) {
        id = handle;
      }
      if (id == 0 || wide || channel >= 0) return false;
      try {
        return Native.buildJxlStripsFromSession(id, outDir.getAbsolutePath(), stripHeight) != null;
      } catch (Exception | OutOfMemoryError ignored) {
        return false;
      }
    }

    /** Native EXIF-oriented source width in pixels. */
    int sourceWidth() {
      return srcW;
    }

    /** Native EXIF-oriented source height in pixels. */
    int sourceHeight() {
      return srcH;
    }

    synchronized Bitmap detail(Rect area, int width, int height) throws IOException {
      return detail(area, width, height, 4096);
    }

    synchronized Bitmap detail(Rect area, int width, int height, int maxEdge) throws IOException {
      requireOpen();
      ensureLoaded();
      if (area == null || srcW <= 0 || srcH <= 0) throw new IOException("Invalid detail region");
      int cap = Math.max(256, maxEdge);
      int left = Math.max(0, Math.min(srcW - 1, area.left));
      int top = Math.max(0, Math.min(srcH - 1, area.top));
      int right = Math.max(left + 1, Math.min(srcW, area.right));
      int bottom = Math.max(top + 1, Math.min(srcH, area.bottom));
      int cw = right - left;
      int ch = bottom - top;
      float requestedScale = Math.min((float) width / cw, (float) height / ch);
      BitmapRegionDecoder fastDecoder = ensureReconstructedRegionDecoderLocked();
      if (fastDecoder != null) {
        try {
          Rect clamped = new Rect(left, top, right, bottom);
          Rect rawArea = mapOrientedRectToRaw(clamped, srcW, srcH, orientation);
          if (!rawArea.isEmpty()) {
            int sample =
                detailRegionSampleSize(rawArea.width(), rawArea.height(), requestedScale, cap);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap raw = fastDecoder.decodeRegion(rawArea, opts);
            if (raw != null) {
              Bitmap oriented = orientation > 1 ? applyExifOrientation(raw, orientation) : raw;
              stripGainmap(oriented);
              return oriented;
            }
          }
        } catch (Exception | OutOfMemoryError ignored) {
          reconstructedRegionFailed = true;
        }
      }
      int[] out = fitDetailOutputSize(cw, ch, requestedScale, cap);
      Bitmap b = Bitmap.createBitmap(out[0], out[1], config, true, color);
      Native.region(handle, left, top, cw, ch, out[0], out[1], b);
      return b;
    }

    synchronized Bitmap render(int index) throws IOException {
      return render(index, null);
    }

    synchronized Bitmap render(int index, Bitmap reuse) throws IOException {
      requireOpen();
      ensureLoaded();
      if (index == 0
          && channel < 0
          && reuse == null
          && reconstruct
          && !wide
          && info.optInt("frames", 1) == 1
          && info.isNull("gainmap")
          && (info.optJSONArray("channels") == null || info.optJSONArray("channels").length() == 0)) {
        Bitmap fast = renderReconstructedJpeg();
        if (fast != null) {
          delay = 0L;
          return fast;
        }
      }
      Bitmap b =
          reuse != null
                  && !reuse.isRecycled()
                  && reuse.isMutable()
                  && reuse.getWidth() == w
                  && reuse.getHeight() == h
                  && reuse.getConfig() == config
                  && reuse.hasAlpha()
                  && reuse.isPremultiplied()
                  && Objects.equals(reuse.getColorSpace(), color)
              ? reuse
              : Bitmap.createBitmap(w, h, config, true, color);
      delay = Native.frame(handle, index, channel, b);
      if (Build.VERSION.SDK_INT >= 34) {
        if (channel < 0 && !info.isNull("gainmap")) applyGainmap(b, info.optJSONObject("gainmap"));
        else if (b.hasGainmap()) b.setGainmap(null);
      }
      return b;
    }

    private Bitmap renderReconstructedJpeg() {
      try {
        byte[] jpeg = Native.reconstructJpeg(handle);
        if (jpeg == null || jpeg.length == 0) return null;
        if (orientation > 1) {
          int jpegOri =
              new ExifInterface(new ByteArrayInputStream(jpeg))
                  .getAttributeInt(
                      ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
          if (jpegOri != orientation) return null;
        }
        boolean[] matched = {true};
        Bitmap decoded =
            ImageDecoder.decodeBitmap(
                ImageDecoder.createSource(ByteBuffer.wrap(jpeg)),
                (dec, im, src) -> {
                  Size size = im.getSize();
                  if (size.getWidth() != srcW || size.getHeight() != srcH) {
                    matched[0] = false;
                    throw new IllegalStateException("Orientation mismatch");
                  }
                  dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                  dec.setTargetColorSpace(color);
                  if (size.getWidth() != w || size.getHeight() != h) dec.setTargetSize(w, h);
                });
        if (!matched[0] || decoded == null) return null;
        stripGainmap(decoded);
        return decoded;
      } catch (Exception | OutOfMemoryError ignored) {
        return null;
      }
    }

    @androidx.annotation.RequiresApi(34)
    private void applyGainmap(Bitmap base, JSONObject config) throws IOException {
      if (config == null || !hasGainmapArrays(config)) {
        if (base.hasGainmap()) base.setGainmap(null);
        return;
      }
      if (gainmapBitmap == null) {
        Bitmap map =
            Bitmap.createBitmap(
                config.optInt("width"), config.optInt("height"), Bitmap.Config.ARGB_8888);
        Native.gainmap(handle, map);
        gainmapBitmap = map;
      }
      if (!gmParsed) {
        gmMin = triple(config, "ratio_min");
        gmMax = triple(config, "ratio_max");
        gmGamma = triple(config, "gamma");
        gmSdr = triple(config, "epsilon_sdr");
        gmHdr = triple(config, "epsilon_hdr");
        gmDisplayMax = (float) config.optDouble("display_max");
        gmDisplayMin = (float) config.optDouble("display_min");
        gmParsed = true;
      }
      Gainmap map = new Gainmap(gainmapBitmap);
      map.setRatioMin(gmMin[0], gmMin[1], gmMin[2]);
      map.setRatioMax(gmMax[0], gmMax[1], gmMax[2]);
      map.setGamma(gmGamma[0], gmGamma[1], gmGamma[2]);
      map.setEpsilonSdr(gmSdr[0], gmSdr[1], gmSdr[2]);
      map.setEpsilonHdr(gmHdr[0], gmHdr[1], gmHdr[2]);
      map.setDisplayRatioForFullHdr(gmDisplayMax);
      map.setMinDisplayRatioForHdrTransition(gmDisplayMin);
      base.setGainmap(map);
    }

    private static boolean hasGainmapArrays(JSONObject config) {
      return config.optJSONArray("ratio_min") != null
          && config.optJSONArray("ratio_max") != null
          && config.optJSONArray("gamma") != null
          && config.optJSONArray("epsilon_sdr") != null
          && config.optJSONArray("epsilon_hdr") != null;
    }

    private static float[] triple(JSONObject config, String name) {
      JSONArray a = config == null ? null : config.optJSONArray(name);
      if (a == null) return new float[] {0f, 0f, 0f};
      return new float[] {(float) a.optDouble(0), (float) a.optDouble(1), (float) a.optDouble(2)};
    }

    synchronized byte[] exifBytes() throws IOException {
      requireOpen();
      ensureLoaded();
      return Native.exifBytes(handle);
    }

    synchronized void export(Context ctx, android.net.Uri uri) throws IOException {
      requireOpen();
      ensureLoaded();
      try (ParcelFileDescriptor fd = ctx.getContentResolver().openFileDescriptor(uri, "wt")) {
        if (fd == null) throw new IOException("Cannot open destination");
        Native.exportJpeg(handle, fd.detachFd());
      }
    }

    @Override
    public synchronized void close() {
      if (reconstructedRegionDecoder != null) {
        reconstructedRegionDecoder.recycle();
        reconstructedRegionDecoder = null;
      }
      if (handle != 0) {
        Native.close(handle);
        handle = 0;
      }
    }
  }
}
