package dev.rosper.gallery;

import android.content.*;
import android.content.res.Configuration;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.util.*;
import java.io.*;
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
import java.util.function.Consumer;
import org.json.*;

final class Images {
  private static final int PRIORITY_PREFETCH = 0;
  private static final int PRIORITY_VISIBLE = 1;
  private static final int POOL_SIZE =
      Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
  private static final long DISK_TOUCH_INTERVAL_MS = 60L * 60 * 1000;
  private static final int[] CACHE_BUCKETS = {192, 256, 384, 512, 768};
  private static final Set<String> SLOW_FALLBACK_EXTS =
      Set.of(
          "jp2", "j2k", "j2c", "jpc", "exr", "hdr", "tif", "tiff", "dds", "tga", "qoi", "ff",
          "farbfeld", "pnm", "ppm", "pgm", "pam", "pbm");

  private record CacheKey(Uri uri, long modified, long size, int edge) {
    String diskKey() {
      return uri + "@" + modified + ":" + size + ":" + edge;
    }
  }

  private record DiskEntry(File file, long modified, long size) {}

  private final Context ctx;
  private final File diskDir;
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
                        android.os.Process.THREAD_PRIORITY_BACKGROUND
                            + android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE);
                    task.run();
                  },
                  "rosper-thumb-" + threadId.incrementAndGet()));
  private static final int JXL_POOL_SIZE =
      Runtime.getRuntime().availableProcessors() >= 6
              && Runtime.getRuntime().maxMemory() >= 256L * 1024 * 1024
          ? 2
          : 1;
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
                        android.os.Process.THREAD_PRIORITY_BACKGROUND
                            + android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE);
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
  private final ArrayDeque<Library.Item> waiting = new ArrayDeque<>();
  private final Runnable warmNext = this::warmNext;
  private Future<?> warmJob;
  private int warmEdge;
  private boolean warming;
  private volatile boolean closed;
  private final LruCache<CacheKey, Bitmap> cache =
      new LruCache<>(Math.min(48 * 1024, (int) (Runtime.getRuntime().maxMemory() / 8192))) {
        @Override
        protected int sizeOf(CacheKey k, Bitmap b) {
          return Math.max(1, b.getAllocationByteCount() / 1024);
        }
      };
  private final ComponentCallbacks2 memoryCallbacks =
      new ComponentCallbacks2() {
        @Override
        public void onTrimMemory(int level) {
          if (level >= TRIM_MEMORY_COMPLETE) cache.evictAll();
          else if (level >= TRIM_MEMORY_BACKGROUND) cache.trimToSize(cache.maxSize() / 3);
          else if (level >= TRIM_MEMORY_RUNNING_LOW) cache.trimToSize(cache.maxSize() / 2);
        }

        @Override
        public void onConfigurationChanged(Configuration newConfig) {}

        @Override
        public void onLowMemory() {
          cache.evictAll();
        }
      };

  Images(Context c) {
    ctx = c.getApplicationContext();
    diskDir = new File(ctx.getCacheDir(), "jxl-tiles-v2");
    diskWriter.allowCoreThreadTimeOut(true);
    ctx.registerComponentCallbacks(memoryCallbacks);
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
    diskWriter.shutdown();
    cache.evictAll();
  }

  private ThreadPoolExecutor executorFor(Library.Item item) {
    return item.jxl() ? jxlPool : pool;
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
    if (closed) {
      if (done != null) done.run();
      return;
    }
    boolean queued =
        submitDiskTask(
            () -> {
              if (diskDir.isDirectory()) {
                File[] files = diskDir.listFiles();
                if (files != null) {
                  for (File file : files) file.delete();
                }
              }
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
    if (!essential && pendingDiskSaves.get() >= 32) return false;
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

  private static String keyTag(CacheKey key) {
    return UUID.nameUUIDFromBytes(key.diskKey().getBytes(StandardCharsets.UTF_8)).toString();
  }

  private File diskFile(CacheKey key) {
    return new File(diskDir, uriTag(key.uri()) + "_" + keyTag(key) + ".webp");
  }

  private File legacyDiskFile(CacheKey key) {
    return new File(diskDir, keyTag(key) + ".webp");
  }

  private void purgeDiskTiles(Set<Uri> targets, List<CacheKey> legacyKeys) {
    if (!diskDir.isDirectory()) return;
    for (int i = 0; i < legacyKeys.size(); i++) {
      File legacy = legacyDiskFile(legacyKeys.get(i));
      if (legacy.isFile()) legacy.delete();
    }
    File[] files = diskDir.listFiles();
    if (files == null || files.length == 0) return;
    Set<String> uriTags = new HashSet<>(targets.size() * 2);
    for (Uri uri : targets) uriTags.add(uriTag(uri));
    for (File file : files) {
      String name = file.getName();
      int sep = name.indexOf('_');
      if (sep > 0 && uriTags.contains(name.substring(0, sep))) file.delete();
    }
  }

  @SuppressWarnings("deprecation")
  private static Bitmap.CompressFormat webpFormat() {
    return Build.VERSION.SDK_INT >= 30
        ? Bitmap.CompressFormat.WEBP_LOSSY
        : Bitmap.CompressFormat.WEBP;
  }

  private void saveTile(File path, Bitmap image) {
    if ((!diskDir.isDirectory() && !diskDir.mkdirs()) || path.isFile()) return;
    File temp = null;
    try {
      temp = File.createTempFile("tile", ".tmp", diskDir);
      try (FileOutputStream stream = new FileOutputStream(temp)) {
        if (!image.compress(webpFormat(), 85, stream)) return;
      }
      if (!temp.renameTo(path)) return;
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
      if (bytes > 64L * 1024 * 1024) {
        DiskEntry[] entries = new DiskEntry[files.length];
        for (int i = 0; i < files.length; i++)
          entries[i] = new DiskEntry(files[i], files[i].lastModified(), sizes[i]);
        Arrays.sort(entries, Comparator.comparingLong(DiskEntry::modified));
        for (DiskEntry entry : entries) {
          if (entry.file.delete()) bytes -= entry.size;
          if (bytes <= 56L * 1024 * 1024) break;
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
    ThreadPoolExecutor executor = executorFor(i);
    for (; ; ) {
      DecodeJob existing = inFlight.get(key);
      if (existing != null) {
        RequestHandle joined = existing.tryJoin(done, priority, executor);
        if (joined != null) return joined;
        Bitmap cached = cache.get(key);
        if (cached != null) {
          done.accept(cached);
          return null;
        }
        if (closed) return null;
        continue;
      }
      DecodeJob job = new DecodeJob(key, i, bucket, priority, sequence.incrementAndGet());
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
    }
    if (existing != null) {
      b = BitmapFactory.decodeFile(existing.getPath());
      if (b != null) {
        long now = System.currentTimeMillis();
        if (now - existing.lastModified() > DISK_TOUCH_INTERVAL_MS
            && !closed
            && pendingDiskSaves.get() < 8) {
          File touch = existing;
          submitDiskTask(() -> touch.setLastModified(now), false);
        }
      } else {
        existing.delete();
      }
    }
    boolean fromDisk = b != null;
    if (b == null && isJxl) {
      if (closed || job.cancelled) return null;
      try (Session s = new Session(ctx, i, edge, -2)) {
        b = s.thumbnail();
      } catch (Exception | OutOfMemoryError ex) {
        Log.w("Rosper", "JPEG XL thumbnail decode failed", ex);
      }
    }
    if (b == null && "content".equals(i.uri().getScheme())) {
      if (closed || job.cancelled) return null;
      int requestEdge = i.video() ? edge : Math.min(1280, Math.round(edge * 1.75f));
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
        Bitmap sharper = tileBitmap(i, edge, softwareForDisk);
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
            if (b == null && !closed && !job.cancelled) {
              try (Session session = new Session(ctx, i, edge, -2)) {
                b = session.render(0);
              }
            }
          }
        }
      } catch (Exception | OutOfMemoryError ignored) {
      }
    }
    if (closed) return null;
    if (b != null) {
      if (!job.cancelled) b.prepareToDraw();
      cache.put(key, b);
      if (closed) {
        cache.evictAll();
        return null;
      }
      if (shouldPersistDiskTile(path != null, fromDisk, b.getConfig())) {
        Bitmap toSave = b;
        submitDiskTask(() -> saveTile(path, toSave), false);
      }
    }
    return b;
  }

  private final class DecodeJob implements Runnable, Comparable<DecodeJob> {
    final CacheKey key;
    final Library.Item item;
    final int edge;
    final CancellationSignal signal = new CancellationSignal();
    final ArrayList<RequestHandle> waiters = new ArrayList<>(2);
    volatile int priority;
    volatile long order;
    volatile boolean cancelled;
    volatile boolean finished;

    DecodeJob(CacheKey key, Library.Item item, int edge, int priority, long order) {
      this.key = key;
      this.item = item;
      this.edge = edge;
      this.priority = priority;
      this.order = order;
    }

    @Override
    public int compareTo(DecodeJob other) {
      int p = Integer.compare(other.priority, this.priority);
      if (p != 0) return p;
      return this.priority == PRIORITY_VISIBLE
          ? Long.compare(other.order, this.order)
          : Long.compare(this.order, other.order);
    }

    RequestHandle tryJoin(
        Consumer<Bitmap> done, int requestedPriority, ThreadPoolExecutor executor) {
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

  private Bitmap tileBitmap(Library.Item i, int edge, boolean softwareForDisk) throws IOException {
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
              scale(
                  dec, size, (int) Math.min(4L * edge, ((long) edge * large + small - 1) / small));
            });
    stripGainmap(b);
    return b;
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
    float fit = Math.min((float) width / size.getWidth(), (float) height / size.getHeight());
    int sourceEdge = Math.max(size.getWidth(), size.getHeight());
    float ratio = Math.min(fit * 1.35f, 4096f / sourceEdge);
    int sample = viewerSampleSize(sourceEdge, ratio);
    if (sample > 1) {
      decoder.setTargetSampleSize(sample);
      return;
    }
    scale(decoder, size, Math.min(4096, Math.max(1, Math.round(sourceEdge * ratio))));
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
    private float[] gmMin, gmMax, gmGamma, gmSdr, gmHdr;
    private float gmDisplayMin, gmDisplayMax;
    private boolean gmParsed;

    private static ParcelFileDescriptor openSessionFd(Context ctx, Uri uri) throws IOException {
      ContentResolver resolver = ctx.getContentResolver();
      Uri original = Library.originalContentUri(ctx, uri);
      if (!Objects.equals(original, uri)) {
        try {
          ParcelFileDescriptor fd = resolver.openFileDescriptor(original, "r");
          if (fd != null) return fd;
        } catch (SecurityException
            | UnsupportedOperationException
            | IllegalArgumentException ignored) {
          // Fall back to standard URI when provider rejects requireOriginal.
        }
      }
      return resolver.openFileDescriptor(uri, "r");
    }

    Session(Context ctx, Library.Item i, int edge, int display) throws Exception {
      Native.configureJxlBudget(ctx);
      try (ParcelFileDescriptor fd = openSessionFd(ctx, i.uri())) {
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

    private void requireOpen() throws IOException {
      if (handle == 0) throw new IOException("Image session is closed");
    }

    synchronized Bitmap thumbnail() throws IOException {
      requireOpen();
      int reduction =
          w > 0 && h > 0 ? Math.min(info.optInt("width") / w, info.optInt("height") / h) : 0;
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
          if (sampled != null) {
            if (sampled.getWidth() == w && sampled.getHeight() == h) return sampled;
            Bitmap scaled = Bitmap.createScaledBitmap(sampled, w, h, true);
            if (scaled != sampled) sampled.recycle();
            return scaled;
          }
        }
      }
      return render(0);
    }

    synchronized Bitmap detail(Rect area, int width, int height) throws IOException {
      requireOpen();
      Bitmap b = Bitmap.createBitmap(width, height, config, true, color);
      Native.region(handle, area.left, area.top, area.width(), area.height(), width, height, b);
      return b;
    }

    synchronized Bitmap render(int index) throws IOException {
      return render(index, null);
    }

    synchronized Bitmap render(int index, Bitmap reuse) throws IOException {
      requireOpen();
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
      return Native.exifBytes(handle);
    }

    synchronized void export(Context ctx, android.net.Uri uri) throws IOException {
      requireOpen();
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
