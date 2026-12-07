package dev.rosper.gallery;

import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Build;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.widget.NestedScrollView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.util.*;
import java.util.function.IntConsumer;

final class GallerySettings {
  static final int SORT_NEWEST = 0, SORT_OLDEST = 1, SORT_NAME = 2, SORT_SIZE = 3;
  static final int ALBUM_SORT_RECENT = 0, ALBUM_SORT_NAME = 1, ALBUM_SORT_COUNT = 2;
  static final int HDR_FULL = 0, HDR_MEDIUM = 1, HDR_LOW = 2, HDR_OFF = 3;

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
      albumSortChoice;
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
      trashLaunchReminder;
  private volatile Set<String> hiddenAlbums = Set.of();

  private View trashCleanupRow, trashCleanupDivider, animSpeedRow;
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
      albumSortValue;
  private AlertDialog scheduleDialog;
  private final SharedPreferences.OnSharedPreferenceChangeListener listener =
      (sharedPreferences, key) -> syncCache();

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
    prefs.unregisterOnSharedPreferenceChangeListener(listener);
    if (scheduleDialog != null) {
      scheduleDialog.dismiss();
      scheduleDialog = null;
    }
  }

  private void syncCache() {
    sizeChoice = choice("size");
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
        millis, motionEnabled && android.animation.ValueAnimator.areAnimatorsEnabled(), animationSpeed());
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
    new MaterialAlertDialogBuilder(a)
        .setTitle("HDR brightness")
        .setSingleChoiceItems(
            HDR_LABELS,
            hdrBrightnessChoice,
            (d, which) -> {
              prefs.edit().putInt("hdrBrightness", which).apply();
              syncCache();
              if (hdrBrightnessValue != null) hdrBrightnessValue.setText(HDR_LABELS[which]);
              d.dismiss();
              a.onHdrSettingsChanged();
              if (onChanged != null) onChanged.run();
            })
        .show();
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
              dialog.dismiss();
              a.onLibraryPreferencesChanged();
            })
        .show();
  }

  void showTrashScheduleDialog() {
    if (scheduleDialog != null) scheduleDialog.dismiss();
    scheduleDialog =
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
                })
            .setOnDismissListener(d -> scheduleDialog = null)
            .show();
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

  View create() {
    // A NestedScrollView is a nested scrolling child, so scrolling here collapses the
    // AppBarLayout instead of leaving the last rows clipped below the screen.
    var scroll = new NestedScrollView(a);
    scroll.setId(R.id.settings_scroll);
    var list = Ui.column(a);
    int widthDp = a.getResources().getConfiguration().screenWidthDp;
    int sidePad = widthDp >= 680 ? Math.max(16, (widthDp - 640) / 2) : 16;
    Ui.pad(list, sidePad, 0, sidePad, 24);
    scroll.addView(list, new FrameLayout.LayoutParams(-1, -2));

    LinearLayout appearance = section(list, "Appearance");
    choiceRow(
        appearance,
        "Theme",
        "theme",
        new String[] {"Light", "System default", "Dark"},
        index -> a.getDelegate().setLocalNightMode(NIGHT_MODES[index]));
    switchRow(appearance, "Pure black dark theme", "amoledBlack", false, c -> a.recreate());
    if (DynamicColors.isDynamicColorAvailable()) {
      switchRow(appearance, "Dynamic color", "dynamicColor", false, c -> a.recreate());
    }
    choiceRow(
        appearance, "Viewer background", "viewerBackground", VIEWER_BG_LABELS, 0, index -> {});

    LinearLayout gallery = section(list, "Gallery");
    sizeValue =
        choiceRow(
            gallery,
            "Thumbnail size",
            "size",
            SIZES,
            1,
            index -> {
              if (photoColumnsChoice != 0) {
                prefs.edit().putInt("photoColumns", 0).apply();
                syncCache();
                if (photoColumnsValue != null) photoColumnsValue.setText(COLUMN_LABELS[0]);
              }
              a.onLibraryPreferencesChanged();
            });
    photoColumnsValue =
        choiceRow(
            gallery,
            "Photo columns",
            "photoColumns",
            COLUMN_LABELS,
            0,
            index -> a.onLibraryPreferencesChanged());
    choiceRow(
        gallery,
        "Tile corners",
        "tileCorners",
        CORNER_LABELS,
        0,
        index -> a.onGridAppearanceChanged());
    choiceRow(
        gallery,
        "Tile spacing",
        "tileSpacing",
        SPACING_LABELS,
        0,
        index -> a.onGridAppearanceChanged());
    choiceRow(
        gallery,
        "Group photos by",
        "groupMode",
        GROUP_LABELS,
        0,
        index -> a.onLibraryPreferencesChanged());
    switchRow(gallery, "Show tile badges", "showBadges", true, c -> a.onGridAppearanceChanged());
    switchRow(
        gallery,
        "Show favorite hearts",
        "showFavoriteHearts",
        true,
        c -> a.onGridAppearanceChanged());
    switchRow(gallery, "Keep scrollbar visible", "pinnedScrollbar", false, null);

    LinearLayout viewer = section(list, "Motion and gestures");
    choiceRow(viewer, "Double-tap zoom", "zoom", ZOOM_LABELS, 1, index -> {});
    switchRow(
        viewer,
        "Animate transitions",
        "motion",
        true,
        enabled -> updateAnimSpeedRowState(enabled));
    animSpeedValue =
        choiceRow(viewer, "Animation speed", "animSpeed", ANIM_SPEED_LABELS, 2, index -> {});
    animSpeedRow = (View) animSpeedValue.getParent();
    updateAnimSpeedRowState(motionEnabled);
    switchRow(viewer, "Haptic feedback", "haptics", true, null);

    LinearLayout playback = section(list, "Video and viewer");
    switchRow(playback, "Autoplay videos", "autoplayVideos", true, null);
    switchRow(playback, "Start videos muted", "startVideosMuted", false, null);
    switchRow(playback, "Loop videos", "loopVideos", false, null);
    switchRow(playback, "Max viewer brightness", "maxViewerBrightness", false, null);
    hdrBrightnessValue =
        choiceRow(
            playback,
            "HDR brightness",
            "hdrBrightness",
            HDR_LABELS,
            0,
            index -> a.onHdrSettingsChanged());

    LinearLayout librarySection = section(list, "Library and storage");
    photoSortValue =
        choiceRow(
            librarySection,
            "Sort photos",
            "photoSort",
            PHOTO_SORT_LABELS,
            0,
            index -> a.onLibraryPreferencesChanged());
    albumSortValue =
        choiceRow(
            librarySection,
            "Sort albums",
            "albumSort",
            ALBUM_SORT_LABELS,
            0,
            index -> a.onLibraryPreferencesChanged());
    foldersValue =
        actionRow(librarySection, "Added folders", a.addedFoldersSummary(), a::manageFolders);
    hiddenAlbumsValue =
        actionRow(librarySection, "Hidden albums", hiddenAlbumsSummary(), a::manageHiddenAlbums);
    cacheSizeValue =
        actionRow(librarySection, "Thumbnail cache", "Calculating…", a::clearThumbnailCache);

    if (Build.VERSION.SDK_INT >= 30) {
      LinearLayout trash = section(list, "Trash");
      trashCleanupValue = actionRow(trash, "Clean up expired", "", a::cleanupExpiredTrashDirect);
      trashCleanupRow = (View) trashCleanupValue.getParent();
      trashCleanupRow.setVisibility(View.GONE);
      trashSummaryValue = actionRow(trash, "View Trash", a.trashSummaryText(), a::openTrash);
      trashCleanupDivider = trash.getChildAt(trash.getChildCount() - 2);
      trashCleanupDivider.setVisibility(View.GONE);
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
          trash,
          Build.VERSION.SDK_INT >= 31
              ? "Allow Media management so Rosper can auto-delete expired items, move to Trash,"
                  + " and restore without system prompts. Android also empties system Trash"
                  + " automatically after 30 days."
              : "When Trash is open, Rosper asks before permanently deleting items older than"
                  + " this. Android may also empty its system Trash automatically after 30 days.");
      refreshTrashSummary();
    }
    LinearLayout home = section(list, "Home tabs");
    tabRows(home);
    refreshStorageSummary();
    return scroll;
  }

  private void updateAnimSpeedRowState(boolean enabled) {
    if (animSpeedRow == null) return;
    animSpeedRow.setEnabled(enabled);
    animSpeedRow.setClickable(enabled);
    animSpeedRow.setFocusable(enabled);
    animSpeedRow.setAlpha(enabled ? 1f : .45f);
  }

  private String hiddenAlbumsSummary() {
    int count = hiddenAlbums.size();
    return count == 0 ? "None" : count + (count == 1 ? " album" : " albums");
  }

  void refreshStorageSummary() {
    if (foldersValue != null) foldersValue.setText(a.addedFoldersSummary());
    if (hiddenAlbumsValue != null) hiddenAlbumsValue.setText(hiddenAlbumsSummary());
    if (sizeValue != null) sizeValue.setText(SIZES[sizeChoice]);
    if (photoColumnsValue != null) photoColumnsValue.setText(COLUMN_LABELS[photoColumnsChoice]);
    if (animSpeedValue != null) animSpeedValue.setText(ANIM_SPEED_LABELS[animSpeedChoice]);
    updateAnimSpeedRowState(motionEnabled);
    if (hdrBrightnessValue != null) hdrBrightnessValue.setText(HDR_LABELS[hdrBrightnessChoice]);
    if (photoSortValue != null) photoSortValue.setText(PHOTO_SORT_LABELS[photoSortChoice]);
    if (albumSortValue != null) albumSortValue.setText(ALBUM_SORT_LABELS[albumSortChoice]);
    if (cacheSizeValue != null) {
      a.refreshCacheSizeLabel(
          bytes -> {
            if (cacheSizeValue != null) {
              cacheSizeValue.setText(
                  bytes <= 0L ? "Empty" : Formatter.formatShortFileSize(a, bytes));
            }
          });
    }
  }

  private void addDividerIfNeeded(LinearLayout group) {
    if (group.getChildCount() == 0) return;
    View divider = new View(a);
    int dividerColor = (a.color(R.color.ink) & 0x00ffffff) | 0x14000000;
    divider.setBackgroundColor(dividerColor);
    var params = new LinearLayout.LayoutParams(-1, Math.max(1, a.dp(0.5f)));
    params.setMarginStart(a.dp(16));
    params.setMarginEnd(a.dp(16));
    group.addView(divider, params);
  }

  private void tabRows(LinearLayout group) {
    group.removeAllViews();
    var order = tabs();
    for (int i = 0; i < order.size(); i++) {
      addDividerIfNeeded(group);
      int position = i;
      Destination tab = order.get(i);
      var row = Ui.row(a);
      Ui.pad(row, 16, 0, 4, 0);
      row.setMinimumHeight(a.dp(56));
      if (tab.optional) {
        var toggle = new MaterialSwitch(a);
        toggle.setText(tab.title);
        toggle.setTextColor(a.color(R.color.ink));
        toggle.setTextSize(16);
        toggle.setMinimumHeight(a.dp(48));
        toggle.setChecked(shown(tab));
        toggle.setOnCheckedChangeListener(
            (button, checked) -> {
              prefs.edit().putBoolean("show" + tab.name(), checked).apply();
              a.updateHomeTabs();
            });
        row.addView(toggle, Ui.weight());
      } else {
        row.addView(Ui.label(a, tab.title, 16, a.color(R.color.ink)), Ui.weight());
      }
      for (int step : new int[] {-1, 1}) {
        int target = position + step;
        var move =
            Ui.icon(
                a,
                R.drawable.ic_back,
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
                  a.updateHomeTabs();
                });
        move.setTag(step);
        move.setRotation(step < 0 ? 90 : -90);
        boolean enabled = target >= 0 && target < order.size();
        move.setEnabled(enabled);
        move.setAlpha(enabled ? 1f : .28f);
        row.addView(move, a.dp(48), a.dp(48));
      }
      group.addView(row, -1, -2);
    }
  }

  private LinearLayout section(LinearLayout list, String name) {
    var label = Ui.label(a, name, 14, a.color(R.color.primary));
    label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    Ui.pad(label, 6, 20, 0, 8);
    list.addView(label);
    var group = Ui.column(a);
    group.setBackground(Ui.shape(a.color(R.color.tile), a.dp(16)));
    group.setClipToOutline(true);
    list.addView(group, -1, -2);
    return group;
  }

  private void addTrashScheduleRow(LinearLayout group) {
    addDividerIfNeeded(group);
    var row = Ui.row(a);
    Ui.pad(row, 16, 12, 16, 12);
    row.setMinimumHeight(a.dp(58));
    var labels = Ui.column(a);
    labels.setFocusable(false);
    labels.addView(Ui.label(a, "Auto-delete after", 16, a.color(R.color.ink)));
    trashScheduleSubtitle = Ui.label(a, "", 12, a.color(R.color.muted));
    Ui.pad(trashScheduleSubtitle, 0, 3, 8, 0);
    trashScheduleSubtitle.setVisibility(View.GONE);
    labels.addView(trashScheduleSubtitle);
    row.addView(labels, Ui.weight());
    int initial = choice("trashAutoDelete", TRASH_LABELS.length, 0);
    trashScheduleValue = Ui.label(a, TRASH_LABELS[initial], 14, a.color(R.color.primary));
    row.addView(trashScheduleValue);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setOnClickListener(v -> showTrashScheduleDialog());
    group.addView(row, -1, -2);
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
  }

  private TextView actionRow(LinearLayout group, String name, String initialValue, Runnable click) {
    addDividerIfNeeded(group);
    var row = Ui.row(a);
    Ui.pad(row, 16, 12, 16, 12);
    row.setMinimumHeight(a.dp(58));
    row.addView(Ui.label(a, name, 16, a.color(R.color.ink)), Ui.weight());
    var value = Ui.label(a, initialValue, 14, a.color(R.color.primary));
    row.addView(value);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setOnClickListener(v -> click.run());
    group.addView(row, -1, -2);
    return value;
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
    var row = Ui.row(a);
    Ui.pad(row, 16, 12, 16, 12);
    row.setMinimumHeight(a.dp(58));
    row.addView(Ui.label(a, name, 16, a.color(R.color.ink)), Ui.weight());
    int initial = choice(key, labels.length, fallback);
    var value = Ui.label(a, labels[initial], 14, a.color(R.color.primary));
    row.addView(value);
    var attr = new android.util.TypedValue();
    a.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, attr, true);
    row.setBackgroundResource(attr.resourceId);
    row.setFocusable(true);
    row.setOnClickListener(
        v ->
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
                    })
                .show());
    group.addView(row, -1, -2);
    return value;
  }

  private void note(LinearLayout group, String text) {
    var label = Ui.label(a, text, 13, a.color(R.color.muted));
    Ui.pad(label, 16, 4, 16, 16);
    group.addView(label, -1, -2);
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
    control.setGravity(Gravity.CENTER_VERTICAL);
    control.setTextSize(16);
    control.setTextColor(a.color(R.color.ink));
    control.setMinHeight(a.dp(58));
    Ui.pad(control, 16, 8, 16, 8);
    control.setChecked(prefs.getBoolean(key, initial));
    control.setOnCheckedChangeListener(
        (button, checked) -> {
          prefs.edit().putBoolean(key, checked).apply();
          syncCache();
          if (changed != null) changed.accept(checked);
        });
    group.addView(control, -1, -2);
  }
}
