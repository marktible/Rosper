package dev.rosper.gallery;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.widget.NestedScrollView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntConsumer;

final class GallerySettings {
  static final int SORT_NEWEST = 0, SORT_OLDEST = 1, SORT_NAME = 2, SORT_SIZE = 3;
  static final int ALBUM_SORT_RECENT = 0, ALBUM_SORT_NAME = 1, ALBUM_SORT_COUNT = 2;
  static final int HDR_FULL = 0, HDR_MEDIUM = 1, HDR_LOW = 2, HDR_OFF = 3;
  static final int DEFAULT_SIZE_CHOICE = 0; // Small
  static final long SHARED_FILE_TTL_MS = 24L * 60L * 60L * 1000L;
  static final int MAX_EXIF_TIFF_BYTES = 65535 - 2 - 6;

  enum Category {
    HOME(null),
    APPEARANCE("Appearance"),
    GRID("Grid & layout"),
    VIEWER("Viewer & playback"),
    SHARING("Sharing & formats"),
    LIBRARY("Library & storage");

    final String title;

    Category(String title) {
      this.title = title;
    }

    static Category fromName(String name) {
      if (name == null) return HOME;
      for (Category c : values()) if (c.name().equals(name)) return c;
      return HOME;
    }
  }

  private final MainActivity a;
  private final SharedPreferences prefs;
  private volatile int sizeChoice,
      photoColumnsChoice,
      zoomChoice,
      animSpeedChoice,
      tileCornersChoice,
      tileSpacingChoice,
      groupModeChoice,
      viewerBgChoice,
      hdrBrightnessChoice,
      photoSortChoice,
      albumSortChoice,
      shareJpegQualityChoice;
  private volatile boolean pinnedScrollbar,
      motionEnabled,
      hapticsEnabled,
      amoledBlack,
      dynamicColor,
      showBadges,
      showFavoriteHearts,
      autoplayVideos,
      startVideosMuted,
      loopVideos,
      maxViewerBrightness,
      trashLaunchReminder,
      shareJxlAsJpeg;
  private volatile Set<String> hiddenAlbums = Set.of();

  private FrameLayout rootContainer;
  private NestedScrollView homeScroll;
  private final EnumMap<Category, NestedScrollView> categoryViews = new EnumMap<>(Category.class);
  private Category currentCategory = Category.HOME;
  private ValueAnimator navAnimator;
  private final Object navLockToken = new Object();
  private String cachedSizeText = "Calculating…";
  private long cachedBytes = -1L;

  private TextView catAppearanceSummary,
      catGridSummary,
      catViewerSummary,
      catSharingSummary,
      catLibrarySummary;

  private View trashCleanupRow, trashCleanupDivider, animSpeedRow, shareQualityRow;
  private TextView trashCleanupValue,
      trashSummaryValue,
      trashScheduleValue,
      trashScheduleSubtitle,
      trashSilentValue,
      foldersValue,
      hiddenAlbumsValue,
      cacheSizeValue,
      sizeValue,
      photoColumnsValue,
      animSpeedValue,
      hdrBrightnessValue,
      photoSortValue,
      albumSortValue,
      shareQualityValue;
  private AlertDialog activeDialog;
  private final SharedPreferences.OnSharedPreferenceChangeListener listener =
      (sharedPreferences, key) -> syncCache();

  private static final String[] THEME_LABELS = {"Light", "System default", "Dark"};
  private static final String[] SIZES = {"Small", "Standard", "Large"};
  private static final int[] PHOTO_DP = {88, 116, 160}, ALBUM_DP = {140, 180, 240};
  private static final String[] COLUMN_LABELS = {"Auto", "2", "3", "4", "5", "6"};
  private static final int[] COLUMN_COUNTS = {0, 2, 3, 4, 5, 6};
  private static final String[] CORNER_LABELS = {"Rounded", "Sharp"};
  private static final String[] SPACING_LABELS = {"Normal", "Compact"};
  private static final String[] GROUP_LABELS = {"Day", "Month"};
  private static final String[] VIEWER_BG_LABELS = {"Match theme", "Pure black"};
  private static final String[] HDR_LABELS = {"Full", "Medium", "Low", "Off (SDR)"};
  private static final float[] HDR_HEADROOM_CAPS = {0f, 2.0f, 1.35f, 1.0f};
  private static final String[] ZOOM_LABELS = {"2×", "2.5×", "4×"};
  private static final float[] ZOOMS = {2f, 2.5f, 4f};
  private static final String[] ANIM_SPEED_LABELS = {
    "0.5× (Slow)", "0.75×", "1× (Normal)", "1.5× (Fast)", "2× (Snappy)"
  };
  private static final float[] ANIM_SPEEDS = {0.5f, 0.75f, 1.0f, 1.5f, 2.0f};
  private static final String[] PHOTO_SORT_LABELS = {
    "Newest first", "Oldest first", "Name (A–Z)", "Largest first"
  };
  private static final String[] ALBUM_SORT_LABELS = {"Most recent", "Name (A–Z)", "Most items"};
  private static final String[] TRASH_LABELS = {"Never", "1 day", "7 days", "14 days", "30 days"};
  private static final int[] TRASH_DAYS = {0, 1, 7, 14, 30};
  private static final String[] SHARE_QUALITY_LABELS = {
    "Balanced (85%)", "High (92%)", "Maximum (97%)"
  };
  private static final int[] SHARE_QUALITY_VALUES = {85, 92, 97};
  private static final byte[] EXIF_HEADER = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);
  private static final Typeface ROW_TITLE_TYPEFACE =
      Typeface.create("sans-serif-medium", Typeface.NORMAL);
  private static final int[] NIGHT_MODES = {
    AppCompatDelegate.MODE_NIGHT_NO,
    AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
    AppCompatDelegate.MODE_NIGHT_YES
  };

  GallerySettings(MainActivity a) {
    this.a = a;
    prefs = a.getSharedPreferences("appearance", 0);
    syncCache();
    prefs.registerOnSharedPreferenceChangeListener(listener);
  }

  void close() {
    cancelNavAnimation();
    prefs.unregisterOnSharedPreferenceChangeListener(listener);
    dismissActiveDialog();
  }

  private void dismissActiveDialog() {
    AlertDialog dialog = activeDialog;
    activeDialog = null;
    if (dialog != null && dialog.isShowing()) {
      dialog.dismiss();
    }
  }

  private void showDialog(MaterialAlertDialogBuilder builder) {
    if (a.isFinishing() || a.isDestroyed()) return;
    dismissActiveDialog();
    AlertDialog dialog = builder.create();
    dialog.setOnDismissListener(
        d -> {
          if (activeDialog == dialog) activeDialog = null;
        });
    activeDialog = dialog;
    dialog.show();
  }

  private void syncCache() {
    sizeChoice = choice("size", SIZES.length, DEFAULT_SIZE_CHOICE);
    photoColumnsChoice = choice("photoColumns", COLUMN_LABELS.length, 0);
    zoomChoice = choice("zoom");
    animSpeedChoice = choice("animSpeed", ANIM_SPEED_LABELS.length, 2);
    tileCornersChoice = choice("tileCorners", CORNER_LABELS.length, 0);
    tileSpacingChoice = choice("tileSpacing", SPACING_LABELS.length, 0);
    groupModeChoice = choice("groupMode", GROUP_LABELS.length, 0);
    viewerBgChoice = choice("viewerBackground", VIEWER_BG_LABELS.length, 0);
    hdrBrightnessChoice = choice("hdrBrightness", HDR_LABELS.length, 0);
    photoSortChoice = choice("photoSort", PHOTO_SORT_LABELS.length, 0);
    albumSortChoice = choice("albumSort", ALBUM_SORT_LABELS.length, 0);
    shareJpegQualityChoice = choice("shareJpegQuality", SHARE_QUALITY_LABELS.length, 1);
    pinnedScrollbar = prefs.getBoolean("pinnedScrollbar", false);
    motionEnabled = prefs.getBoolean("motion", true);
    hapticsEnabled = prefs.getBoolean("haptics", true);
    amoledBlack = prefs.getBoolean("amoledBlack", false);
    dynamicColor = prefs.getBoolean("dynamicColor", false);
    showBadges = prefs.getBoolean("showBadges", true);
    showFavoriteHearts = prefs.getBoolean("showFavoriteHearts", true);
    autoplayVideos = prefs.getBoolean("autoplayVideos", true);
    startVideosMuted = prefs.getBoolean("startVideosMuted", false);
    loopVideos = prefs.getBoolean("loopVideos", false);
    maxViewerBrightness = prefs.getBoolean("maxViewerBrightness", false);
    trashLaunchReminder = prefs.getBoolean("trashLaunchReminder", true);
    shareJxlAsJpeg = prefs.getBoolean("shareJxlAsJpeg", false);
    Set<String> hidden = prefs.getStringSet("hiddenAlbums", Set.of());
    hiddenAlbums = hidden == null || hidden.isEmpty() ? Set.of() : Set.copyOf(hidden);
  }

  private int choice(String key) {
    return choice(key, 3, 1);
  }

  private int choice(String key, int count, int fallback) {
    return Math.max(0, Math.min(count - 1, prefs.getInt(key, fallback)));
  }

  int columns(int widthDp, boolean albums) {
    if (!albums && photoColumnsChoice > 0) {
      return COLUMN_COUNTS[photoColumnsChoice];
    }
    int size = sizeChoice;
    int preferred = albums ? ALBUM_DP[size] : PHOTO_DP[size];
    int minimum = (albums ? 3 : 4) - size;
    return Math.max(minimum, widthDp / preferred);
  }

  /** Adjusts grid density from a pinch gesture on the photo grid. */
  boolean stepGridDensity(boolean zoomIn, int widthDp) {
    int current = columns(widthDp, false);
    int next = Math.max(2, Math.min(6, current + (zoomIn ? -1 : 1)));
    if (next == current) return false;
    int idx = next - 1; // COLUMN_COUNTS[1..5] = 2..6
    prefs.edit().putInt("photoColumns", idx).apply();
    syncCache();
    if (photoColumnsValue != null) photoColumnsValue.setText(COLUMN_LABELS[idx]);
    refreshCategorySummaries();
    return true;
  }

  int tileCornerRadiusDp() {
    return tileCornersChoice == 0 ? 9 : 0;
  }

  int tilePaddingDp() {
    return tileSpacingChoice == 0 ? 2 : 1;
  }

  boolean groupByMonth() {
    return groupModeChoice == 1;
  }

  boolean showBadges() {
    return showBadges;
  }

  boolean showFavoriteHearts() {
    return showFavoriteHearts;
  }

  boolean pinnedScrollbar() {
    return pinnedScrollbar;
  }

  float animationSpeed() {
    return ANIM_SPEEDS[animSpeedChoice];
  }

  static int scaledDuration(int millis, boolean enabled, float speed) {
    if (!enabled || millis <= 0) return 0;
    float s = speed > 0f ? speed : 1f;
    return Math.max(1, Math.round(millis / s));
  }

  int duration(int millis) {
    return scaledDuration(
        millis,
        motionEnabled && android.animation.ValueAnimator.areAnimatorsEnabled(),
        animationSpeed());
  }

  boolean hapticsEnabled() {
    return hapticsEnabled;
  }

  float zoom() {
    return ZOOMS[zoomChoice];
  }

  int nightMode() {
    return NIGHT_MODES[choice("theme")];
  }

  boolean amoledBlack() {
    return amoledBlack;
  }

  boolean dynamicColor() {
    return dynamicColor;
  }

  boolean blackViewer() {
    return viewerBgChoice == 1;
  }

  boolean autoplayVideos() {
    return autoplayVideos;
  }

  boolean startVideosMuted() {
    return startVideosMuted;
  }

  boolean loopVideos() {
    return loopVideos;
  }

  boolean maxViewerBrightness() {
    return maxViewerBrightness;
  }

  boolean shareJxlAsJpeg() {
    return shareJxlAsJpeg;
  }

  int shareJpegQuality() {
    return shareQualityValue(shareJpegQualityChoice);
  }

  static int shareQualityValue(int index) {
    int clamped = Math.max(0, Math.min(SHARE_QUALITY_VALUES.length - 1, index));
    return SHARE_QUALITY_VALUES[clamped];
  }

  static String shareQualityLabel(int index) {
    int clamped = Math.max(0, Math.min(SHARE_QUALITY_LABELS.length - 1, index));
    return SHARE_QUALITY_LABELS[clamped];
  }

  static boolean needsJxlConversion(List<Library.Item> items, boolean convertEnabled) {
    if (!convertEnabled || items == null || items.isEmpty()) return false;
    for (Library.Item item : items) {
      if (item != null && item.jxl()) return true;
    }
    return false;
  }

  static String sharedJpegFileName(String sourceName, Set<String> usedNames) {
    String raw = sourceName == null ? "" : sourceName.trim();
    String base = raw.replaceFirst("(?i)\\.(jxl|jpxl)$", "");
    base = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "_").trim();
    while (base.startsWith(".") || base.startsWith("_")) base = base.substring(1).trim();
    while (base.endsWith(".") || base.endsWith("_")) {
      base = base.substring(0, base.length() - 1).trim();
    }
    if (base.isEmpty()) base = "photo";
    if (base.length() > 80) base = base.substring(0, 80).trim();
    String candidate = base + ".jpg";
    int suffix = 2;
    while (usedNames != null && usedNames.contains(candidate.toLowerCase(Locale.ROOT))) {
      candidate = base + "_" + suffix + ".jpg";
      suffix++;
    }
    if (usedNames != null) usedNames.add(candidate.toLowerCase(Locale.ROOT));
    return candidate;
  }

  static boolean isStaleSharedFile(long lastModifiedMs, long nowMs, long maxAgeMs) {
    return nowMs > lastModifiedMs && (nowMs - lastModifiedMs) >= maxAgeMs;
  }

  /**
   * Injects a raw TIFF EXIF payload as an APP1 segment immediately after the JPEG SOI marker.
   * Replaces any existing APP1 Exif segment at offset 2. Returns {@code jpegBytes} unchanged if the
   * input is not a JPEG or the payload is empty/oversized.
   */
  static byte[] injectExifApp1(byte[] jpegBytes, byte[] rawTiffExif) {
    if (jpegBytes == null
        || jpegBytes.length < 4
        || rawTiffExif == null
        || rawTiffExif.length < 8
        || rawTiffExif.length > MAX_EXIF_TIFF_BYTES) {
      return jpegBytes;
    }
    if ((jpegBytes[0] & 0xFF) != 0xFF || (jpegBytes[1] & 0xFF) != 0xD8) {
      return jpegBytes;
    }
    // Check basic TIFF header magic ("II*\0" or "MM\0*").
    boolean little =
        rawTiffExif[0] == 'I'
            && rawTiffExif[1] == 'I'
            && rawTiffExif[2] == 0x2A
            && rawTiffExif[3] == 0x00;
    boolean big =
        rawTiffExif[0] == 'M'
            && rawTiffExif[1] == 'M'
            && rawTiffExif[2] == 0x00
            && rawTiffExif[3] == 0x2A;
    if (!little && !big) {
      return jpegBytes;
    }
    int bodyStart = 2;
    if (jpegBytes.length >= 12
        && (jpegBytes[2] & 0xFF) == 0xFF
        && (jpegBytes[3] & 0xFF) == 0xE1) {
      int segLen = ((jpegBytes[4] & 0xFF) << 8) | (jpegBytes[5] & 0xFF);
      boolean isExif = true;
      for (int i = 0; i < EXIF_HEADER.length; i++) {
        if (jpegBytes[6 + i] != EXIF_HEADER[i]) {
          isExif = false;
          break;
        }
      }
      if (isExif && segLen >= 2 && 4 + segLen <= jpegBytes.length) {
        bodyStart = 4 + segLen;
      }
    }
    int app1PayloadLen = EXIF_HEADER.length + rawTiffExif.length;
    int segmentLenField = app1PayloadLen + 2;
    int outLen = 2 + 4 + app1PayloadLen + (jpegBytes.length - bodyStart);
    byte[] out = new byte[outLen];
    out[0] = (byte) 0xFF;
    out[1] = (byte) 0xD8;
    out[2] = (byte) 0xFF;
    out[3] = (byte) 0xE1;
    out[4] = (byte) ((segmentLenField >> 8) & 0xFF);
    out[5] = (byte) (segmentLenField & 0xFF);
    System.arraycopy(EXIF_HEADER, 0, out, 6, EXIF_HEADER.length);
    System.arraycopy(rawTiffExif, 0, out, 6 + EXIF_HEADER.length, rawTiffExif.length);
    System.arraycopy(
        jpegBytes,
        bodyStart,
        out,
        6 + EXIF_HEADER.length + rawTiffExif.length,
        jpegBytes.length - bodyStart);
    return out;
  }

  static String appearanceSummary(
      int themeIndex, boolean amoled, boolean dynamicColor, boolean blackViewer) {
    int idx = Math.max(0, Math.min(THEME_LABELS.length - 1, themeIndex));
    var parts = new ArrayList<String>(3);
    parts.add(THEME_LABELS[idx]);
    if (amoled) parts.add("Pure black");
    else if (dynamicColor) parts.add("Dynamic color");
    if (blackViewer) parts.add("Black viewer");
    return String.join(" · ", parts);
  }

  static String gridSummary(int photoColumnsIdx, int sizeIdx, boolean groupByMonth) {
    int cIdx = Math.max(0, Math.min(COLUMN_LABELS.length - 1, photoColumnsIdx));
    int sIdx = Math.max(0, Math.min(SIZES.length - 1, sizeIdx));
    String cols = cIdx == 0 ? "Auto columns" : COLUMN_LABELS[cIdx] + " columns";
    String first = cIdx == 0 ? cols + " · " + SIZES[sIdx] : cols;
    return first + " · " + (groupByMonth ? "Month" : "Day");
  }

  static String viewerSummary(int zoomIdx, boolean autoplay, int hdrIdx) {
    int zIdx = Math.max(0, Math.min(ZOOM_LABELS.length - 1, zoomIdx));
    int hIdx = Math.max(0, Math.min(HDR_LABELS.length - 1, hdrIdx));
    return ZOOM_LABELS[zIdx]
        + " zoom · "
        + (autoplay ? "Autoplay" : "Manual play")
        + " · HDR "
        + HDR_LABELS[hIdx];
  }

  static String sharingSummary(boolean convertJxl, int qualityIdx) {
    if (!convertJxl) return "Share original JPEG XL files";
    int q = shareQualityValue(qualityIdx);
    return "Convert JXL to JPEG (" + q + "%)";
  }

  static String librarySummary(int folderCount, int hiddenCount, int trashCount, String cacheText) {
    var parts = new ArrayList<String>(4);
    if (folderCount > 0) parts.add(folderCount + (folderCount == 1 ? " folder" : " folders"));
    if (hiddenCount > 0) parts.add(hiddenCount + " hidden");
    if (trashCount > 0) parts.add(trashCount + " in Trash");
    if (cacheText != null && !cacheText.isEmpty() && !cacheText.equals("Calculating…")) {
      parts.add(cacheText.equals("Empty") ? "Cache empty" : cacheText + " cache");
    }
    return parts.isEmpty() ? "Folders, cache & Trash" : String.join(" · ", parts);
  }

  int hdrMode() {
    return hdrBrightnessChoice;
  }

  boolean hdrDisabled() {
    return hdrBrightnessChoice == HDR_OFF;
  }

  String hdrLabel() {
    return HDR_LABELS[hdrBrightnessChoice];
  }

  float hdrHeadroomCap() {
    return HDR_HEADROOM_CAPS[hdrBrightnessChoice];
  }

  void showHdrDialog(Runnable onChanged) {
    showDialog(
        new MaterialAlertDialogBuilder(a)
            .setTitle("HDR brightness")
            .setSingleChoiceItems(
                HDR_LABELS,
                hdrBrightnessChoice,
                (d, which) -> {
                  prefs.edit().putInt("hdrBrightness", which).apply();
                  syncCache();
                  if (hdrBrightnessValue != null) hdrBrightnessValue.setText(HDR_LABELS[which]);
                  refreshCategorySummaries();
                  d.dismiss();
                  a.onHdrSettingsChanged();
                  if (onChanged != null) onChanged.run();
                }));
  }

  int photoSort() {
    return photoSortChoice;
  }

  int albumSort() {
    return albumSortChoice;
  }

  Set<String> hiddenAlbums() {
    return hiddenAlbums;
  }

  boolean isAlbumHidden(String folder) {
    return folder != null && hiddenAlbums.contains(folder);
  }

  void setAlbumHidden(String folder, boolean hidden) {
    if (folder == null || folder.isEmpty()) return;
    var next = new HashSet<>(hiddenAlbums);
    if (hidden) next.add(folder);
    else next.remove(folder);
    prefs.edit().putStringSet("hiddenAlbums", next).apply();
    syncCache();
    refreshStorageSummary();
  }

  int trashDays() {
    return TRASH_DAYS[choice("trashAutoDelete", TRASH_DAYS.length, 0)];
  }

  boolean trashLaunchReminder() {
    return trashLaunchReminder;
  }

  void showSortDialog(boolean albums) {
    String title = albums ? "Sort albums" : "Sort photos";
    String key = albums ? "albumSort" : "photoSort";
    String[] labels = albums ? ALBUM_SORT_LABELS : PHOTO_SORT_LABELS;
    int current = albums ? albumSortChoice : photoSortChoice;
    showDialog(
        new MaterialAlertDialogBuilder(a)
            .setTitle(title)
            .setSingleChoiceItems(
                labels,
                current,
                (dialog, index) -> {
                  prefs.edit().putInt(key, index).apply();
                  syncCache();
                  if (albums && albumSortValue != null) albumSortValue.setText(labels[index]);
                  if (!albums && photoSortValue != null) photoSortValue.setText(labels[index]);
                  refreshCategorySummaries();
                  dialog.dismiss();
                  a.onLibraryPreferencesChanged();
                }));
  }

  void showTrashScheduleDialog() {
    showDialog(
        new MaterialAlertDialogBuilder(a)
            .setTitle("Auto-delete after")
            .setSingleChoiceItems(
                TRASH_LABELS,
                choice("trashAutoDelete", TRASH_LABELS.length, 0),
                (dialog, index) -> {
                  prefs.edit().putInt("trashAutoDelete", index).apply();
                  syncCache();
                  if (trashScheduleValue != null) trashScheduleValue.setText(TRASH_LABELS[index]);
                  dialog.dismiss();
                  a.trashSettingsChanged();
                }));
  }

  List<Destination> tabs() {
    var order = new LinkedHashSet<Destination>();
    for (String name : prefs.getString("tabOrder", "").split(",")) {
      for (var tab : Destination.HOME) if (tab.name().equals(name)) order.add(tab);
    }
    order.addAll(Destination.HOME);
    return new ArrayList<>(order);
  }

  boolean shown(Destination tab) {
    return !tab.optional || prefs.getBoolean("show" + tab.name(), true);
  }

  Category currentCategory() {
    return currentCategory;
  }

  String activeTitle() {
    return currentCategory == Category.HOME
        ? a.getString(R.string.settings_title)
        : currentCategory.title;
  }

  void resetToHome() {
    if (currentCategory == Category.HOME) return;
    cancelNavAnimation();
    NestedScrollView oldPage = categoryViews.get(currentCategory);
    if (oldPage != null) {
      oldPage.setVisibility(View.GONE);
      oldPage.setTranslationX(0f);
      oldPage.setAlpha(1f);
    }
    currentCategory = Category.HOME;
    if (homeScroll != null) {
      homeScroll.setVisibility(View.VISIBLE);
      homeScroll.setTranslationX(0f);
      homeScroll.setAlpha(1f);
      homeScroll.scrollTo(0, 0);
    }
    a.onSettingsTitleChanged(activeTitle());
  }

  void restoreCategory(Category category) {
    if (category == null || category == Category.HOME || rootContainer == null) return;
    cancelNavAnimation();
    currentCategory = category;
    if (homeScroll != null) {
      homeScroll.setVisibility(View.GONE);
      homeScroll.setTranslationX(0f);
      homeScroll.setAlpha(1f);
    }
    for (var entry : categoryViews.entrySet()) {
      boolean match = entry.getKey() == category;
      entry.getValue().setVisibility(match ? View.VISIBLE : View.GONE);
      entry.getValue().setTranslationX(0f);
      entry.getValue().setAlpha(1f);
    }
    a.onSettingsTitleChanged(activeTitle());
  }

  boolean handleBack() {
    if (currentCategory == Category.HOME) return false;
    navigateTo(Category.HOME);
    return true;
  }

  private void cancelNavAnimation() {
    if (navAnimator != null) {
      navAnimator.removeAllListeners();
      navAnimator.cancel();
      navAnimator = null;
    }
    a.motionRefreshLock.release(navLockToken);
  }

  private void navigateTo(Category target) {
    if (target == currentCategory || rootContainer == null) return;
    cancelNavAnimation();
    boolean entering = target != Category.HOME;
    NestedScrollView outgoing =
        currentCategory == Category.HOME ? homeScroll : categoryViews.get(currentCategory);
    NestedScrollView incoming = target == Category.HOME ? homeScroll : categoryViews.get(target);
    if (incoming == null) return;
    if (entering) incoming.scrollTo(0, 0);
    currentCategory = target;
    a.onSettingsTitleChanged(activeTitle());
    a.expandSettingsHeader();
    refreshCategorySummaries();
    if (target == Category.LIBRARY) {
      refreshTrashSummary();
      refreshStorageSummary();
    }
    int dur = duration(entering ? 240 : 210);
    if (dur == 0 || outgoing == null) {
      if (outgoing != null) {
        outgoing.setVisibility(View.GONE);
        outgoing.setTranslationX(0f);
        outgoing.setAlpha(1f);
      }
      incoming.setVisibility(View.VISIBLE);
      incoming.setTranslationX(0f);
      incoming.setAlpha(1f);
      return;
    }
    float dir = rootContainer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -1f : 1f;
    float shift = a.dp(36) * dir;
    outgoing.setVisibility(View.VISIBLE);
    incoming.setVisibility(View.VISIBLE);
    incoming.setAlpha(0f);
    incoming.setTranslationX(entering ? shift : -shift * .45f);
    a.motionRefreshLock.acquire(navLockToken, rootContainer);
    navAnimator = ValueAnimator.ofFloat(0f, 1f);
    navAnimator.setDuration(dur);
    navAnimator.setInterpolator(Motion.EMPHASIZED);
    navAnimator.addUpdateListener(
        anim -> {
          float p = (float) anim.getAnimatedValue();
          float inv = 1f - p;
          if (entering) {
            outgoing.setTranslationX(-shift * .45f * p);
            outgoing.setAlpha(Math.max(0f, 1f - p * 1.45f));
            incoming.setTranslationX(shift * inv);
            incoming.setAlpha(Math.min(1f, Math.max(0f, (p - .08f) / .72f)));
          } else {
            outgoing.setTranslationX(shift * p);
            outgoing.setAlpha(Math.max(0f, 1f - p * 1.45f));
            incoming.setTranslationX(-shift * .45f * inv);
            incoming.setAlpha(Math.min(1f, Math.max(0f, (p - .08f) / .72f)));
          }
          a.motionRefreshLock.pulse(navLockToken, rootContainer);
        });
    navAnimator.addListener(
        new AnimatorListenerAdapter() {
          private boolean cancelled;

          @Override
          public void onAnimationCancel(Animator animation) {
            cancelled = true;
          }

          @Override
          public void onAnimationEnd(Animator animation) {
            navAnimator = null;
            a.motionRefreshLock.release(navLockToken);
            if (cancelled) return;
            outgoing.setVisibility(View.GONE);
            outgoing.setTranslationX(0f);
            outgoing.setAlpha(1f);
            incoming.setVisibility(View.VISIBLE);
            incoming.setTranslationX(0f);
            incoming.setAlpha(1f);
          }
        });
    navAnimator.start();
  }

  View create() {
    rootContainer = new FrameLayout(a);
    DisplayRefresh.requestHighFrameRate(rootContainer);
    categoryViews.clear();
    currentCategory = Category.HOME;

    homeScroll = makeScroll(R.id.settings_scroll);
    LinearLayout homeList = makeList(homeScroll);
    LinearLayout categoriesCard = cardContainer(homeList, true);
    catAppearanceSummary =
        categoryRow(
            categoriesCard,
            R.drawable.ic_auto_fix,
            a.getString(R.string.settings_cat_appearance),
            "",
            () -> navigateTo(Category.APPEARANCE));
    catGridSummary =
        categoryRow(
            categoriesCard,
            R.drawable.ic_photos,
            a.getString(R.string.settings_cat_grid),
            "",
            () -> navigateTo(Category.GRID));
    catViewerSummary =
        categoryRow(
            categoriesCard,
            R.drawable.ic_video_play,
            a.getString(R.string.settings_cat_viewer),
            "",
            () -> navigateTo(Category.VIEWER));
    catSharingSummary =
        categoryRow(
            categoriesCard,
            R.drawable.ic_share,
            a.getString(R.string.settings_cat_sharing),
            "",
            () -> navigateTo(Category.SHARING));
    catLibrarySummary =
        categoryRow(
            categoriesCard,
            R.drawable.ic_albums,
            a.getString(R.string.settings_cat_library),
            "",
            () -> navigateTo(Category.LIBRARY));
    String versionLabel;
    try {
      String name = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName;
      versionLabel = name != null && !name.isEmpty() ? "Rosper " + name : "Rosper";
    } catch (Exception ignored) {
      versionLabel = "Rosper";
    }
    note(homeList, versionLabel + " · Tap any category to configure preferences.");
    rootContainer.addView(homeScroll, -1, -1);

    buildAppearancePage();
    buildGridPage();
    buildViewerPage();
    buildSharingPage();
    buildLibraryPage();

    refreshTrashSummary();
    refreshStorageSummary();
    refreshCategorySummaries();
    return rootContainer;
  }

  private NestedScrollView makeScroll(int id) {
    var scroll = new NestedScrollView(a);
    if (id != View.NO_ID) scroll.setId(id);
    DisplayRefresh.requestHighFrameRate(scroll);
    return scroll;
  }

  private LinearLayout makeList(NestedScrollView scroll) {
    var list = Ui.column(a);
    int widthDp = a.getResources().getConfiguration().screenWidthDp;
    int sidePad = widthDp >= 680 ? Math.max(16, (widthDp - 640) / 2) : 16;
    Ui.pad(list, sidePad, 6, sidePad, 28);
    scroll.addView(list, new FrameLayout.LayoutParams(-1, -2));
    return list;
  }

  private NestedScrollView addSubPage(Category category) {
    NestedScrollView scroll = makeScroll(View.NO_ID);
    scroll.setVisibility(View.GONE);
    categoryViews.put(category, scroll);
    rootContainer.addView(scroll, -1, -1);
    return scroll;
  }

  private void buildAppearancePage() {
    LinearLayout list = makeList(addSubPage(Category.APPEARANCE));
    LinearLayout theme = section(list, "Theme", true);
    choiceRow(
        theme,
        "Theme",
        "theme",
        THEME_LABELS,
        index -> {
          refreshCategorySummaries();
          a.getDelegate().setLocalNightMode(NIGHT_MODES[index]);
        });
    switchRow(
        theme,
        "Pure black dark theme",
        "amoledBlack",
        false,
        c -> {
          refreshCategorySummaries();
          a.recreate();
        });
    if (DynamicColors.isDynamicColorAvailable()) {
      switchRow(
          theme,
          "Dynamic color",
          "dynamicColor",
          false,
          c -> {
            refreshCategorySummaries();
            a.recreate();
          });
    }
    choiceRow(
        theme,
        "Viewer background",
        "viewerBackground",
        VIEWER_BG_LABELS,
        0,
        index -> refreshCategorySummaries());

    LinearLayout home = section(list, "Home tabs", false);
    tabRows(home);
  }

  private void buildGridPage() {
    LinearLayout list = makeList(addSubPage(Category.GRID));
    LinearLayout layout = section(list, "Grid layout", true);
    photoColumnsValue =
        choiceRow(
            layout,
            "Photo columns",
            "photoColumns",
            COLUMN_LABELS,
            0,
            index -> {
              refreshCategorySummaries();
              a.onLibraryPreferencesChanged();
            });
    sizeValue =
        choiceRow(
            layout,
            "Thumbnail size",
            "size",
            SIZES,
            DEFAULT_SIZE_CHOICE,
            index -> {
              if (photoColumnsChoice != 0) {
                prefs.edit().putInt("photoColumns", 0).apply();
                syncCache();
                if (photoColumnsValue != null) photoColumnsValue.setText(COLUMN_LABELS[0]);
              }
              refreshCategorySummaries();
              a.onLibraryPreferencesChanged();
            });
    choiceRow(
        layout, "Tile corners", "tileCorners", CORNER_LABELS, 0, index -> a.onGridAppearanceChanged());
    choiceRow(
        layout, "Tile spacing", "tileSpacing", SPACING_LABELS, 0, index -> a.onGridAppearanceChanged());
    choiceRow(
        layout,
        "Group photos by",
        "groupMode",
        GROUP_LABELS,
        0,
        index -> {
          refreshCategorySummaries();
          a.onLibraryPreferencesChanged();
        });

    LinearLayout sorting = section(list, "Sorting", false);
    photoSortValue =
        choiceRow(
            sorting,
            "Sort photos",
            "photoSort",
            PHOTO_SORT_LABELS,
            0,
            index -> a.onLibraryPreferencesChanged());
    albumSortValue =
        choiceRow(
            sorting,
            "Sort albums",
            "albumSort",
            ALBUM_SORT_LABELS,
            0,
            index -> a.onLibraryPreferencesChanged());

    LinearLayout indicators = section(list, "Indicators & scrollbar", false);
    switchRow(indicators, "Show tile badges", "showBadges", true, c -> a.onGridAppearanceChanged());
    switchRow(
        indicators,
        "Show favorite hearts",
        "showFavoriteHearts",
        true,
        c -> a.onGridAppearanceChanged());
    switchRow(indicators, "Keep scrollbar visible", "pinnedScrollbar", false, null);
  }

  private void buildViewerPage() {
    LinearLayout list = makeList(addSubPage(Category.VIEWER));
    LinearLayout viewing = section(list, "Viewing", true);
    choiceRow(
        viewing, "Double-tap zoom", "zoom", ZOOM_LABELS, 1, index -> refreshCategorySummaries());
    switchRow(viewing, "Max viewer brightness", "maxViewerBrightness", false, null);
    hdrBrightnessValue =
        choiceRow(
            viewing,
            "HDR brightness",
            "hdrBrightness",
            HDR_LABELS,
            0,
            index -> {
              refreshCategorySummaries();
              a.onHdrSettingsChanged();
            });

    LinearLayout video = section(list, "Video playback", false);
    switchRow(video, "Autoplay videos", "autoplayVideos", true, c -> refreshCategorySummaries());
    switchRow(video, "Start videos muted", "startVideosMuted", false, null);
    switchRow(video, "Loop videos", "loopVideos", false, null);

    LinearLayout motion = section(list, "Motion & feedback", false);
    switchRow(motion, "Animate transitions", "motion", true, this::updateAnimSpeedRowState);
    animSpeedValue =
        choiceRow(motion, "Animation speed", "animSpeed", ANIM_SPEED_LABELS, 2, index -> {});
    animSpeedRow = (View) animSpeedValue.getParent();
    updateAnimSpeedRowState(motionEnabled);
    switchRow(motion, "Haptic feedback", "haptics", true, null);
  }

  private void buildSharingPage() {
    LinearLayout list = makeList(addSubPage(Category.SHARING));
    LinearLayout jxl = section(list, "JPEG XL sharing", true);
    switchRowWithSubtitle(
        jxl,
        a.getString(R.string.share_jxl_convert_title),
        a.getString(R.string.share_jxl_convert_subtitle),
        "shareJxlAsJpeg",
        false,
        enabled -> {
          updateShareQualityRowState(enabled);
          refreshCategorySummaries();
        });
    shareQualityValue =
        choiceRow(
            jxl,
            "JPEG share quality",
            "shareJpegQuality",
            SHARE_QUALITY_LABELS,
            1,
            index -> refreshCategorySummaries());
    shareQualityRow = (View) shareQualityValue.getParent();
    updateShareQualityRowState(shareJxlAsJpeg);
    note(
        list,
        "When a JPEG XL file contains lossless JPEG reconstruction data, Rosper exports the exact"
            + " original JPEG bitstream. Otherwise it renders an sRGB JPEG with EXIF preserved."
            + " Temporary shared files are cleaned automatically after 24 hours.");
  }

  private void buildLibraryPage() {
    LinearLayout list = makeList(addSubPage(Category.LIBRARY));
    LinearLayout sources = section(list, "Sources & access", true);
    actionRow(
        sources,
        a.getString(R.string.menu_import_files),
        "Import photos or videos",
        a::pickFromSettings);
    actionRow(
        sources,
        a.getString(R.string.menu_add_folder),
        "Browse a folder outside MediaStore",
        a::addFolderFromSettings);
    foldersValue = actionRow(sources, "Added folders", a.addedFoldersSummary(), a::manageFolders);
    hiddenAlbumsValue =
        actionRow(sources, "Hidden albums", hiddenAlbumsSummary(), a::manageHiddenAlbums);
    actionRow(sources, "Photo access", "Manage system media permissions", a::permissionsFromSettings);
    actionRow(sources, "Refresh library", "Rescan MediaStore and added folders", a::refreshLibraryFromSettings);

    LinearLayout cache = section(list, "Cache", false);
    cacheSizeValue = actionRow(cache, "Thumbnail cache", cachedSizeText, a::clearThumbnailCache);

    if (Build.VERSION.SDK_INT >= 30) {
      LinearLayout trash = section(list, "Trash", false);
      trashCleanupDivider = addDividerIfNeeded(trash);
      trashCleanupValue =
          actionRowBody(trash, "Clean up expired", "", a::cleanupExpiredTrashDirect);
      trashCleanupRow = (View) trashCleanupValue.getParent();
      trashCleanupRow.setVisibility(View.GONE);
      if (trashCleanupDivider != null) trashCleanupDivider.setVisibility(View.GONE);
      trashSummaryValue = actionRow(trash, "View Trash", a.trashSummaryText(), a::openTrash);
      addTrashScheduleRow(trash);
      if (Build.VERSION.SDK_INT >= 31) {
        trashSilentValue =
            actionRow(
                trash,
                "Silent auto-delete & trash",
                a.canManageMediaSilently()
                    ? "Enabled (no prompts)"
                    : "Tap to allow Media management",
                a::requestManageMediaAccess);
      }
      switchRow(trash, "Remind on launch", "trashLaunchReminder", true, null);
      note(
          list,
          Build.VERSION.SDK_INT >= 31
              ? "Allow Media management so Rosper can auto-delete expired items, move to Trash,"
                  + " and restore without system prompts. Android also empties system Trash"
                  + " automatically after 30 days."
              : "When Trash is open, Rosper asks before permanently deleting items older than"
                  + " this. Android may also empty its system Trash automatically after 30 days.");
    }
  }

  private void updateAnimSpeedRowState(boolean enabled) {
    setRowEnabled(animSpeedRow, enabled);
  }

  private void updateShareQualityRowState(boolean enabled) {
    setRowEnabled(shareQualityRow, enabled);
  }

  private static void setRowEnabled(View row, boolean enabled) {
    if (row == null) return;
    row.setEnabled(enabled);
    row.setClickable(enabled);
    row.setFocusable(enabled);
    row.setAlpha(enabled ? 1f : .45f);
  }

  private String hiddenAlbumsSummary() {
    int count = hiddenAlbums.size();
    return count == 0 ? "None" : count + (count == 1 ? " album" : " albums");
  }

  void refreshCategorySummaries() {
    if (catAppearanceSummary != null) {
      catAppearanceSummary.setText(
          appearanceSummary(choice("theme"), amoledBlack, dynamicColor, blackViewer()));
    }
    if (catGridSummary != null) {
      catGridSummary.setText(gridSummary(photoColumnsChoice, sizeChoice, groupByMonth()));
    }
    if (catViewerSummary != null) {
      catViewerSummary.setText(viewerSummary(zoomChoice, autoplayVideos, hdrBrightnessChoice));
    }
    if (catSharingSummary != null) {
      catSharingSummary.setText(sharingSummary(shareJxlAsJpeg, shareJpegQualityChoice));
    }
    if (catLibrarySummary != null) {
      int folderCount = a.addedFoldersCount();
      int hiddenCount = hiddenAlbums.size();
      int trashCount = a.trashSummary().totalStacks();
      catLibrarySummary.setText(
          librarySummary(folderCount, hiddenCount, trashCount, cachedBytes >= 0 ? cachedSizeText : null));
    }
  }

  void refreshStorageSummary() {
    if (foldersValue != null) foldersValue.setText(a.addedFoldersSummary());
    if (hiddenAlbumsValue != null) hiddenAlbumsValue.setText(hiddenAlbumsSummary());
    if (sizeValue != null) sizeValue.setText(SIZES[sizeChoice]);
    if (photoColumnsValue != null) photoColumnsValue.setText(COLUMN_LABELS[photoColumnsChoice]);
    if (animSpeedValue != null) animSpeedValue.setText(ANIM_SPEED_LABELS[animSpeedChoice]);
    updateAnimSpeedRowState(motionEnabled);
    if (shareQualityValue != null) {
      shareQualityValue.setText(SHARE_QUALITY_LABELS[shareJpegQualityChoice]);
    }
    updateShareQualityRowState(shareJxlAsJpeg);
    if (hdrBrightnessValue != null) hdrBrightnessValue.setText(HDR_LABELS[hdrBrightnessChoice]);
    if (photoSortValue != null) photoSortValue.setText(PHOTO_SORT_LABELS[photoSortChoice]);
    if (albumSortValue != null) albumSortValue.setText(ALBUM_SORT_LABELS[albumSortChoice]);
    refreshCategorySummaries();
    a.refreshCacheSizeLabel(
        bytes -> {
          cachedBytes = bytes;
          cachedSizeText = bytes <= 0L ? "Empty" : Formatter.formatShortFileSize(a, bytes);
          if (cacheSizeValue != null) cacheSizeValue.setText(cachedSizeText);
          refreshCategorySummaries();
        });
  }

  private View addDividerIfNeeded(LinearLayout group) {
    if (group.getChildCount() == 0) return null;
    View divider = new View(a);
    int dividerColor = (a.color(R.color.ink) & 0x00ffffff) | 0x14000000;
    divider.setBackgroundColor(dividerColor);
    var params = new LinearLayout.LayoutParams(-1, Math.max(1, a.dp(0.75f)));
    params.setMarginStart(a.dp(18));
    params.setMarginEnd(a.dp(18));
    group.addView(divider, params);
    return divider;
  }

  private TextView categoryRow(
      LinearLayout group, int iconRes, String titleText, String subtitleText, Runnable click) {
    if (group.getChildCount() > 0) {
      View divider = new View(a);
      int dividerColor = (a.color(R.color.ink) & 0x00ffffff) | 0x14000000;
      divider.setBackgroundColor(dividerColor);
      var params = new LinearLayout.LayoutParams(-1, Math.max(1, a.dp(0.75f)));
      params.setMarginStart(a.dp(70));
      params.setMarginEnd(a.dp(18));
      group.addView(divider, params);
    }
    var row = Ui.row(a);
    Ui.pad(row, 16, 14, 14, 14);
    row.setMinimumHeight(a.dp(72));
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setClickable(true);

    var iconWrap = new ImageView(a);
    iconWrap.setImageResource(iconRes);
    iconWrap.setImageTintList(ColorStateList.valueOf(a.color(R.color.primary)));
    iconWrap.setBackground(Ui.shape(a.color(R.color.selected), a.dp(12)));
    Ui.pad(iconWrap, 9, 9, 9, 9);
    var iconParams = new LinearLayout.LayoutParams(a.dp(40), a.dp(40));
    iconParams.setMarginEnd(a.dp(14));
    row.addView(iconWrap, iconParams);

    var textCol = Ui.column(a);
    TextView title = Ui.label(a, titleText, 16, a.color(R.color.ink));
    title.setTypeface(ROW_TITLE_TYPEFACE);
    textCol.addView(title);
    TextView sub = Ui.label(a, subtitleText, 13, a.color(R.color.muted));
    Ui.pad(sub, 0, 3, 0, 0);
    sub.setMaxLines(2);
    sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
    textCol.addView(sub);
    row.addView(textCol, Ui.weight());

    var chevron = new ImageView(a);
    chevron.setImageResource(R.drawable.ic_dropdown);
    chevron.setImageTintList(ColorStateList.valueOf(a.color(R.color.muted)));
    chevron.setRotation(row.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? 90 : -90);
    chevron.setAlpha(0.7f);
    chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    var chevParams = new LinearLayout.LayoutParams(a.dp(20), a.dp(20));
    chevParams.setMarginStart(a.dp(8));
    row.addView(chevron, chevParams);

    row.setOnClickListener(v -> click.run());
    group.addView(row, -1, -2);
    return sub;
  }

  private void tabRows(LinearLayout group) {
    group.removeAllViews();
    var order = tabs();
    for (int i = 0; i < order.size(); i++) {
      addDividerIfNeeded(group);
      int position = i;
      Destination tab = order.get(i);
      var row = Ui.row(a);
      Ui.pad(row, 18, 2, 8, 2);
      row.setMinimumHeight(a.dp(52));
      if (tab.optional) {
        var toggle = new MaterialSwitch(a);
        toggle.setText(tab.title);
        toggle.setTypeface(ROW_TITLE_TYPEFACE);
        toggle.setTextColor(a.color(R.color.ink));
        toggle.setTextSize(15);
        toggle.setMinimumHeight(a.dp(48));
        toggle.setChecked(shown(tab));
        toggle.setOnCheckedChangeListener(
            (button, checked) -> {
              if (button.isPressed()) a.haptic(toggle, HapticFeedbackConstants.CLOCK_TICK);
              prefs.edit().putBoolean("show" + tab.name(), checked).apply();
              a.updateHomeTabs();
            });
        row.addView(toggle, Ui.weight());
      } else {
        TextView label = Ui.label(a, tab.title, 15, a.color(R.color.ink));
        label.setTypeface(ROW_TITLE_TYPEFACE);
        row.addView(label, Ui.weight());
      }
      for (int step : new int[] {-1, 1}) {
        int target = position + step;
        var move =
            Ui.icon(
                a,
                R.drawable.ic_dropdown,
                "Move " + tab.title + (step < 0 ? " up" : " down"),
                a.color(R.color.ink),
                () -> {
                  Collections.swap(order, position, target);
                  var names = new ArrayList<String>();
                  for (var t : order) names.add(t.name());
                  prefs.edit().putString("tabOrder", String.join(",", names)).apply();
                  tabRows(group);
                  int childIndex = target * 2;
                  if (childIndex >= 0 && childIndex < group.getChildCount()) {
                    View targetRow = group.getChildAt(childIndex);
                    View focusable = targetRow.findViewWithTag(step);
                    if (focusable != null) focusable.requestFocus();
                  }
                  a.haptic(group, HapticFeedbackConstants.CLOCK_TICK);
                  a.updateHomeTabs();
                });
        move.setTag(step);
        move.setRotation(step < 0 ? 180 : 0);
        boolean enabled = target >= 0 && target < order.size();
        move.setEnabled(enabled);
        move.setAlpha(enabled ? 0.85f : .24f);
        row.addView(move, a.dp(40), a.dp(40));
      }
      group.addView(row, -1, -2);
    }
  }

  private LinearLayout cardContainer(LinearLayout list, boolean first) {
    var group = Ui.column(a);
    int cardColor =
        amoledBlack && ThemeColors.isNight(a)
            ? a.color(R.color.tile)
            : MaterialColors.getColor(
                a, com.google.android.material.R.attr.colorSurfaceContainerLow, a.color(R.color.tile));
    int outlineColor =
        (MaterialColors.getColor(
                    a, com.google.android.material.R.attr.colorOutlineVariant, a.color(R.color.muted))
                & 0x00ffffff)
            | 0x26000000;
    GradientDrawable card = Ui.shape(cardColor, a.dp(20));
    card.setStroke(Math.max(1, a.dp(1)), outlineColor);
    group.setBackground(card);
    group.setClipToOutline(true);
    var lp = new LinearLayout.LayoutParams(-1, -2);
    if (first) lp.topMargin = a.dp(8);
    list.addView(group, lp);
    return group;
  }

  private LinearLayout section(LinearLayout list, String name, boolean first) {
    var label = Ui.label(a, name, 13, a.color(R.color.primary));
    label.setTypeface(ROW_TITLE_TYPEFACE);
    label.setLetterSpacing(0.03f);
    Ui.pad(label, 14, first ? 10 : 22, 14, 8);
    list.addView(label);
    return cardContainer(list, false);
  }

  private LinearLayout twoLineRow(
      LinearLayout group, String titleText, String initialValue, int valueColor) {
    var row = Ui.column(a);
    Ui.pad(row, 18, 12, 18, 12);
    row.setMinimumHeight(a.dp(60));
    row.setGravity(Gravity.CENTER_VERTICAL);
    TextView label = Ui.label(a, titleText, 15, a.color(R.color.ink));
    label.setTypeface(ROW_TITLE_TYPEFACE);
    row.addView(label);
    TextView value = Ui.label(a, initialValue, 13, valueColor);
    Ui.pad(value, 0, 3, 0, 0);
    row.addView(value);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    group.addView(row, -1, -2);
    return row;
  }

  private void addTrashScheduleRow(LinearLayout group) {
    addDividerIfNeeded(group);
    var row =
        twoLineRow(
            group,
            "Auto-delete after",
            TRASH_LABELS[choice("trashAutoDelete", TRASH_LABELS.length, 0)],
            a.color(R.color.primary));
    trashScheduleValue = (TextView) row.getChildAt(1);
    trashScheduleSubtitle = Ui.label(a, "", 12, a.color(R.color.muted));
    Ui.pad(trashScheduleSubtitle, 0, 2, 0, 0);
    trashScheduleSubtitle.setVisibility(View.GONE);
    row.addView(trashScheduleSubtitle);
    row.setOnClickListener(v -> showTrashScheduleDialog());
  }

  void refreshTrashSummary() {
    TrashRetention.Summary summary = a.trashSummary();
    if (trashSummaryValue != null) trashSummaryValue.setText(a.trashSummaryText());
    if (trashCleanupRow != null && trashCleanupValue != null) {
      if (summary.expiredStacks() > 0) {
        int n = summary.expiredStacks();
        String size = Formatter.formatShortFileSize(a, summary.expiredBytes());
        trashCleanupValue.setText(
            a.getResources().getQuantityString(R.plurals.trash_items_size, n, n, size));
        trashCleanupRow.setVisibility(View.VISIBLE);
        if (trashCleanupDivider != null) trashCleanupDivider.setVisibility(View.VISIBLE);
      } else {
        trashCleanupRow.setVisibility(View.GONE);
        if (trashCleanupDivider != null) trashCleanupDivider.setVisibility(View.GONE);
      }
    }
    if (trashScheduleValue != null) {
      trashScheduleValue.setText(TRASH_LABELS[choice("trashAutoDelete", TRASH_LABELS.length, 0)]);
    }
    if (trashScheduleSubtitle != null) {
      String subtitle = a.trashScheduleSubtitle(summary);
      if (subtitle.isEmpty()) {
        trashScheduleSubtitle.setVisibility(View.GONE);
      } else {
        trashScheduleSubtitle.setText(subtitle);
        trashScheduleSubtitle.setVisibility(View.VISIBLE);
      }
    }
    if (trashSilentValue != null) {
      trashSilentValue.setText(
          a.canManageMediaSilently() ? "Enabled (no prompts)" : "Tap to allow Media management");
    }
    refreshCategorySummaries();
  }

  private TextView actionRowBody(
      LinearLayout group, String name, String initialValue, Runnable click) {
    var row = twoLineRow(group, name, initialValue, a.color(R.color.primary));
    row.setOnClickListener(v -> click.run());
    return (TextView) row.getChildAt(1);
  }

  private TextView actionRow(LinearLayout group, String name, String initialValue, Runnable click) {
    addDividerIfNeeded(group);
    return actionRowBody(group, name, initialValue, click);
  }

  private TextView choiceRow(
      LinearLayout group, String name, String key, String[] labels, IntConsumer changed) {
    return choiceRow(group, name, key, labels, 1, changed);
  }

  private TextView choiceRow(
      LinearLayout group,
      String name,
      String key,
      String[] labels,
      int fallback,
      IntConsumer changed) {
    addDividerIfNeeded(group);
    int initial = choice(key, labels.length, fallback);
    var row = twoLineRow(group, name, labels[initial], a.color(R.color.muted));
    var value = (TextView) row.getChildAt(1);
    row.setOnClickListener(
        v ->
            showDialog(
                new MaterialAlertDialogBuilder(a)
                    .setTitle(name)
                    .setSingleChoiceItems(
                        labels,
                        choice(key, labels.length, fallback),
                        (dialog, index) -> {
                          prefs.edit().putInt(key, index).apply();
                          syncCache();
                          value.setText(labels[index]);
                          dialog.dismiss();
                          changed.accept(index);
                        })));
    return value;
  }

  private void note(LinearLayout list, String text) {
    var label = Ui.label(a, text, 12, a.color(R.color.muted));
    Ui.pad(label, 14, 10, 14, 4);
    list.addView(label, -1, -2);
  }

  private void switchRow(
      LinearLayout group,
      String name,
      String key,
      boolean initial,
      java.util.function.Consumer<Boolean> changed) {
    addDividerIfNeeded(group);
    var control = new MaterialSwitch(a);
    control.setText(name);
    control.setTypeface(ROW_TITLE_TYPEFACE);
    control.setGravity(Gravity.CENTER_VERTICAL);
    control.setTextSize(15);
    control.setTextColor(a.color(R.color.ink));
    control.setMinHeight(a.dp(56));
    Ui.pad(control, 18, 8, 18, 8);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    control.setBackgroundResource(attr.resourceId);
    control.setChecked(prefs.getBoolean(key, initial));
    control.setOnCheckedChangeListener(
        (button, checked) -> {
          if (button.isPressed()) a.haptic(control, HapticFeedbackConstants.CLOCK_TICK);
          prefs.edit().putBoolean(key, checked).apply();
          syncCache();
          if (changed != null) changed.accept(checked);
        });
    group.addView(control, -1, -2);
  }

  private void switchRowWithSubtitle(
      LinearLayout group,
      String name,
      String subtitleText,
      String key,
      boolean initial,
      java.util.function.Consumer<Boolean> changed) {
    addDividerIfNeeded(group);
    var row = Ui.row(a);
    Ui.pad(row, 18, 12, 16, 12);
    row.setMinimumHeight(a.dp(68));
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setClickable(true);

    var textCol = Ui.column(a);
    TextView title = Ui.label(a, name, 15, a.color(R.color.ink));
    title.setTypeface(ROW_TITLE_TYPEFACE);
    textCol.addView(title);
    TextView subtitle = Ui.label(a, subtitleText, 13, a.color(R.color.muted));
    Ui.pad(subtitle, 0, 3, 0, 0);
    textCol.addView(subtitle);
    var textParams = Ui.weight();
    textParams.setMarginEnd(a.dp(12));
    row.addView(textCol, textParams);

    var toggle = new MaterialSwitch(a);
    toggle.setChecked(prefs.getBoolean(key, initial));
    toggle.setContentDescription(name);
    toggle.setOnCheckedChangeListener(
        (button, checked) -> {
          if (button.isPressed()) a.haptic(toggle, HapticFeedbackConstants.CLOCK_TICK);
          prefs.edit().putBoolean(key, checked).apply();
          syncCache();
          if (changed != null) changed.accept(checked);
        });
    row.setOnClickListener(
        v -> {
          a.haptic(toggle, HapticFeedbackConstants.CLOCK_TICK);
          toggle.setChecked(!toggle.isChecked());
        });
    row.addView(toggle, -2, -2);
    group.addView(row, -1, -2);
  }
}
