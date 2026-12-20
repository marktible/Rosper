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
  private final Set<String> knownDiskTiles = ConcurrentHashMap.newKeySet();
  private final Object jxlRetryLock = new Object();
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
    submitDiskTask(this::indexDiskCache, true);
  }

  private void indexDiskCache() {
    if (!diskDir.isDirectory()) return;
    String[] names = diskDir.list();
    if (names == null) return;
    for (int i = 0; i < names.length; i++) {
      String name = names[i];
      if (name != null && name.endsWith(".webp")) knownDiskTiles.add(name);
    }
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
    if (closed) {
      if (done != null) done.run();
      return;
    }
    boolean queued =
        submitDiskTask(
            () -> {
              knownDiskTiles.clear();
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
    }
    if (existing != null) {
      b = BitmapFactory.decodeFile(existing.getPath());
      if (b != null) {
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
      } catch (Exception | OutOfMemoryError ex) {
        Log.w("Rosper", "JPEG XL thumbnail decode failed, retrying", ex);
      }
      if (b == null && !closed && !job.cancelled) {
        // One serialized retry with a dedicated per-session budget (-3) recovers from transient
        // AllocTracker contention or Modular+squeeze images needing extra temporary planes.
        synchronized (jxlRetryLock) {
          if (closed || job.cancelled) return null;
          try (Session s = new Session(ctx, i, edge, -3)) {
            b = s.render(0);
          } catch (Exception | OutOfMemoryError ex) {
            Log.w("Rosper", "JPEG XL thumbnail retry failed", ex);
          }
        }
      }
    }
    if (b == null && !isJxl && "content".equals(i.uri().getScheme())) {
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
    private final int w, h, srcW, srcH, orientation, previewW, previewH;
    private final boolean wide;
    private boolean reconstruct;
    private boolean pendingProgressive;
    private final Bitmap.Config config;
    private final ColorSpace color;
    int channel = -1;
    long delay;
    private Bitmap gainmapBitmap;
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

    synchronized Bitmap detail(Rect area, int width, int height) throws IOException {
      requireOpen();
      ensureLoaded();
      if (area == null || srcW <= 0 || srcH <= 0) throw new IOException("Invalid detail region");
      int left = Math.max(0, Math.min(srcW - 1, area.left));
      int top = Math.max(0, Math.min(srcH - 1, area.top));
      int right = Math.max(left + 1, Math.min(srcW, area.right));
      int bottom = Math.max(top + 1, Math.min(srcH, area.bottom));
      int cw = right - left;
      int ch = bottom - top;
      float requestedScale = Math.min((float) width / cw, (float) height / ch);
      int[] out = fitDetailOutputSize(cw, ch, requestedScale, 4096);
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
      if (handle != 0) {
        Native.close(handle);
        handle = 0;
      }
    }
  }
}
