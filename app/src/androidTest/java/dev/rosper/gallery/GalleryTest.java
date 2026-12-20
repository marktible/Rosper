package dev.rosper.gallery;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.viewpager2.widget.ViewPager2;
import java.io.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class GalleryTest {
  private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

  private Library.Item asset(String name) throws Exception {
    File f = new File(context.getCacheDir(), new File(name).getName());
    try (InputStream in =
            InstrumentationRegistry.getInstrumentation().getContext().getAssets().open(name);
        OutputStream out = new FileOutputStream(f)) {
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }
    boolean video = name.endsWith(".mp4");
    String mime =
        video
            ? "video/mp4"
            : name.endsWith(".png")
                ? "image/png"
                : name.endsWith(".jxl") ? "image/jxl" : "image/jpeg";
    return new Library.Item(Uri.fromFile(f), name, mime, "Test/", 0, f.length(), 0, video);
  }

  @Test
  public void nativeBitmapFramesAndAlpha() throws Exception {
    try (Images.Session s = new Images.Session(context, asset("animation.jxl"), 16, 0)) {
      assertEquals(2, s.info.getInt("frames"));
      Bitmap red = s.render(0);
      assertEquals(100, s.delay);
      assertEquals(Color.RED, red.getPixel(0, 0));
      assertEquals(Color.BLUE, s.render(1).getPixel(0, 0));
      assertEquals(250, s.delay);
    }
    try (Images.Session s = new Images.Session(context, asset("alpha.jxl"), 16, 0)) {
      assertEquals(128, Color.alpha(s.render(0).getPixel(1, 0)));
      s.channel = 0;
      assertEquals(Color.rgb(128, 128, 128), s.render(0).getPixel(1, 0));
    }
    try (Images.Session s = new Images.Session(context, asset("pq.jxl"), 16, 1)) {
      assertEquals(Bitmap.Config.RGBA_F16, s.render(0).getConfig());
    }
  }

  private static View described(View v, String label) {
    if (v.getVisibility() != View.VISIBLE) return null;
    if (label.contentEquals(v.getContentDescription() == null ? "" : v.getContentDescription()))
      return v;
    if (v instanceof android.widget.TextView t && label.contentEquals(t.getText())) return v;
    if (v instanceof androidx.media3.ui.PlayerView && label.equals("Video player")) return v;
    if (v instanceof ViewGroup group)
      for (int i = 0; i < group.getChildCount(); i++) {
        View match = described(group.getChildAt(i), label);
        if (match != null) return match;
      }
    return null;
  }

  @Test
  public void fullResolutionDetailReadsTheRequestedPixels() throws Exception {
    try (Images.Session session = new Images.Session(context, asset("bands.jxl"), 180, 0)) {
      Bitmap tile = session.detail(new android.graphics.Rect(916, 63, 920, 67), 4, 4);
      assertEquals(Color.GREEN, tile.getPixel(0, 0));
      assertEquals(Color.BLUE, tile.getPixel(3, 0));
      assertEquals(Color.RED, tile.getPixel(0, 3));
      assertEquals(Color.GREEN, tile.getPixel(3, 3));
      assertTrue(hasLightPixel(session.render(0)));
    }
  }

  @Test
  public void viewerDisplaysJxlAndRetainsFavoriteAcrossRecreation() throws Exception {
    var item = asset("alpha.jxl");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(
          a -> {
            if (a.isFavorite(item)) a.toggleFavorite(item);
            a.open(new Library.Stack(List.of(item), null));
            assertTrue(described(a.getWindow().getDecorView(), "Add to favorites").performClick());
          });
      AtomicBoolean loaded = new AtomicBoolean();
      for (int i = 0; i < 120 && !loaded.get(); i++) {
        activity.onActivity(
            a -> {
              View v = described(a.getWindow().getDecorView(), "Photo");
              loaded.set(v instanceof ZoomImage z && z.getDrawable() != null);
            });
        if (!loaded.get()) Thread.sleep(250);
      }
      assertTrue("JPEG XL reached the viewer", loaded.get());
      activity.onActivity(MainActivity::closeViewer);
      activity.recreate();
      activity.onActivity(
          a -> {
            assertTrue(a.isFavorite(item));
            a.toggleFavorite(item);
          });
    }
  }

  @Test
  public void embeddedMotionAndStandaloneVideoReachThePlayer() throws Exception {
    var motion = asset("motion.jpg");
    var clip = asset("clip.mp4");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      for (var item : List.of(motion, clip)) {
        activity.onActivity(a -> a.open(new Library.Stack(List.of(item), null)));
        AtomicBoolean ready = new AtomicBoolean();
        AtomicBoolean started = new AtomicBoolean();
        for (int i = 0; i < 160 && !ready.get(); i++) {
          activity.onActivity(
              a -> {
                View root = a.getWindow().getDecorView();
                View play = described(root, "Play live");
                if (play != null && started.compareAndSet(false, true)) play.performClick();
                View v = described(root, "Video player");
                if (v instanceof androidx.media3.ui.PlayerView player
                    && player.getPlayer() != null) {
                  var p = player.getPlayer();
                  p.pause();
                  assertNull(p.getPlayerError());
                  ready.set(
                      p.getPlaybackState() == androidx.media3.common.Player.STATE_READY
                          && p.getDuration() > 3000);
                }
              });
          if (!ready.get()) Thread.sleep(250);
        }
        assertTrue(item.name() + " reached ready state", ready.get());
      }
    }
  }

  private static void await(
      ActivityScenario<MainActivity> activity, java.util.function.Predicate<MainActivity> condition)
      throws Exception {
    long deadline = android.os.SystemClock.elapsedRealtime() + 120000;
    AtomicBoolean ok = new AtomicBoolean();
    do {
      activity.onActivity(a -> ok.set(condition.test(a)));
      if (ok.get()) return;
      Thread.sleep(100);
    } while (android.os.SystemClock.elapsedRealtime() < deadline);
    fail("Viewer did not reach expected state");
  }

  private List<String> sampleNames(String fixture, boolean jxl) throws IOException {
    List<String> names = new java.util.ArrayList<>(List.of(fixture));
    for (String s :
        InstrumentationRegistry.getInstrumentation().getContext().getAssets().list("samples"))
      if (s.endsWith(".jxl") == jxl) names.add("samples/" + s);
    return names;
  }

  @Test
  public void jpegXlGridDrawsCompleteThumbnails() throws Exception {
    Images images = new Images(context);
    try {
      for (String name : sampleNames("alpha.jxl", true)) {
        var item = asset(name);
        var result = new java.util.concurrent.CompletableFuture<Bitmap>();
        images.thumbnail(item, 180, result::complete);
        // Whole-CPU software emulation can take several minutes for a camera-sized frame.
        Bitmap bitmap = result.get(8, java.util.concurrent.TimeUnit.MINUTES);
        assertNotNull("Decoder returned no thumbnail for " + name, bitmap);
        assertTrue(name, hasLightPixel(bitmap));
      }
    } finally {
      images.close();
    }
  }

  @Test
  public void fullscreenDrawsPhotoPixels() throws Exception {
    List<String> names = sampleNames("original.jpg", false);
    names.add("alpha.jxl");
    for (String actual :
        InstrumentationRegistry.getInstrumentation().getContext().getAssets().list("samples"))
      if (actual.equals("actual.jxl")) names.add("samples/" + actual);
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      for (String name : names) {
        var item = asset(name);
        activity.onActivity(a -> a.open(new Library.Stack(List.of(item), null)));
        await(
            activity,
            a -> {
              View v = described(a.getWindow().getDecorView(), "Photo");
              return v instanceof ZoomImage z
                  && z.getDrawable() != null
                  && z.getAlpha() > .99f
                  && z.getWidth() > 0;
            });
        Bitmap shot = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        java.util.concurrent.LinkedBlockingQueue<Integer> copied =
            new java.util.concurrent.LinkedBlockingQueue<>();
        activity.onActivity(
            a -> {
              ZoomImage v = (ZoomImage) described(a.getWindow().getDecorView(), "Photo");
              assertEquals("Drawable alpha for " + name, 255, v.getImageAlpha());
              int[] loc = new int[2];
              v.getLocationInWindow(loc);
              android.view.PixelCopy.request(
                  a.getWindow(),
                  new android.graphics.Rect(
                      loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight()),
                  shot,
                  copied::offer,
                  new android.os.Handler(android.os.Looper.getMainLooper()));
            });
        assertEquals(
            Integer.valueOf(android.view.PixelCopy.SUCCESS),
            copied.poll(15, java.util.concurrent.TimeUnit.SECONDS));
        int[] surface = new int[1];
        activity.onActivity(a -> surface[0] = a.color(R.color.surface));
        assertTrue("Rendered pixels for " + name, hasPhotoPixels(shot, surface[0]));
      }
    }
  }

  private static boolean hasPhotoPixels(Bitmap shot, int surface) {
    for (int y = shot.getHeight() / 4; y < shot.getHeight() * 3 / 4; y++) {
      for (int x = shot.getWidth() / 4; x < shot.getWidth() * 3 / 4; x++) {
        int pixel = shot.getPixel(x, y);
        int difference =
            Math.abs(Color.red(pixel) - Color.red(surface))
                + Math.abs(Color.green(pixel) - Color.green(surface))
                + Math.abs(Color.blue(pixel) - Color.blue(surface));
        if (difference > 72) return true;
      }
    }
    return false;
  }

  private static boolean hasLightPixel(Bitmap bitmap) {
    for (int y = 0; y < bitmap.getHeight(); y++)
      for (int x = 0; x < bitmap.getWidth(); x++) {
        int c = bitmap.getPixel(x, y);
        if (Color.alpha(c) > 0
            && Math.max(Color.red(c), Math.max(Color.green(c), Color.blue(c))) > 48) return true;
      }
    return false;
  }

  private static android.view.accessibility.AccessibilityNodeInfo accessible(
      java.util.function.Predicate<android.view.accessibility.AccessibilityNodeInfo> matches)
      throws Exception {
    var ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
    long stop = android.os.SystemClock.elapsedRealtime() + 45000;
    do {
      var nodes = new java.util.ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>();
      var root = ui.getRootInActiveWindow();
      if (root != null) nodes.add(root);
      while (!nodes.isEmpty()) {
        var node = nodes.remove();
        if (matches.test(node)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
          var child = node.getChild(i);
          if (child != null) nodes.add(child);
        }
      }
      Thread.sleep(200);
    } while (android.os.SystemClock.elapsedRealtime() < stop);
    throw new AssertionError("Expected Android action was not visible");
  }

  private static void tapAccessible(android.view.accessibility.AccessibilityNodeInfo node) {
    while (!node.isClickable() && node.getParent() != null) node = node.getParent();
    assertTrue(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK));
  }

  @Test
  public void longPressSharesAndTrashRestoresBeforePermanentDeletion() throws Exception {
    org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30);
    var resolver = context.getContentResolver();
    String name = "Rosper-test-" + java.util.UUID.randomUUID() + ".jpg";
    var uri = addSearchFixture(name, "original.jpg", false);
    String label = name + " ";
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(activity, a -> described(a.getWindow().getDecorView(), label) != null);
      activity.onActivity(
          a -> assertTrue(described(a.getWindow().getDecorView(), label).performLongClick()));
      var instrumentation = InstrumentationRegistry.getInstrumentation();
      var shareMonitor =
          instrumentation.addMonitor(
              new android.content.IntentFilter(android.content.Intent.ACTION_CHOOSER), null, true);
      try {
        activity.onActivity(
            a -> {
              assertNotNull(described(a.getWindow().getDecorView(), "1 selected"));
              click(a, "Share");
              click(a, "Favorite selected items");
            });
        assertEquals("Share launched Android's chooser", 1, shareMonitor.getHits());
      } finally {
        instrumentation.removeMonitor(shareMonitor);
      }
      activity.onActivity(a -> click(a, label));
      await(activity, a -> photo(a) != null);
      activity.onActivity(a -> click(a, "Move to Trash"));
      confirmMediaOperation(false);
      await(activity, MainActivity::hasWindowFocus);
      assertEquals(0, trashState(uri));
      activity.onActivity(a -> click(a, "Move to Trash"));
      confirmMediaOperation(true);
      await(
          activity,
          a -> photo(a) == null && described(a.getWindow().getDecorView(), label) == null);
      assertEquals(1, trashState(uri));

      openFromOptions(activity, "Trash");
      await(activity, a -> described(a.getWindow().getDecorView(), label) != null);
      activity.recreate();
      await(activity, a -> a.inTrash() && described(a.getWindow().getDecorView(), label) != null);
      activity.onActivity(a -> click(a, label));
      await(activity, a -> photo(a) != null && photo(a).getDrawable() != null);
      activity.onActivity(a -> click(a, "Restore"));
      confirmMediaOperation(true);
      await(
          activity,
          a -> photo(a) == null && described(a.getWindow().getDecorView(), label) == null);
      assertEquals(0, trashState(uri));

      activity.onActivity(a -> click(a, "Back to library"));
      await(activity, a -> described(a.getWindow().getDecorView(), label) != null);
      activity.onActivity(a -> a.findViewById(R.id.favorites).performClick());
      await(activity, a -> a.findViewById(R.id.favorites).isSelected() && activePage(a) != null);
      activity.onActivity(a -> click(a, label));
      await(activity, a -> photo(a) != null);
      activity.onActivity(a -> click(a, "Move to Trash"));
      confirmMediaOperation(true);
      await(
          activity,
          a -> photo(a) == null && described(a.getWindow().getDecorView(), label) == null);
      openFromOptions(activity, "Trash");
      await(activity, a -> described(a.getWindow().getDecorView(), label) != null);
      activity.onActivity(a -> click(a, label));
      await(activity, a -> photo(a) != null);
      activity.onActivity(a -> click(a, "Delete permanently"));
      confirmMediaOperation(true);
      await(
          activity,
          a -> photo(a) == null && described(a.getWindow().getDecorView(), label) == null);
      assertEquals(-1, trashState(uri));
    } finally {
      if (trashState(uri) != -1) resolver.delete(uri, null, null);
    }
  }

  @Test
  public void trashAndRestoreMultipleMediaFromTheGrid() throws Exception {
    org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30);
    String prefix = "Rosper-trash-" + System.nanoTime();
    var photo = addSearchFixture(prefix + ".jpg", "original.jpg", false);
    var video = addSearchFixture(prefix + "-video.mp4", "clip.mp4", true);
    String photoLabel = prefix + ".jpg ", videoLabel = prefix + "-video.mp4 ▶  Video";
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      selectItems(activity, photoLabel, videoLabel);
      activity.onActivity(a -> click(a, "Move to Trash"));
      confirmMediaOperation(true);
      await(
          activity,
          a -> !a.selecting() && described(a.getWindow().getDecorView(), photoLabel) == null);
      assertEquals(1, trashState(photo));
      assertEquals(1, trashState(video));
      openFromOptions(activity, "Trash");
      await(activity, a -> described(a.getWindow().getDecorView(), videoLabel) != null);
      activity.onActivity(a -> click(a, videoLabel));
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Video player")
                      instanceof androidx.media3.ui.PlayerView player
                  && player.getPlayer() != null
                  && player.getPlayer().isPlaying());
      activity.onActivity(a -> a.getOnBackPressedDispatcher().onBackPressed());
      await(activity, a -> described(a.getWindow().getDecorView(), "Restore") == null);
      selectItems(activity, photoLabel, videoLabel);
      activity.onActivity(a -> click(a, "Restore"));
      confirmMediaOperation(true);
      await(
          activity,
          a -> !a.selecting() && described(a.getWindow().getDecorView(), photoLabel) == null);
      assertEquals(0, trashState(photo));
      assertEquals(0, trashState(video));
    } finally {
      context.getContentResolver().delete(photo, null, null);
      context.getContentResolver().delete(video, null, null);
    }
  }

  @Test
  public void trashDeleteAllPermanentlyRemovesEverything() throws Exception {
    org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30);
    String prefix = "Rosper-delete-all-" + System.nanoTime();
    var photo = addSearchFixture(prefix + ".jpg", "original.jpg", false);
    var video = addSearchFixture(prefix + "-video.mp4", "clip.mp4", true);
    String photoLabel = prefix + ".jpg ", videoLabel = prefix + "-video.mp4 ▶  Video";
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      selectItems(activity, photoLabel, videoLabel);
      activity.onActivity(a -> click(a, "Move to Trash"));
      confirmMediaOperation(true);
      await(activity, a -> !a.selecting());
      assertEquals(1, trashState(photo));
      assertEquals(1, trashState(video));

      openFromOptions(activity, "Trash");
      await(activity, a -> described(a.getWindow().getDecorView(), photoLabel) != null);
      activity.onActivity(a -> click(a, "Delete all from Trash"));
      await(
          activity,
          a -> described(a.getWindow().getDecorView(), "Delete all from Trash?") != null);
      activity.onActivity(a -> click(a, "Delete all"));
      confirmMediaOperation(true);
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), photoLabel) == null
                  && described(a.getWindow().getDecorView(), videoLabel) == null);
      assertEquals(-1, trashState(photo));
      assertEquals(-1, trashState(video));
    } finally {
      context.getContentResolver().delete(photo, null, null);
      context.getContentResolver().delete(video, null, null);
    }
  }

  @Test
  public void trashAutoDeletePreferenceAndExpiredItems() throws Exception {
    org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30);
    var appearance = context.getSharedPreferences("appearance", 0);
    var trashPrefs = context.getSharedPreferences("trash", 0);
    int priorDays = appearance.getInt("trashAutoDelete", -1);
    String priorSeen = trashPrefs.getString("seen", null);
    String prefix = "Rosper-expired-trash-" + System.nanoTime();
    var photo = addSearchFixture(prefix + ".jpg", "original.jpg", false);
    String label = prefix + ".jpg ";
    appearance.edit().putInt("trashAutoDelete", 1).commit();
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      openFromOptions(activity, "Settings");
      await(activity, GalleryTest::settingsOpen);
      openSettingsCategory(activity, "Library & storage", "View Trash");
      activity.onActivity(
          a -> {
            assertEquals(1, a.settings.trashDays());
            var scroll = findScrollView(a.getWindow().getDecorView());
            assertNotNull(scroll);
            scroll.scrollTo(0, scroll.getChildAt(0).getHeight());
          });
      Thread.sleep(300);
      tapText("Auto-delete after");
      tapText("7 days");
      await(activity, a -> a.settings.trashDays() == 7);
      activity.recreate();
      await(activity, a -> described(a.getWindow().getDecorView(), "Auto-delete after") != null);
      activity.onActivity(a -> assertEquals(7, a.settings.trashDays()));
      appearance.edit().putInt("trashAutoDelete", 1).commit();

      activity.onActivity(a -> a.getOnBackPressedDispatcher().onBackPressed());
      await(activity, a -> described(a.getWindow().getDecorView(), "Library & storage") != null);
      activity.onActivity(a -> a.getOnBackPressedDispatcher().onBackPressed());
      await(activity, a -> !settingsOpen(a));
      await(activity, a -> described(a.getWindow().getDecorView(), label) != null);
      activity.onActivity(
          a -> {
            assertTrue(described(a.getWindow().getDecorView(), label).performLongClick());
            click(a, "Move to Trash");
          });
      confirmMediaOperation(true);
      await(activity, a -> !a.selecting() && described(a.getWindow().getDecorView(), label) == null);
      assertEquals(1, trashState(photo));

      var seen = new org.json.JSONObject();
      if (priorSeen != null) {
        try {
          seen = new org.json.JSONObject(priorSeen);
        } catch (org.json.JSONException ignored) {
          /* Replace a damaged test value. */
        }
      }
      seen.put(photo.toString(), System.currentTimeMillis() - 2 * 24L * 60 * 60 * 1000);
      trashPrefs.edit().putString("seen", seen.toString()).commit();

      openFromOptions(activity, "Trash");
      await(
          activity,
          a -> described(a.getWindow().getDecorView(), "Delete expired items?") != null);
      activity.onActivity(a -> click(a, "Delete"));
      confirmMediaOperation(true);
      await(activity, a -> described(a.getWindow().getDecorView(), label) == null);
      assertEquals(-1, trashState(photo));
    } finally {
      var edit = appearance.edit().remove("trashAutoDelete");
      if (priorDays >= 0) edit.putInt("trashAutoDelete", priorDays);
      edit.commit();
      if (priorSeen == null) trashPrefs.edit().remove("seen").commit();
      else trashPrefs.edit().putString("seen", priorSeen).commit();
      context.getContentResolver().delete(photo, null, null);
    }
  }

  private static androidx.core.widget.NestedScrollView findScrollView(View view) {
    if (view.getVisibility() != View.VISIBLE) return null;
    if (view instanceof androidx.core.widget.NestedScrollView scroll) return scroll;
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        var found = findScrollView(group.getChildAt(i));
        if (found != null) return found;
      }
    }
    return null;
  }

  private static void openSettingsCategory(
      ActivityScenario<MainActivity> activity, String categoryTitle, String expectedRow)
      throws Exception {
    await(activity, a -> described(a.getWindow().getDecorView(), categoryTitle) != null);
    tapText(categoryTitle);
    await(activity, a -> described(a.getWindow().getDecorView(), expectedRow) != null);
  }

  @Test
  public void selectingKeepsTheGridPositionAndExistingThumbnails() throws Exception {
    String prefix = "Rosper-stable-selection-" + System.nanoTime();
    var first = addSearchFixture(prefix + "-first.jpg", "original.jpg", false);
    var second = addSearchFixture(prefix + "-second.jpg", "original.jpg", false);
    String one = prefix + "-first.jpg ", two = prefix + "-second.jpg ";
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(
          activity,
          a -> {
            var firstTile = described(a.getWindow().getDecorView(), one);
            var secondTile = described(a.getWindow().getDecorView(), two);
            return firstTile != null
                && secondTile != null
                && tileImage(firstTile).getDrawable() != null
                && tileImage(secondTile).getDrawable() != null;
          });
      var y = new int[2];
      var thumb = new android.graphics.drawable.Drawable[1];
      var tile = new View[1];
      activity.onActivity(
          a -> {
            tile[0] = described(a.getWindow().getDecorView(), one);
            tile[0].getLocationInWindow(y);
            thumb[0] = tileImage(tile[0]).getDrawable();
            assertTrue(tile[0].performLongClick());
            click(a, two);
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "2 selected") != null);
      activity.onActivity(
          a -> {
            var selected = described(a.getWindow().getDecorView(), one);
            assertSame(tile[0], selected);
            assertSame(thumb[0], tileImage(selected).getDrawable());
            var position = new int[2];
            selected.getLocationInWindow(position);
            assertArrayEquals(y, position);
            assertTrue(selected.isSelected());
            click(a, "Clear selection");
            assertFalse(selected.isSelected());
            assertSame(thumb[0], tileImage(selected).getDrawable());
          });
    } finally {
      context.getContentResolver().delete(first, null, null);
      context.getContentResolver().delete(second, null, null);
    }
  }

  private static android.widget.ImageView tileImage(View tile) {
    return (android.widget.ImageView) ((ViewGroup) ((ViewGroup) tile).getChildAt(0)).getChildAt(0);
  }

  @Test
  public void burstRemovalSupportsChoosingFramesAndSelectingTheWholeBurst() throws Exception {
    org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 30);
    String prefix = "Rosper-frame-choice-" + System.nanoTime() + "_BURST";
    String cover = prefix + "001_COVER.jpg", two = prefix + "002.jpg";
    String three = prefix + "003.jpg", four = prefix + "004.jpg";
    var uris = new java.util.ArrayList<Uri>();
    try {
      for (String name : List.of(cover, two, three, four))
        uris.add(addSearchFixture(name, "original.jpg", false));
      try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
        String fourFrames = cover + " Burst · 4", twoFrames = cover + " Burst · 2";
        await(activity, a -> described(a.getWindow().getDecorView(), fourFrames) != null);
        activity.onActivity(
            a -> {
              assertTrue(described(a.getWindow().getDecorView(), fourFrames).performLongClick());
              click(a, "Move to Trash");
            });
        tapText("Select all");
        tapText("Clear all");
        tapText(two);
        tapText(three);
        tapText("Continue");
        confirmMediaOperation(true);
        await(activity, a -> described(a.getWindow().getDecorView(), twoFrames) != null);
        assertEquals(0, trashState(uris.get(0)));
        assertEquals(1, trashState(uris.get(1)));
        assertEquals(1, trashState(uris.get(2)));
        assertEquals(0, trashState(uris.get(3)));
        activity.onActivity(a -> click(a, twoFrames));
        await(activity, a -> photo(a) != null);
        activity.onActivity(
            a -> {
              click(a, "Burst frame 2 of 2");
              click(a, "Move to Trash");
            });
        var current =
            accessible(
                n -> n.isCheckable() && four.contentEquals(n.getText() == null ? "" : n.getText()));
        assertTrue(current.isChecked());
        tapText("Select all");
        tapText("Continue");
        confirmMediaOperation(true);
        await(
            activity,
            a -> photo(a) == null && described(a.getWindow().getDecorView(), twoFrames) == null);
        for (Uri uri : uris) assertEquals(1, trashState(uri));
      }
    } finally {
      for (Uri uri : uris) context.getContentResolver().delete(uri, null, null);
    }
  }

  private static void click(MainActivity a, String label) {
    View view = described(a.getWindow().getDecorView(), label);
    assertNotNull(label, view);
    assertTrue(label, view.performClick());
  }

  private static void openFromOptions(ActivityScenario<MainActivity> activity, String page)
      throws Exception {
    activity.onActivity(a -> click(a, "Library options"));
    tapText(page);
  }

  private static void selectItems(
      ActivityScenario<MainActivity> activity, String first, String second) throws Exception {
    await(
        activity,
        a ->
            described(a.getWindow().getDecorView(), first) != null
                && described(a.getWindow().getDecorView(), second) != null);
    activity.onActivity(
        a -> {
          assertTrue(described(a.getWindow().getDecorView(), first).performLongClick());
          click(a, second);
          assertNotNull(described(a.getWindow().getDecorView(), "2 selected"));
        });
  }

  private static void confirmMediaOperation(boolean confirm) throws Exception {
    var ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
    var service = ui.getServiceInfo();
    service.flags |= android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
    ui.setServiceInfo(service);
    String button = confirm ? "android:id/button1" : "android:id/button2";
    tapAccessible(accessible(node -> button.equals(node.getViewIdResourceName())));
  }

  private int trashState(Uri uri) {
    var args = new android.os.Bundle();
    args.putInt(
        android.provider.MediaStore.QUERY_ARG_MATCH_TRASHED,
        android.provider.MediaStore.MATCH_INCLUDE);
    try (var cursor =
        context.getContentResolver().query(uri, new String[] {"is_trashed"}, args, null)) {
      return cursor != null && cursor.moveToFirst() ? cursor.getInt(0) : -1;
    }
  }

  @Test
  public void multipleSelectionSharesOnlyTheChosenItems() throws Exception {
    var pic = asset("original.jpg");
    var movie = asset("clip.mp4");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(
          a -> {
            a.toggleSelection(pic);
            a.toggleSelection(movie);
            assertTrue(a.selected(pic));
            assertTrue(a.selected(movie));
            assertNotNull(described(a.getWindow().getDecorView(), "2 selected"));
            android.content.Intent chooser = MainActivity.shareIntent(List.of(pic, movie));
            android.content.Intent send =
                chooser.getParcelableExtra(android.content.Intent.EXTRA_INTENT);
            assertEquals(android.content.Intent.ACTION_SEND_MULTIPLE, send.getAction());
            assertEquals(
                List.of(pic.uri(), movie.uri()),
                send.getParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM));
            assertEquals(2, send.getClipData().getItemCount());
            a.toggleSelection(movie);
            assertFalse(a.selected(movie));
            assertTrue(described(a.getWindow().getDecorView(), "Clear selection").performClick());
            assertFalse(a.selecting());
          });
    }
  }

  @Test
  public void gridSwipesSwitchTabs() throws Exception {
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      for (int tabId : new int[] {R.id.albums, R.id.favorites, R.id.albums, R.id.photos}) {
        await(
            activity,
            a ->
                pager(a).getScrollState() == ViewPager2.SCROLL_STATE_IDLE && activePage(a) != null);
        activity.onActivity(
            a -> {
              ViewPager2 stage = pager(a);
              boolean forward =
                  tabId == R.id.favorites && a.findViewById(R.id.albums).isSelected()
                      || a.findViewById(R.id.photos).isSelected();
              long now = android.os.SystemClock.uptimeMillis();
              motion(
                  stage,
                  now,
                  now,
                  MotionEvent.ACTION_DOWN,
                  stage.getWidth() * .5f,
                  stage.getHeight() * .35f);
              motion(
                  stage,
                  now,
                  now + 80,
                  MotionEvent.ACTION_MOVE,
                  stage.getWidth() * (forward ? .4f : .6f),
                  stage.getHeight() * .35f);
              motion(
                  stage,
                  now,
                  now + 160,
                  MotionEvent.ACTION_MOVE,
                  stage.getWidth() * (forward ? .2f : .8f),
                  stage.getHeight() * .35f);
              var strip = (RecyclerView) stage.getChildAt(0);
              assertEquals(ViewPager2.SCROLL_STATE_DRAGGING, stage.getScrollState());
              var incoming =
                  strip.findViewHolderForAdapterPosition(
                          stage.getCurrentItem() + (forward ? 1 : -1))
                      .itemView;
              assertTrue(Math.abs(incoming.getLeft()) < stage.getWidth());
              motion(
                  stage,
                  now,
                  now + 190,
                  MotionEvent.ACTION_MOVE,
                  stage.getWidth() * (forward ? .06f : .94f),
                  stage.getHeight() * .35f);
              motion(
                  stage,
                  now,
                  now + 200,
                  MotionEvent.ACTION_UP,
                  stage.getWidth() * (forward ? .04f : .96f),
                  stage.getHeight() * .35f);
            });
        await(activity, a -> a.<View>findViewById(tabId).isSelected());
      }
    }
  }

  private static ViewPager2 pager(MainActivity a) {
    return findPager(a.findViewById(android.R.id.content));
  }

  private static ViewPager2 findPager(View view) {
    if (view instanceof ViewPager2 stage) return stage;
    if (view instanceof ViewGroup group)
      for (int i = 0; i < group.getChildCount(); i++) {
        var stage = findPager(group.getChildAt(i));
        if (stage != null) return stage;
      }
    return null;
  }

  private static ViewGroup activePage(MainActivity a) {
    var pager = pager(a);
    var holder =
        ((RecyclerView) pager.getChildAt(0))
            .findViewHolderForAdapterPosition(pager.getCurrentItem());
    return holder == null ? null : (ViewGroup) ((ViewGroup) holder.itemView).getChildAt(0);
  }

  @Test
  public void scrollingMovesTheCompactHeaderOffscreen() throws Exception {
    var stack = new Library.Stack(List.of(asset("original.jpg")), null);
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(
          activity,
          a -> {
            var stage = pager(a);
            return activePage(a) != null
                && stage.getHeight() > 0
                && described(a.getWindow().getDecorView(), "Reading library…") == null;
          });
      activity.onActivity(
          a -> {
            galleryTimeline(a).show(java.util.Collections.nCopies(90, stack), false);
          });
      await(activity, a -> galleryTimeline(a).view.canScrollVertically(1));
      activity.onActivity(a -> dragStage(pager(a), 0, -.33f));
      await(
          activity,
          a -> {
            ViewPager2 stage = pager(a);
            var header =
                (com.google.android.material.appbar.AppBarLayout)
                    ((ViewGroup) stage.getParent()).getChildAt(0);
            return header.getBottom() == 0;
          });
    }
  }

  @Test
  public void rightEdgeHandleJumpsAndFadesAfterRelease() throws Exception {
    var stack = new Library.Stack(List.of(asset("original.jpg")), null);
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(activity, a -> described(a.getWindow().getDecorView(), "Reading library…") == null);
      activity.onActivity(
          a -> {
            galleryTimeline(a).show(java.util.Collections.nCopies(300, stack), false);
          });
      await(activity, a -> galleryTimeline(a).view.canScrollVertically(1));
      activity.onActivity(a -> dragStage(pager(a), 0, -.24f));
      await(
          activity,
          a -> described(a.getWindow().getDecorView(), "Scroll through gallery").getAlpha() > .95f);
      activity.onActivity(
          a -> {
            View handle = described(a.getWindow().getDecorView(), "Scroll through gallery");
            ViewGroup coordinator = (ViewGroup) handle.getParent();
            float x = handle.getRight() - a.dp(7);
            float y = handle.getSystemGestureExclusionRects().get(0).centerY() + handle.getTop();
            long now = android.os.SystemClock.uptimeMillis();
            motion(coordinator, now, now, MotionEvent.ACTION_DOWN, x, y);
            motion(
                coordinator,
                now,
                now + 120,
                MotionEvent.ACTION_MOVE,
                x,
                handle.getBottom() - a.dp(7));
            motion(
                coordinator,
                now,
                now + 150,
                MotionEvent.ACTION_UP,
                x,
                handle.getBottom() - a.dp(7));
          });
      await(activity, a -> galleryTimeline(a).scrollFraction() > .95f);
      await(
          activity,
          a -> described(a.getWindow().getDecorView(), "Scroll through gallery").getAlpha() < .01f);
    }
  }

  private static Timeline galleryTimeline(MainActivity a) {
    return (Timeline)
        ((RecyclerView) ((ViewGroup) activePage(a).getChildAt(0)).getChildAt(0)).getAdapter();
  }

  @Test
  public void onlyTheTransitionPhotoShowsUntilFullscreenTakesOver() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(activity, a -> described(a.getWindow().getDecorView(), "Reading library…") == null);
      activity.onActivity(
          a -> galleryTimeline(a).show(List.of(new Library.Stack(List.of(item), null)), false));
      await(activity, a -> galleryTimeline(a).visibleTile(item) != null);
      var middle = new AtomicBoolean();
      activity.onActivity(
          a -> {
            var tile = galleryTimeline(a).visibleTile(item);
            View cell = (View) tile.getParent().getParent();
            assertTrue(cell.performClick());
            var root = a.getWindow().getDecorView();
            assertNotNull(described(root, "Back to library"));
            ViewGroup viewer =
                (ViewGroup) described(root, "Back to library").getParent().getParent();
            ViewGroup frame = (ViewGroup) viewer.getParent();
            View library = frame.getChildAt(0);
            long start = android.os.SystemClock.uptimeMillis();
            SwipeStage stage = findSwipeStage(viewer);
            var backdrop = (android.graphics.drawable.ColorDrawable) viewer.getBackground();
            assertEquals(0, backdrop.getAlpha());
            assertEquals(View.INVISIBLE, stage.getVisibility());
            assertEquals(View.INVISIBLE, tile.getVisibility());
            viewer
                .getViewTreeObserver()
                .addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                      @Override
                      public boolean onPreDraw() {
                        if (android.os.SystemClock.uptimeMillis() - start > 65
                            && stage.getVisibility() == View.INVISIBLE
                            && backdrop.getAlpha() > 0
                            && backdrop.getAlpha() < 255) {
                          assertEquals(
                              a.color(R.color.surface) & 0x00ffffff,
                              backdrop.getColor() & 0x00ffffff);
                          assertEquals(View.VISIBLE, library.getVisibility());
                          assertEquals(View.INVISIBLE, tile.getVisibility());
                          assertEquals(
                              a.color(R.color.surface),
                              ((android.graphics.drawable.ColorDrawable) frame.getBackground())
                                  .getColor());
                          middle.set(true);
                        }
                        if (stage.getVisibility() == View.VISIBLE) {
                          assertEquals(255, backdrop.getAlpha());
                          assertEquals(a.color(R.color.surface), backdrop.getColor());
                          viewer.getViewTreeObserver().removeOnPreDrawListener(this);
                        }
                        return true;
                      }
                    });
          });
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Photo") instanceof ZoomImage z
                  && z.getDrawable() != null);
      assertTrue("A real intermediate frame was rendered", middle.get());
      activity.onActivity(
          a ->
              assertTrue(
                  described(a.getWindow().getDecorView(), "Back to library").performClick()));
      await(activity, a -> described(a.getWindow().getDecorView(), "Back to library") == null);
    }
  }

  @Test
  public void zoomAnimatesInBothDirections() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(new Library.Stack(List.of(item), null)));
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Photo") instanceof ZoomImage z
                  && z.getWidth() > 0
                  && z.getDrawable() != null);
      var inBetween = new AtomicBoolean();
      var initial = new float[1];
      activity.onActivity(
          a -> {
            var z = (ZoomImage) described(a.getWindow().getDecorView(), "Photo");
            initial[0] = scaleOf(z);
            z.getViewTreeObserver()
                .addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                      @Override
                      public boolean onPreDraw() {
                        float zoom = scaleOf(z) / initial[0];
                        if (zoom > 1.03f && zoom < 2.48f) inBetween.set(true);
                        if (zoom > 2.49f) z.getViewTreeObserver().removeOnPreDrawListener(this);
                        return true;
                      }
                    });
            doubleTap(z);
            assertEquals(initial[0], scaleOf(z), .0001f);
          });
      await(
          activity,
          a ->
              scaleOf((ZoomImage) described(a.getWindow().getDecorView(), "Photo")) / initial[0]
                  > 2.49f);
      assertTrue(inBetween.get());
      Thread.sleep(android.view.ViewConfiguration.getDoubleTapTimeout());
      activity.onActivity(
          a -> {
            var z = (ZoomImage) described(a.getWindow().getDecorView(), "Photo");
            doubleTap(z);
            assertTrue(z.isZoomed());
          });
      await(
          activity,
          a -> !((ZoomImage) described(a.getWindow().getDecorView(), "Photo")).isZoomed());
    }
  }

  @Test
  public void tallPhotosCanZoomPastEightTimesAndFollowThePan() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(new Library.Stack(List.of(item), null)));
      await(
          activity,
          a -> photo(a) != null && photo(a).getWidth() > 0 && photo(a).getDrawable() != null);
      activity.onActivity(
          a -> {
            ZoomImage image = photo(a);
            assertEquals(4f, image.maxZoom(), .0001f);
            image.display(
                new android.graphics.drawable.BitmapDrawable(
                    a.getResources(), Bitmap.createBitmap(127, 2490, Bitmap.Config.ARGB_8888)),
                true);
            image.sourceSize(1272, 24901);
            float x = image.getWidth() / 2f, y = image.getHeight() / 2f;
            assertTrue(image.maxZoom() > 8f);
            image.scale(image.maxZoom() * 2, x, y, 0, 0);
            assertEquals(image.maxZoom(), image.zoom(), .0001f);
            assertEquals(1.5f, image.sourceScale(), .0001f);
            var before = new android.graphics.RectF();
            var after = new android.graphics.RectF();
            image.imageBounds(before);
            assertTrue(image.pan(0, 40));
            image.imageBounds(after);
            assertEquals(before.top + 40, after.top, .01f);
            float anchor = (y - after.top) / after.height();
            image.scale(image.zoom() * .9f, x, y, 0, 50);
            image.imageBounds(after);
            assertEquals(y + 50, after.top + anchor * after.height(), .01f);
          });
    }
  }

  private static float scaleOf(ZoomImage image) {
    float[] values = new float[9];
    image.getImageMatrix().getValues(values);
    return values[android.graphics.Matrix.MSCALE_X];
  }

  private static void doubleTap(View z) {
    float x = z.getWidth() * .55f, y = z.getHeight() * .55f;
    long now = android.os.SystemClock.uptimeMillis();
    for (long down : new long[] {now - 100, now - 20}) {
      motion(z, down, down, MotionEvent.ACTION_DOWN, x, y);
      motion(z, down, down + 20, MotionEvent.ACTION_UP, x, y);
    }
  }

  private static void motion(View view, long down, long time, int action, float x, float y) {
    MotionEvent e = MotionEvent.obtain(down, time, action, x, y, 0);
    view.dispatchTouchEvent(e);
    e.recycle();
  }

  @Test
  public void settingsApplyAndPersistAcrossRecreation() throws Exception {
    var prefs = context.getSharedPreferences("appearance", 0);
    var saved = new android.os.Bundle();
    if (prefs.contains("zoom")) saved.putInt("zoom", prefs.getInt("zoom", 1));
    if (prefs.contains("pinnedScrollbar"))
      saved.putBoolean("pinnedScrollbar", prefs.getBoolean("pinnedScrollbar", false));
    if (prefs.contains("motion")) saved.putBoolean("motion", prefs.getBoolean("motion", true));
    prefs.edit().remove("zoom").remove("pinnedScrollbar").remove("motion").commit();
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      openFromOptions(activity, "Settings");
      await(activity, GalleryTest::settingsOpen);
      openSettingsCategory(activity, "Grid & layout", "Keep scrollbar visible");
      activity.onActivity(
          a -> {
            View root = a.getWindow().getDecorView();
            var scrollbar =
                (android.widget.CompoundButton) described(root, "Keep scrollbar visible");
            scrollbar.performClick();
            assertTrue(scrollbar.isChecked());
          });
      activity.onActivity(a -> a.getOnBackPressedDispatcher().onBackPressed());
      openSettingsCategory(activity, "Viewer & playback", "Animate transitions");
      activity.onActivity(
          a -> {
            View root = a.getWindow().getDecorView();
            var animations = (android.widget.CompoundButton) described(root, "Animate transitions");
            animations.performClick();
            assertFalse(animations.isChecked());
            assertTrue(((View) described(root, "Double-tap zoom").getParent()).performClick());
          });
      tapText("4×");
      await(activity, a -> a.settings.zoom() == 4f);
      activity.recreate();
      await(activity, a -> described(a.getWindow().getDecorView(), "4×") != null);
      activity.onActivity(
          a -> {
            assertFalse(pager(a).isShown());
            assertNull(a.findViewById(R.id.settings));
            View root = a.getWindow().getDecorView();
            assertNotNull(described(root, "4×"));
            assertEquals(4f, a.settings.zoom(), .0001f);
            assertTrue(a.settings.pinnedScrollbar());
            assertEquals(0, a.settings.duration(200));
          });
    } finally {
      var edit = prefs.edit().remove("zoom").remove("pinnedScrollbar").remove("motion");
      if (saved.containsKey("zoom")) edit.putInt("zoom", saved.getInt("zoom"));
      if (saved.containsKey("pinnedScrollbar"))
        edit.putBoolean("pinnedScrollbar", saved.getBoolean("pinnedScrollbar"));
      if (saved.containsKey("motion")) edit.putBoolean("motion", saved.getBoolean("motion"));
      edit.commit();
    }
  }

  @Test
  public void photoSingleTapTogglesImmersiveControlsWithoutResizingMedia() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(new Library.Stack(List.of(item), null)));
      await(activity, a -> photo(a) != null && photo(a).getDrawable() != null);
      var height = new int[1];
      activity.onActivity(
          a -> {
            height[0] = photo(a).getHeight();
            singleTap(photo(a));
          });
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Back to library") == null
                  && !a.getWindow()
                      .getDecorView()
                      .getRootWindowInsets()
                      .isVisible(android.view.WindowInsets.Type.statusBars()));
      activity.onActivity(
          a -> {
            assertEquals(height[0], photo(a).getHeight());
            assertFalse(photo(a).isZoomed());
            singleTap(photo(a));
          });
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Back to library") != null
                  && a.getWindow()
                      .getDecorView()
                      .getRootWindowInsets()
                      .isVisible(android.view.WindowInsets.Type.statusBars()));
      activity.onActivity(a -> assertEquals(height[0], photo(a).getHeight()));
    }
  }

  @Test
  public void videoDoubleTapZoomsSurfaceAndKeepsPlaybackControls() throws Exception {
    var item = asset("clip.mp4");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(new Library.Stack(List.of(item), null)));
      await(
          activity,
          a -> {
            var video =
                (androidx.media3.ui.PlayerView)
                    described(a.getWindow().getDecorView(), "Video player");
            return video != null
                && video.getPlayer() != null
                && video.getPlayer().getPlaybackState() == androidx.media3.common.Player.STATE_READY
                && video.getVideoSurfaceView().getWidth() > 0;
          });
      var player = new androidx.media3.common.Player[1];
      var starting = new AtomicBoolean();
      activity.onActivity(
          a -> {
            var video =
                (androidx.media3.ui.PlayerView)
                    described(a.getWindow().getDecorView(), "Video player");
            player[0] = video.getPlayer();
            player[0].pause();
            var surface = video.getVideoSurfaceView();
            surface
                .getViewTreeObserver()
                .addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                      @Override
                      public boolean onPreDraw() {
                        float scale = surface.getScaleX();
                        if (scale > 1.01f && scale < 2.49f) starting.set(true);
                        if (scale >= 2.49f)
                          surface.getViewTreeObserver().removeOnPreDrawListener(this);
                        return true;
                      }
                    });
            doubleTap(video);
          });
      await(
          activity,
          a -> {
            var video =
                (androidx.media3.ui.PlayerView)
                    described(a.getWindow().getDecorView(), "Video player");
            return video.getVideoSurfaceView().getScaleX() > 2.49f;
          });
      assertTrue(starting.get());
      activity.onActivity(
          a -> {
            var video =
                (androidx.media3.ui.PlayerView)
                    described(a.getWindow().getDecorView(), "Video player");
            assertSame(player[0], video.getPlayer());
            var seek = a.findViewById(androidx.media3.ui.R.id.exo_progress);
            var share = described(a.getWindow().getDecorView(), "Share");
            var bounds = new android.graphics.Rect();
            var tools = new android.graphics.Rect();
            assertTrue(seek.getGlobalVisibleRect(bounds));
            assertTrue(share.getGlobalVisibleRect(tools));
            assertTrue(bounds.bottom <= tools.top);
            doubleTap(video);
          });
      await(
          activity,
          a -> {
            var video =
                (androidx.media3.ui.PlayerView)
                    described(a.getWindow().getDecorView(), "Video player");
            return video.getVideoSurfaceView().getScaleX() <= 1.001f;
          });
    }
  }

  @Test
  public void videoPanelScrubsSkipsAndChangesSpeed() throws Exception {
    var item = asset("clip.mp4");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(new Library.Stack(List.of(item), null)));
      await(
          activity,
          a -> {
            var video =
                (androidx.media3.ui.PlayerView)
                    described(a.getWindow().getDecorView(), "Video player");
            return video != null
                && video.getPlayer() != null
                && video.getPlayer().getPlaybackState()
                    == androidx.media3.common.Player.STATE_READY;
          });
      var current = new androidx.media3.common.Player[1];
      activity.onActivity(
          a -> {
            var video =
                (androidx.media3.ui.PlayerView)
                    described(a.getWindow().getDecorView(), "Video player");
            current[0] = video.getPlayer();
            View playPause = a.findViewById(androidx.media3.ui.R.id.exo_play_pause);
            assertTrue(playPause.performClick());
            assertFalse(current[0].getPlayWhenReady());
            assertEquals(10_000L, current[0].getSeekBackIncrement());
            assertEquals(10_000L, current[0].getSeekForwardIncrement());
            View seek = a.findViewById(androidx.media3.ui.R.id.exo_progress);
            assertTrue(seek.isShown());
            assertTrue(seek.getHeight() >= a.dp(48));
            var time =
                (android.widget.TextView) a.findViewById(androidx.media3.ui.R.id.exo_duration);
            assertFalse(time.getText().toString().isEmpty());
            long now = android.os.SystemClock.uptimeMillis();
            motion(
                seek,
                now,
                now,
                MotionEvent.ACTION_DOWN,
                seek.getWidth() * .20f,
                seek.getHeight() / 2f);
            motion(
                seek,
                now,
                now + 50,
                MotionEvent.ACTION_MOVE,
                seek.getWidth() * .50f,
                seek.getHeight() / 2f);
            motion(
                seek,
                now,
                now + 70,
                MotionEvent.ACTION_UP,
                seek.getWidth() * .50f,
                seek.getHeight() / 2f);
          });
      await(activity, a -> current[0].getCurrentPosition() > current[0].getDuration() * .35);
      activity.onActivity(
          a -> assertTrue(a.findViewById(androidx.media3.ui.R.id.exo_rew).performClick()));
      await(activity, a -> current[0].getCurrentPosition() < 100);
      activity.onActivity(
          a -> assertTrue(a.findViewById(androidx.media3.ui.R.id.exo_ffwd).performClick()));
      await(activity, a -> current[0].getCurrentPosition() >= current[0].getDuration() - 100);
      activity.onActivity(a -> assertTrue(a.findViewById(R.id.video_speed).performClick()));
      tapText("1.5×");
      await(activity, a -> current[0].getPlaybackParameters().speed == 1.5f);
    }
  }

  @Test
  public void themeChoiceAppliesAndHomeTabsKeepTheirCustomOrder() throws Exception {
    var prefs = context.getSharedPreferences("appearance", 0);
    String[] keys = {"theme", "tabOrder", "showALBUMS", "showFAVORITES"};
    var prior = prefs.getAll();
    var clean = prefs.edit();
    for (String key : keys) clean.remove(key);
    clean.commit();
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      openFromOptions(activity, "Settings");
      await(activity, GalleryTest::settingsOpen);
      openSettingsCategory(activity, "Appearance", "Theme");
      activity.onActivity(
          a -> {
            var page = a.getWindow().getDecorView();
            described(page, "Move Favorites up").performClick();
            described(page, "Move Favorites up").performClick();
            ((android.widget.CompoundButton) described(page, "Albums")).performClick();
            ((android.widget.CompoundButton) described(page, "Favorites")).performClick();
          });
      await(
          activity,
          a ->
              settingsOpen(a)
                  && a.findViewById(R.id.albums) == null
                  && a.findViewById(R.id.favorites) == null);
      activity.onActivity(
          a ->
              ((android.widget.CompoundButton) described(a.getWindow().getDecorView(), "Favorites"))
                  .performClick());
      await(activity, a -> settingsOpen(a) && a.findViewById(R.id.favorites) != null);
      activity.onActivity(
          a ->
              assertTrue(
                  ((View) described(a.getWindow().getDecorView(), "Theme").getParent())
                      .performClick()));
      tapText("Dark");
      assertPreference(prefs, "theme", 2);
      await(
          activity,
          a -> night(a) == android.content.res.Configuration.UI_MODE_NIGHT_YES && settingsOpen(a));
      activity.recreate();
      await(activity, a -> described(a.getWindow().getDecorView(), "Theme") != null);
      activity.onActivity(
          a -> {
            assertEquals(android.content.res.Configuration.UI_MODE_NIGHT_YES, night(a));
            assertNull(a.findViewById(R.id.albums));
            assertEquals(1, pager(a).getCurrentItem());
            assertNull(a.findViewById(R.id.settings));
            ((View) described(a.getWindow().getDecorView(), "Theme").getParent()).performClick();
          });
      tapText("Light");
      assertPreference(prefs, "theme", 0);
      await(
          activity,
          a -> night(a) == android.content.res.Configuration.UI_MODE_NIGHT_NO && settingsOpen(a));
      activity.onActivity(a -> click(a, "Back to library"));
      await(activity, a -> described(a.getWindow().getDecorView(), "Appearance") != null);
      activity.onActivity(a -> click(a, "Back to library"));
      await(
          activity,
          a ->
              a.findViewById(R.id.photos).isSelected()
                  && pager(a).getScrollState() == ViewPager2.SCROLL_STATE_IDLE);
      activity.onActivity(a -> swipeAcross(pager(a), .17f, .82f));
      await(activity, a -> a.findViewById(R.id.favorites).isSelected());
    } finally {
      var restore = prefs.edit();
      for (String key : keys) {
        Object value = prior.get(key);
        if (value instanceof Integer number) restore.putInt(key, number);
        else if (value instanceof String string) restore.putString(key, string);
        else if (value instanceof Boolean checked) restore.putBoolean(key, checked);
        else restore.remove(key);
      }
      restore.commit();
    }
  }

  private static boolean settingsOpen(MainActivity a) {
    View root = a.getWindow().getDecorView();
    return described(root, "Sharing & formats") != null
        || a.settings.currentCategory() != GallerySettings.Category.HOME && !pager(a).isShown();
  }

  private static void assertPreference(
      android.content.SharedPreferences prefs, String key, int value) throws Exception {
    for (int i = 0; i < 50 && prefs.getInt(key, -1) != value; i++) Thread.sleep(100);
    assertEquals(key, value, prefs.getInt(key, -1));
  }

  private static void tapText(String text) throws Exception {
    var node =
        accessible(
            n -> n.isVisibleToUser() && text.contentEquals(n.getText() == null ? "" : n.getText()));
    int click = android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK;
    if (node.isClickable() && node.performAction(click)) return;
    var parent = node.getParent();
    if (parent != null && parent.isClickable() && parent.performAction(click)) return;
    var bounds = new android.graphics.Rect();
    node.getBoundsInScreen(bounds);
    long now = android.os.SystemClock.uptimeMillis();
    var ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
    for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
      var event =
          MotionEvent.obtain(
              now,
              android.os.SystemClock.uptimeMillis(),
              action,
              bounds.centerX(),
              bounds.centerY(),
              0);
      event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
      assertTrue(ui.injectInputEvent(event, true));
      event.recycle();
    }
  }

  private static int night(MainActivity a) {
    return a.getResources().getConfiguration().uiMode
        & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
  }

  private static ZoomImage photo(MainActivity a) {
    return (ZoomImage) described(a.getWindow().getDecorView(), "Photo");
  }

  private static void singleTap(View view) {
    float x = view.getWidth() / 2f, y = view.getHeight() / 2f;
    long now = android.os.SystemClock.uptimeMillis();
    motion(view, now, now, MotionEvent.ACTION_DOWN, x, y);
    motion(view, now, now + 20, MotionEvent.ACTION_UP, x, y);
  }

  @Test
  public void searchAndMediaTypeFilterTheSameGrid() throws Exception {
    String prefix = "RosperFind" + System.nanoTime();
    var photoUri = addSearchFixture(prefix + ".jpg", "original.jpg", false);
    var videoUri = addSearchFixture(prefix + "-clip.mp4", "clip.mp4", true);
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(activity, a -> described(a.getWindow().getDecorView(), prefix + ".jpg ") != null);
      activity.onActivity(
          a -> {
            var field = searchField(a);
            assertNotNull(field);
            field.setText(prefix.toUpperCase(java.util.Locale.ROOT));
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "2 items") != null);
      activity.onActivity(
          a -> described(a.getWindow().getDecorView(), "Media type, All").performClick());
      tapText("Videos");
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Media type, Videos") != null
                  && described(a.getWindow().getDecorView(), "1 item") != null);
      activity.onActivity(
          a -> {
            assertNull(described(a.getWindow().getDecorView(), prefix + ".jpg "));
            searchField(a).setText(prefix + "missing");
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "No matching items") != null);
      activity.onActivity(
          a -> {
            View root = a.getWindow().getDecorView();
            var heading = (android.widget.TextView) described(root, "No matching items");
            var message =
                (android.widget.TextView) described(root, "Try a different search or media type.");
            assertEquals(
                android.view.Gravity.CENTER, heading.getGravity() & android.view.Gravity.CENTER);
            assertEquals(heading.getWidth(), message.getWidth());
            assertEquals(heading.getLeft(), message.getLeft());
            described(root, "Clear search").performClick();
            assertEquals("", searchField(a).getText().toString());
          });
    } finally {
      context.getContentResolver().delete(photoUri, null, null);
      context.getContentResolver().delete(videoUri, null, null);
    }
  }

  private static android.widget.EditText searchField(MainActivity a) {
    return findSearchField(a.getWindow().getDecorView());
  }

  private static android.widget.EditText findSearchField(View view) {
    if (view instanceof android.widget.EditText field) return field;
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        var field = findSearchField(group.getChildAt(i));
        if (field != null) return field;
      }
    }
    return null;
  }

  private Uri addSearchFixture(String name, String fixture, boolean video) throws Exception {
    var resolver = context.getContentResolver();
    var values = new android.content.ContentValues();
    values.put("_display_name", name);
    values.put("mime_type", video ? "video/mp4" : "image/jpeg");
    values.put("relative_path", video ? "Movies/RosperTest/" : "Pictures/RosperTest/");
    values.put("is_pending", 1);
    var collection =
        video
            ? android.provider.MediaStore.Video.Media.getContentUri("external_primary")
            : android.provider.MediaStore.Images.Media.getContentUri("external_primary");
    Uri uri = resolver.insert(collection, values);
    assertNotNull(uri);
    try (var out = resolver.openOutputStream(uri);
        var in =
            InstrumentationRegistry.getInstrumentation().getContext().getAssets().open(fixture)) {
      in.transferTo(out);
    } catch (Exception error) {
      resolver.delete(uri, null, null);
      throw error;
    }
    values.clear();
    values.put("is_pending", 0);
    resolver.update(uri, values, null, null);
    return uri;
  }

  @Test
  public void backReversesTheMovingThumbnailBeforeTheViewerAppears() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(
          activity,
          a ->
              activePage(a) != null
                  && described(a.getWindow().getDecorView(), "Reading library…") == null);
      activity.onActivity(
          a -> galleryTimeline(a).show(List.of(new Library.Stack(List.of(item), null)), false));
      await(activity, a -> galleryTimeline(a).visibleTile(item) != null);
      var intercepted = new AtomicBoolean();
      activity.onActivity(
          a -> {
            var tile = galleryTimeline(a).visibleTile(item);
            ((View) tile.getParent().getParent()).performClick();
            var decor = a.getWindow().getDecorView();
            var bar = described(decor, "Back to library");
            var viewer = (ViewGroup) bar.getParent().getParent();
            var stage = findSwipeStage(viewer);
            viewer.postDelayed(
                () -> {
                  var backdrop = (android.graphics.drawable.ColorDrawable) viewer.getBackground();
                  assertTrue(backdrop.getAlpha() > 0 && backdrop.getAlpha() < 255);
                  int before = backdrop.getAlpha();
                  assertEquals(View.INVISIBLE, tile.getVisibility());
                  a.getOnBackPressedDispatcher().onBackPressed();
                  assertEquals(before, backdrop.getAlpha(), 5);
                  assertTrue(viewer.isAttachedToWindow());
                  assertEquals(View.INVISIBLE, stage.getVisibility());
                  intercepted.set(true);
                },
                95);
          });
      await(
          activity,
          a ->
              intercepted.get()
                  && described(a.getWindow().getDecorView(), "Back to library") == null);
    }
  }

  @Test
  public void swipeDownTakesOverTheOpeningPhotoAndLeavesItsTileBound() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(
          activity,
          a ->
              activePage(a) != null
                  && described(a.getWindow().getDecorView(), "Reading library…") == null);
      activity.onActivity(
          a -> galleryTimeline(a).show(List.of(new Library.Stack(List.of(item), null)), false));
      await(activity, a -> galleryTimeline(a).visibleTile(item) != null);
      var sent = new AtomicBoolean();
      var original = new android.graphics.drawable.Drawable[1];
      activity.onActivity(
          a -> {
            var tile = galleryTimeline(a).visibleTile(item);
            original[0] = tile.getDrawable();
            ((View) tile.getParent().getParent()).performClick();
            var toolbar = described(a.getWindow().getDecorView(), "Back to library");
            var viewer = (ViewGroup) toolbar.getParent().getParent();
            var bg = (android.graphics.drawable.ColorDrawable) viewer.getBackground();
            viewer.postDelayed(
                () -> {
                  int before = bg.getAlpha();
                  assertTrue(before > 0 && before < 255);
                  float x = viewer.getWidth() * .5f, y = viewer.getHeight() * .35f;
                  long now = android.os.SystemClock.uptimeMillis();
                  motion(viewer, now, now, MotionEvent.ACTION_DOWN, x, y);
                  motion(viewer, now, now + 20, MotionEvent.ACTION_MOVE, x, y + a.dp(24));
                  assertTrue(bg.getAlpha() < before);
                  motion(
                      viewer,
                      now,
                      now + 40,
                      MotionEvent.ACTION_MOVE,
                      x,
                      y + viewer.getHeight() * .36f);
                  assertFalse(viewer.isAttachedToWindow());
                  sent.set(true);
                },
                105);
          });
      await(activity, a -> sent.get() && galleryTimeline(a).visibleTile(item) != null);
      activity.onActivity(
          a -> assertSame(original[0], galleryTimeline(a).visibleTile(item).getDrawable()));
    }
  }

  @Test
  public void fullscreenSwipeShrinksThePhotoAndReturnsToTheSameTile() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      openTimelinePhoto(activity, item);
      var tile = new android.widget.ImageView[1];
      var thumbnail = new android.graphics.drawable.Drawable[1];
      activity.onActivity(
          a -> {
            tile[0] = galleryTimeline(a).visibleTile(item);
            thumbnail[0] = tile[0].getDrawable();
            SwipeStage stage = (SwipeStage) photo(a).getParent().getParent();
            var bg =
                (android.graphics.drawable.ColorDrawable)
                    ((View) stage.getParent()).getBackground();
            float x = stage.getWidth() / 2f, y = stage.getHeight() / 3f;
            long now = android.os.SystemClock.uptimeMillis();
            motion(stage, now, now, MotionEvent.ACTION_DOWN, x, y);
            motion(stage, now, now + 100, MotionEvent.ACTION_MOVE, x, y + a.dp(36));
            assertTrue(stage.content.getScaleX() < 1f);
            assertTrue(bg.getAlpha() < 255);
            motion(stage, now, now + 200, MotionEvent.ACTION_CANCEL, x, y + a.dp(36));
          });
      await(
          activity, a -> ((SwipeStage) photo(a).getParent().getParent()).content.getScaleX() == 1f);
      activity.onActivity(
          a -> {
            SwipeStage stage = (SwipeStage) photo(a).getParent().getParent();
            dragStage(stage, 0f, .22f);
            assertTrue(stage.isAttachedToWindow());
            assertTrue(stage.content.getScaleX() < 1f);
            assertEquals(View.INVISIBLE, tile[0].getVisibility());
          });
      await(activity, a -> photo(a) == null && galleryTimeline(a).visibleTile(item) != null);
      activity.onActivity(a -> assertSame(thumbnail[0], tile[0].getDrawable()));
    }
  }

  @Test
  public void backMorphsTheCurrentZoomedCropIntoTheLibraryTile() throws Exception {
    var item = asset("original.jpg");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      openTimelinePhoto(activity, item);
      var initialScale = new float[1];
      activity.onActivity(
          a -> {
            initialScale[0] = scaleOf(photo(a));
            doubleTap(photo(a));
          });
      await(activity, a -> scaleOf(photo(a)) >= initialScale[0] * 2.49f);
      var stage = new SwipeStage[1];
      var tile = new android.widget.ImageView[1];
      activity.onActivity(
          a -> {
            ZoomImage image = photo(a);
            stage[0] = (SwipeStage) image.getParent().getParent();
            tile[0] = galleryTimeline(a).visibleTile(item);
            var zoomed = new android.graphics.Matrix(image.getImageMatrix());
            a.getOnBackPressedDispatcher().onBackPressed();
            assertTrue(stage[0].isAttachedToWindow());
            assertEquals(zoomed, image.getImageMatrix());
            assertEquals(View.INVISIBLE, tile[0].getVisibility());
          });
      await(activity, a -> !stage[0].isAttachedToWindow());
      activity.onActivity(a -> assertEquals(View.VISIBLE, tile[0].getVisibility()));
    }
  }

  private static void openTimelinePhoto(ActivityScenario<MainActivity> activity, Library.Item item)
      throws Exception {
    openTimelineItem(activity, item);
    await(activity, a -> photo(a) != null && photo(a).getDrawable() != null);
  }

  private static void openTimelineItem(ActivityScenario<MainActivity> activity, Library.Item item)
      throws Exception {
    await(
        activity,
        a ->
            activePage(a) != null
                && described(a.getWindow().getDecorView(), "Reading library…") == null);
    activity.onActivity(
        a -> galleryTimeline(a).show(List.of(new Library.Stack(List.of(item), null)), false));
    await(activity, a -> galleryTimeline(a).visibleTile(item) != null);
    activity.onActivity(
        a -> ((View) galleryTimeline(a).visibleTile(item).getParent().getParent()).performClick());
  }

  @Test
  public void distantBurstSelectionDisplaysItsStripPreviewAtOnce() throws Exception {
    var first = asset("original.jpg");
    var distant = asset("bands.jxl");
    var items = new java.util.ArrayList<>(java.util.Collections.nCopies(16, first));
    items.set(15, distant);
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(new Library.Stack(items, null)));
      await(activity, a -> described(a.getWindow().getDecorView(), "Burst frame 1 of 16") != null);
      activity.onActivity(
          a ->
              ((RecyclerView)
                      described(a.getWindow().getDecorView(), "Burst frame 1 of 16").getParent())
                  .scrollToPosition(15));
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Burst frame 16 of 16")
                      instanceof android.widget.ImageView tile
                  && tile.getDrawable() != null);
      var thumbnail = new android.graphics.drawable.BitmapDrawable[1];
      activity.onActivity(
          a -> {
            var tile =
                (android.widget.ImageView)
                    described(a.getWindow().getDecorView(), "Burst frame 16 of 16");
            thumbnail[0] = (android.graphics.drawable.BitmapDrawable) tile.getDrawable();
            assertTrue(tile.performClick());
            assertTrue(photo(a).getDrawable() instanceof android.graphics.drawable.BitmapDrawable);
            assertSame(
                thumbnail[0].getBitmap(),
                ((android.graphics.drawable.BitmapDrawable) photo(a).getDrawable()).getBitmap());
          });
      await(
          activity,
          a -> described(a.getWindow().getDecorView(), "Burst frame 16 of 16").isSelected());
      activity.onActivity(
          a ->
              assertSame(
                  thumbnail[0],
                  ((android.widget.ImageView)
                          described(a.getWindow().getDecorView(), "Burst frame 16 of 16"))
                      .getDrawable()));
      await(
          activity,
          a ->
              photo(a).getDrawable() instanceof android.graphics.drawable.BitmapDrawable full
                  && full.getBitmap() != thumbnail[0].getBitmap());
    }
  }

  @Test
  public void albumsAnimateInBothDirectionsWithoutRebindingTheCover() throws Exception {
    String file = "RosperAlbum-" + System.nanoTime() + ".jpg";
    Uri uri = addSearchFixture(file, "original.jpg", false);
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.findViewById(R.id.albums).performClick());
      await(
          activity,
          a ->
              a.findViewById(R.id.albums).isSelected()
                  && activePage(a) != null
                  && pager(a).getScrollState() == ViewPager2.SCROLL_STATE_IDLE);
      var folder = new View[1];
      var index = new View[1];
      var cover = new android.graphics.drawable.Drawable[1];
      var coverView = new android.widget.ImageView[1];
      await(activity, a -> described(activePage(a), "RosperTest, 1 item") != null);
      activity.onActivity(
          a -> {
            ViewGroup page = activePage(a);
            index[0] = page.getChildAt(0);
            folder[0] = page.getChildAt(1);
            var album = (ViewGroup) described(page, "RosperTest, 1 item");
            coverView[0] =
                (android.widget.ImageView) ((ViewGroup) album.getChildAt(0)).getChildAt(0);
          });
      await(activity, a -> coverView[0].getDrawable() != null);
      activity.onActivity(
          a -> {
            cover[0] = coverView[0].getDrawable();
            assertTrue(described(activePage(a), "RosperTest, 1 item").performClick());
          });
      await(activity, a -> folder[0].getAlpha() > 0 && folder[0].getAlpha() < 1);
      await(activity, a -> folder[0].getAlpha() == 1 && index[0].getVisibility() == View.INVISIBLE);
      activity.onActivity(a -> a.getOnBackPressedDispatcher().onBackPressed());
      await(activity, a -> folder[0].getAlpha() > 0 && folder[0].getAlpha() < 1);
      await(activity, a -> folder[0].getVisibility() == View.INVISIBLE);
      activity.onActivity(a -> assertSame(cover[0], coverView[0].getDrawable()));
    } finally {
      context.getContentResolver().delete(uri, null, null);
    }
  }

  @Test
  public void jpegXlPrefetchPreparesAnImageBeforeAViewRequestsIt() throws Exception {
    var item = asset("bands.jxl");
    var images = new Images(context);
    var instrumentation = InstrumentationRegistry.getInstrumentation();
    try {
      int edge = 173;
      instrumentation.runOnMainSync(() -> images.prefetchJxl(List.of(item), edge));
      long deadline = android.os.SystemClock.uptimeMillis() + 10_000;
      while (images.cached(item, edge) == null
          && android.os.SystemClock.uptimeMillis() < deadline) {
        Thread.sleep(50);
      }
      assertNotNull(images.cached(item, edge));
      var result = new Bitmap[1];
      instrumentation.runOnMainSync(
          () -> assertNull(images.thumbnail(item, edge, bitmap -> result[0] = bitmap)));
      assertSame(images.cached(item, edge), result[0]);
    } finally {
      instrumentation.runOnMainSync(images::close);
    }
  }

  @Test
  public void aSecondSwipeCanContinueOrReverseBeforeTheFirstSettles() throws Exception {
    var items = List.of(asset("original.jpg"), asset("alpha.jxl"), asset("bands.jxl"));
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(new Library.Stack(items, null)));
      await(activity, a -> photo(a) != null && photo(a).getWidth() > 0);
      activity.onActivity(
          a -> {
            SwipeStage stage = (SwipeStage) photo(a).getParent().getParent();
            swipeAcross(stage, .7f, .23f);
            assertTrue(stage.moving());
            swipeAcross(stage, .93f, .08f);
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "Burst · 3 of 3") != null);
      activity.onActivity(
          a -> {
            SwipeStage stage = (SwipeStage) photo(a).getParent().getParent();
            swipeAcross(stage, .25f, .72f);
            assertTrue(stage.moving());
            swipeAcross(stage, .9f, .10f);
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "Burst · 3 of 3") != null);
    }
  }

  private static void swipeAcross(View stage, float start, float end) {
    long now = android.os.SystemClock.uptimeMillis();
    float y = stage.getHeight() * .40f;
    for (int i = 0; i <= 6; i++) {
      float progress = Math.min(i, 5) / 5f;
      motion(
          stage,
          now,
          now + i * 26,
          i == 0
              ? MotionEvent.ACTION_DOWN
              : i == 6 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE,
          stage.getWidth() * (start + (end - start) * progress),
          y);
    }
  }

  private static SwipeStage findSwipeStage(View view) {
    if (view instanceof SwipeStage stage) return stage;
    if (view instanceof ViewGroup g)
      for (int i = 0; i < g.getChildCount(); i++) {
        var stage = findSwipeStage(g.getChildAt(i));
        if (stage != null) return stage;
      }
    return null;
  }

  private static void drag(MainActivity a, String label, float dx, float dy) {
    View media = described(a.getWindow().getDecorView(), label);
    assertNotNull(media);
    SwipeStage stage = (SwipeStage) media.getParent().getParent();
    dragStage(stage, dx, dy);
  }

  private static void dragStage(View stage, float dx, float dy) {
    long now = android.os.SystemClock.uptimeMillis();
    for (int i = 0; i <= 6; i++) {
      float t = Math.min(i, 5) / 5f;
      var event =
          android.view.MotionEvent.obtain(
              now,
              now + i * 80,
              i == 0 ? 0 : i == 6 ? 1 : 2,
              stage.getWidth() * (.5f + t * dx),
              stage.getHeight() * (.35f + t * dy),
              0);
      stage.dispatchTouchEvent(event);
      event.recycle();
    }
  }

  @Test
  public void gesturesPagePhotosAndVideoAndDismissBoth() throws Exception {
    var stack = new Library.Stack(List.of(asset("original.jpg"), asset("clip.mp4")), null);
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      activity.onActivity(a -> a.open(stack));
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Photo") instanceof ZoomImage z
                  && z.getWidth() > 0);
      activity.onActivity(
          a -> {
            assertNotNull(described(a.getWindow().getDecorView(), "Burst frame 1 of 2"));
            drag(a, "Photo", -.44f, 0);
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "Video player") != null);
      activity.onActivity(a -> drag(a, "Video player", .44f, 0));
      await(activity, a -> described(a.getWindow().getDecorView(), "Photo") != null);
      activity.onActivity(a -> drag(a, "Photo", 0, .54f));
      await(activity, a -> described(a.getWindow().getDecorView(), "Back to library") == null);
      activity.onActivity(a -> a.open(new Library.Stack(List.of(stack.members().get(1)), null)));
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Video player")
                      instanceof androidx.media3.ui.PlayerView v
                  && v.getWidth() > 0);
      activity.onActivity(
          a -> {
            SwipeStage stage = findSwipeStage(a.getWindow().getDecorView());
            dragStage(stage, 0, .54f);
            assertTrue(stage.isAttachedToWindow());
            assertEquals(1f, stage.getAlpha(), .001f);
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "Back to library") == null);
      activity.onActivity(a -> a.open(new Library.Stack(List.of(stack.members().get(1)), null)));
      await(
          activity,
          a ->
              described(a.getWindow().getDecorView(), "Video player")
                      instanceof androidx.media3.ui.PlayerView v
                  && v.getWidth() > 0);
      var exitStage = new SwipeStage[1];
      activity.onActivity(
          a -> {
            exitStage[0] = findSwipeStage(a.getWindow().getDecorView());
            a.getOnBackPressedDispatcher().onBackPressed();
          });
      await(activity, a -> !exitStage[0].isAttachedToWindow() || exitStage[0].getScaleX() < 1f);
      await(activity, a -> !exitStage[0].isAttachedToWindow());
    }
  }

  @Test
  public void playingVideoReturnsToItsThumbnailAfterSwipeAndZoomedBack() throws Exception {
    var item = asset("clip.mp4");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      for (boolean zoomed : new boolean[] {false, true}) {
        openTimelineItem(activity, item);
        await(
            activity,
            a ->
                described(a.getWindow().getDecorView(), "Video player")
                        instanceof androidx.media3.ui.PlayerView playerView
                    && playerView.getPlayer() != null
                    && playerView.getPlayer().isPlaying()
                    && playerView.findViewById(androidx.media3.ui.R.id.exo_shutter).getVisibility()
                        != View.VISIBLE
                    && !galleryTimeline(a).view.isShown());
        var stage = new SwipeStage[1];
        var tile = new android.widget.ImageView[1];
        var thumbnail = new android.graphics.drawable.Drawable[1];
        activity.onActivity(
            a -> {
              var playerView =
                  (androidx.media3.ui.PlayerView)
                      described(a.getWindow().getDecorView(), "Video player");
              stage[0] = findSwipeStage(a.getWindow().getDecorView());
              tile[0] = galleryTimeline(a).visibleTile(item);
              assertNotNull(tile[0]);
              thumbnail[0] = tile[0].getDrawable();
              if (zoomed) doubleTap(playerView);
            });
        if (zoomed) {
          await(
              activity,
              a ->
                  ((androidx.media3.ui.PlayerView)
                              described(a.getWindow().getDecorView(), "Video player"))
                          .getVideoSurfaceView()
                          .getScaleX()
                      > 2.49f);
          activity.onActivity(a -> a.getOnBackPressedDispatcher().onBackPressed());
        } else {
          activity.onActivity(
              a -> {
                dragStage(stage[0], 0f, .27f);
                assertTrue(stage[0].content.getTranslationY() > 0f);
              });
        }
        await(
            activity,
            a ->
                stage[0].isAttachedToWindow()
                    && stage[0].getVisibility() == View.INVISIBLE
                    && tile[0].getVisibility() == View.INVISIBLE
                    && described(a.getWindow().getDecorView(), "Video player") == null);
        await(activity, a -> !stage[0].isAttachedToWindow());
        activity.onActivity(
            a -> {
              assertEquals(View.VISIBLE, tile[0].getVisibility());
              assertSame(thumbnail[0], tile[0].getDrawable());
            });
      }
    }
  }

  @Test
  public void parallelViewerTransitionsAllowOpeningNextPhotoWhilePreviousCloses() throws Exception {
    var first = asset("original.jpg");
    var second = asset("alpha.jxl");
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      await(
          activity,
          a ->
              activePage(a) != null
                  && described(a.getWindow().getDecorView(), "Reading library…") == null);
      activity.onActivity(
          a ->
              galleryTimeline(a)
                  .show(
                      List.of(
                          new Library.Stack(List.of(first), null),
                          new Library.Stack(List.of(second), null)),
                      false));
      await(
          activity,
          a ->
              galleryTimeline(a).visibleTile(first) != null
                  && galleryTimeline(a).visibleTile(second) != null);
      var firstTile = new android.widget.ImageView[1];
      var secondTile = new android.widget.ImageView[1];
      var parallelObserved = new AtomicBoolean();
      activity.onActivity(
          a -> {
            firstTile[0] = galleryTimeline(a).visibleTile(first);
            secondTile[0] = galleryTimeline(a).visibleTile(second);
            ((View) firstTile[0].getParent().getParent()).performClick();
            var root = (ViewGroup) a.findViewById(android.R.id.content);
            var appRoot = (ViewGroup) root.getChildAt(0);
            appRoot.postDelayed(
                () -> {
                  // Immediately exit while the first photo is still opening, then open the second.
                  a.getOnBackPressedDispatcher().onBackPressed();
                  ((View) secondTile[0].getParent().getParent()).performClick();
                  // Library + closing first viewer + opening second viewer run in parallel.
                  if (appRoot.getChildCount() >= 3) parallelObserved.set(true);
                },
                85);
          });
      await(
          activity,
          a ->
              parallelObserved.get()
                  && described(a.getWindow().getDecorView(), "alpha.jxl") != null
                  && photo(a) != null
                  && photo(a).getDrawable() != null);
      activity.onActivity(
          a -> {
            assertEquals(View.VISIBLE, firstTile[0].getVisibility());
            a.getOnBackPressedDispatcher().onBackPressed();
          });
      await(activity, a -> described(a.getWindow().getDecorView(), "Back to library") == null);
      activity.onActivity(
          a -> {
            assertEquals(View.VISIBLE, firstTile[0].getVisibility());
            assertEquals(View.VISIBLE, secondTile[0].getVisibility());
          });
    }
  }

  @Test
  public void animationSpeedSettingScalesDurationsAndPersists() throws Exception {
    var prefs = context.getSharedPreferences("appearance", 0);
    boolean hadSpeed = prefs.contains("animSpeed");
    int priorSpeed = prefs.getInt("animSpeed", 2);
    prefs.edit().remove("animSpeed").commit();
    try (ActivityScenario<MainActivity> activity = ActivityScenario.launch(MainActivity.class)) {
      openFromOptions(activity, "Settings");
      await(activity, GalleryTest::settingsOpen);
      openSettingsCategory(activity, "Viewer & playback", "Animation speed");
      activity.onActivity(
          a -> {
            assertEquals(1.0f, a.settings.animationSpeed(), .0001f);
            assertEquals(200, a.settings.duration(200));
            assertTrue(
                ((View) described(a.getWindow().getDecorView(), "Animation speed").getParent())
                    .performClick());
          });
      tapText("2× (Snappy)");
      await(activity, a -> a.settings.animationSpeed() == 2.0f && a.settings.duration(200) == 100);
      activity.recreate();
      await(activity, a -> described(a.getWindow().getDecorView(), "2× (Snappy)") != null);
      activity.onActivity(
          a -> {
            assertEquals(2.0f, a.settings.animationSpeed(), .0001f);
            assertEquals(100, a.settings.duration(200));
            assertNotNull(described(a.getWindow().getDecorView(), "2× (Snappy)"));
          });
    } finally {
      if (hadSpeed) prefs.edit().putInt("animSpeed", priorSpeed).commit();
      else prefs.edit().remove("animSpeed").commit();
    }
  }
}
