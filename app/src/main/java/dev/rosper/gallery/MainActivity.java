package dev.rosper.gallery;

import android.Manifest;
import android.app.RecoverableSecurityException;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.*;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;
import com.google.android.material.appbar.AppBarLayout;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends AppCompatActivity {
  private static final int PERMISSION = 41,
      OPEN_FILES = 42,
      EXPORT_JPEG = 43,
      OPEN_FOLDER = 44,
      AUTHORIZE_DELETE = 46,
      BATCH_DELETE = 47,
      MOVE_TO_TRASH = 48,
      RESTORE_TRASH = 49,
      SORT_LIBRARY = 50,
      AUTHORIZE_FILE_ACTION = 51,
      SELECT_ITEMS = 52;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService indexer = Executors.newSingleThreadExecutor();
  final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
  final ThreadPoolExecutor viewerWorker =
      viewerPool("rosper-viewer", 2, android.os.Process.THREAD_PRIORITY_DEFAULT);
  final ThreadPoolExecutor viewerPreloader =
      viewerPool("rosper-preload", 1, android.os.Process.THREAD_PRIORITY_DEFAULT + 4);
  final ThreadPoolExecutor viewerDetail =
      viewerPool("rosper-detail", 1, android.os.Process.THREAD_PRIORITY_DEFAULT);
  final ThreadPoolExecutor viewerWarm =
      viewerPool("rosper-warm", 1, android.os.Process.THREAD_PRIORITY_BACKGROUND + android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE);
  final ThreadPoolExecutor viewerMeta =
      viewerPool("rosper-meta", 1, android.os.Process.THREAD_PRIORITY_BACKGROUND);

  private static ThreadPoolExecutor viewerPool(String name, int threads, int priority) {
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            threads,
            threads,
            15L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            task ->
                new Thread(
                    () -> {
                      android.os.Process.setThreadPriority(priority);
                      task.run();
                    },
                    name));
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }
  private final Runnable refresh = this::reload;
  private final Runnable renderInactivePages = this::renderPendingPages;
  private long lastSelfReloadMs;
  private boolean observerRegistered, displayListenerRegistered, lastManageMedia, imeVisible;
  private int appliedColorMode = Integer.MIN_VALUE;
  private float appliedHdrHeadroom = Float.NaN;
  private boolean barsInitialized, lastBarsImmersive, lastBarsLight;
  private final DisplayManager.DisplayListener displayListener =
      new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {}

        @Override
        public void onDisplayRemoved(int displayId) {}

        @Override
        public void onDisplayChanged(int displayId) {
          if (!isDestroyed() && !isFinishing() && displayId == DisplayRefresh.displayId(MainActivity.this)) {
            DisplayRefresh.applyWindow(MainActivity.this);
          }
        }
      };
  private final ContentObserver observer =
      new ContentObserver(main) {
        @Override
        public void onChange(boolean self) {
          if (SystemClock.uptimeMillis() - lastSelfReloadMs < 600L
              && Build.VERSION.SDK_INT >= 30
              && lastMediaStoreGen >= 0L
              && Library.mediaStoreGeneration(MainActivity.this) == lastMediaStoreGen) {
            return;
          }
          libraryDirty = true;
          main.removeCallbacks(refresh);
          main.postDelayed(refresh, 400);
        }
      };
  private volatile int generation;
  private Destination tab = Destination.PHOTOS, homeTab = Destination.PHOTOS, headerTab;
  private int filter;
  private String query = "", appliedQuery = "";
  private final Runnable applySearch = this::applySearch;
  private String folder, restoreUri, loadError;
  private long restoreVideoPos = -1L, lastMediaStoreGen = -1L;
  private int restoreScrollPos = -1, restoreScrollOffset;
  private Boolean restoreVideoPlaying;
  private boolean loaded, libraryDirty = true;
  private int predictiveBackMode;
  private Destination predictiveBackDest;
  private TextView scrollBubble, trashScrollBubble;
  Images images;
  GallerySettings settings;
  final DisplayRefresh.MotionLock motionRefreshLock = new DisplayRefresh.MotionLock();
  private final Object albumLockToken = new Object();
  private final Object standaloneLockToken = new Object();
  private final Object predictiveBackLockToken = new Object();
  private ScrollHandle scrollHandle, trashScrollHandle;
  private View optionsButton, standaloneScrim;
  private com.google.android.material.button.MaterialButton searchFilterButton;
  private final LinkedHashMap<Uri, Library.Item> selection = new LinkedHashMap<>();
  private boolean selectMode, preparingShare;
  private String restoreSettingsCategory;
  private Set<String> restoreSelection = new HashSet<>();
  private LinearLayout libraryBar, standaloneBar, selectionBar, homeContainer;
  private TextView selectionCount, selectionSelectAll;
  private ImageButton selectionFavorite;
  private View selectionShare, selectionRestore;
  private ImageButton selectionDelete, trashRestoreAll, trashDeleteAll;
  private AppBarLayout header, standaloneHeader;
  private final ArrayList<Uri> pendingBatch = new ArrayList<>();
  private final ArrayList<Uri> pendingTrashTargets = new ArrayList<>();
  private final ArrayList<Uri> pendingDirectDeletes = new ArrayList<>();
  private final ArrayList<Uri> pendingFileActions = new ArrayList<>();
  private final ArrayList<Uri> pendingFileActionUndo = new ArrayList<>();
  private final ArrayList<Uri> pendingFileActionDirectDeletes = new ArrayList<>();
  private Uri pendingFileActionUri;
  private int pendingActionCount,
      pendingFileActionCode,
      pendingFileActionDoneCount,
      pendingFileActionFailedCount;
  private boolean pendingFileActionSecurityError;
  private final ArrayDeque<Uri> remainingDeletes = new ArrayDeque<>();
  private boolean resolvingTrash, autoDeleteShowing, launchReminderShown, deletingSilently;
  private TrashRetention retention;
  private TrashRetention.Summary trashSummary = TrashRetention.Summary.EMPTY;
  private AlertDialog autoDeleteDialog;
  private Snackbar activeSnackbar;
  private final EnumMap<Destination, LibraryPage> pages = new EnumMap<>(Destination.class);
  private float density;
  private int headerOffset,
      standaloneHeaderOffset,
      albumIndexShift,
      albumFolderShift,
      standalonePagerShift,
      standalonePageShift;
  private RecyclerView.RecycledViewPool tilePool;
  private ViewPager2 pager;
  private List<Destination> homeTabs = List.of();
  private boolean syncingTabs;
  private FrameLayout root, library, standaloneHost;
  private Insets safeArea = Insets.NONE;
  private TextView title, count, standaloneTitle, standaloneCount;
  private LibrarySearch search;
  private ImageButton libraryBack;
  private BottomNavigationView nav;
  private Viewer viewer;
  private PhotoEditor photoEditor;
  private VideoEditor videoEditor;
  private final ArrayList<Viewer> closingViewers = new ArrayList<>();
  private boolean refreshFavorites;
  private LibraryPage albumFolder;
  private android.animation.ValueAnimator albumMotion, standaloneMotion;
  private OneShotPreDrawListener albumPreDraw, standalonePreDraw;
  private Destination standaloneDest;
  private boolean selectionBarLayerActive;
  private float albumProgress, standaloneProgress, standaloneBackStart = 1f;
  private List<Library.Stack> stacks = List.of();
  private List<Library.Stack> trashed = List.of();
  private Set<String> favorites;
  private String pendingExport;
  private Uri pendingDelete;

  int color(int id) {
    return ThemeColors.resolve(
        this,
        id,
        settings != null && settings.dynamicColor(),
        settings != null && settings.amoledBlack());
  }

  int dp(float n) {
    return Math.round(n * density);
  }

  void haptic(View view, int feedback) {
    if (settings != null && settings.hapticsEnabled() && view != null) {
      view.performHapticFeedback(feedback);
    }
  }

  void hapticConfirm(View view) {
    int code =
        Build.VERSION.SDK_INT >= 30
            ? HapticFeedbackConstants.CONFIRM
            : HapticFeedbackConstants.CONTEXT_CLICK;
    haptic(view, code);
  }

  @Override
  public void onCreate(Bundle state) {
    density = getResources().getDisplayMetrics().density;
    settings = new GallerySettings(this);
    getDelegate().setLocalNightMode(settings.nightMode());
    super.onCreate(state);
    ThemeColors.applyIfEnabled(this, settings.dynamicColor());
    applyLibraryWindowHdr();
    if (state != null) {
      var savedSelection = state.getStringArrayList("selection");
      if (savedSelection != null) restoreSelection.addAll(savedSelection);
      var batch = state.<Uri>getParcelableArrayList("batch");
      if (batch != null) pendingBatch.addAll(batch);
      var targets = state.<Uri>getParcelableArrayList("trashTargets");
      if (targets != null) pendingTrashTargets.addAll(targets);
      var direct = state.<Uri>getParcelableArrayList("directDeletes");
      if (direct != null) pendingDirectDeletes.addAll(direct);
      var fileActions = state.<Uri>getParcelableArrayList("fileActions");
      if (fileActions != null) pendingFileActions.addAll(fileActions);
      var fileUndo = state.<Uri>getParcelableArrayList("fileActionUndo");
      if (fileUndo != null) pendingFileActionUndo.addAll(fileUndo);
      var fileDirect = state.<Uri>getParcelableArrayList("fileActionDirectDeletes");
      if (fileDirect != null) pendingFileActionDirectDeletes.addAll(fileDirect);
      if (state.getString("fileActionUri") != null) {
        pendingFileActionUri = Uri.parse(state.getString("fileActionUri"));
      }
      pendingActionCount = state.getInt("actionCount", 0);
      pendingFileActionCode = state.getInt("fileActionCode", 0);
      pendingFileActionDoneCount = state.getInt("fileActionDoneCount", 0);
      pendingFileActionFailedCount = state.getInt("fileActionFailedCount", 0);
      pendingFileActionSecurityError = state.getBoolean("fileActionSecurityError", false);
      launchReminderShown = state.getBoolean("launchReminderShown", false);
      var queue = state.<Uri>getParcelableArrayList("deleteQueue");
      if (queue != null) remainingDeletes.addAll(queue);
      tab = Destination.fromId(state.getInt("tab", R.id.photos));
      homeTab = tab.isHome() ? tab : Destination.fromId(state.getInt("homeTab", R.id.photos));
      restoreSettingsCategory = state.getString("settingsCategory");
      filter = state.getInt("filter");
      query = state.getString("search", "");
      appliedQuery = normalizeQuery(query);
      folder = state.getString("folder");
      restoreUri = state.getString("viewer");
      restoreVideoPos = state.getLong("viewerVideoPos", -1L);
      if (state.containsKey("viewerVideoPlaying")) {
        restoreVideoPlaying = state.getBoolean("viewerVideoPlaying");
      }
      restoreScrollPos = state.getInt("scrollPos", -1);
      restoreScrollOffset = state.getInt("scrollOffset", 0);
      pendingExport = state.getString("export");
      if (state.getString("delete") != null) pendingDelete = Uri.parse(state.getString("delete"));
    }
    retention = new TrashRetention(this);
    favorites =
        new HashSet<>(getSharedPreferences("library", 0).getStringSet("favorites", Set.of()));
    images = new Images(this);
    root = new FrameLayout(this);
    root.setBackgroundColor(color(R.color.surface));
    WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
    ViewCompat.setOnApplyWindowInsetsListener(
        root,
        (v, insets) -> {
          safeArea =
              insets.getInsetsIgnoringVisibility(
                  WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
          int imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
          imeVisible = imeBottom > safeArea.bottom;
          int bottom = Math.max(safeArea.bottom, imeBottom);
          library.setPadding(safeArea.left, safeArea.top, safeArea.right, bottom);
          updateNavVisibility();
          if (viewer != null) viewer.insets(safeArea);
          if (photoEditor != null) photoEditor.insets(safeArea);
          if (videoEditor != null) videoEditor.insets(safeArea);
          return WindowInsetsCompat.CONSUMED;
        });
    getOnBackPressedDispatcher()
        .addCallback(
            this,
            new androidx.activity.OnBackPressedCallback(true) {
              @Override
              public void handleOnBackStarted(androidx.activity.BackEventCompat event) {
                onPredictiveBackStarted();
              }

              @Override
              public void handleOnBackProgressed(androidx.activity.BackEventCompat event) {
                onPredictiveBackProgressed(event.getProgress());
              }

              @Override
              public void handleOnBackCancelled() {
                onPredictiveBackCancelled();
              }

              @Override
              public void handleOnBackPressed() {
                int prevMode = predictiveBackMode;
                predictiveBackMode = 0;
                predictiveBackDest = null;
                try {
                  back();
                } finally {
                  if (prevMode != 0) motionRefreshLock.release(predictiveBackLockToken);
                }
              }
            });
    DisplayRefresh.syncTargetRate(this);
    buildLibrary();
    if (restoreSettingsCategory != null && settings != null) {
      settings.restoreCategory(GallerySettings.Category.fromName(restoreSettingsCategory));
      restoreSettingsCategory = null;
      if (tab == Destination.SETTINGS && standaloneTitle != null) {
        standaloneTitle.setText(settings.activeTitle());
      }
    }
    if (DisplayRefresh.needsOemMotionWorkaround()) {
      View motionKeepalive = new View(this);
      motionKeepalive.setClickable(false);
      motionKeepalive.setFocusable(false);
      motionKeepalive.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      motionKeepalive.setVisibility(View.INVISIBLE);
      DisplayRefresh.requestHighFrameRate(motionKeepalive);
      root.addView(motionKeepalive, -1, -1);
      motionRefreshLock.attachKeepalive(motionKeepalive);
    }
    setContentView(root);
    DisplayRefresh.applyWindow(this);
    getWindow().setBackgroundDrawable(null);
    bars(false);
    lastManageMedia = canManageMediaSilently();
    if (state == null
        && Intent.ACTION_VIEW.equals(getIntent().getAction())
        && getIntent().getData() != null) openExternal(getIntent().getData());
  }

  @Override
  public void onAttachedToWindow() {
    super.onAttachedToWindow();
    DisplayRefresh.applyWindow(this);
  }

  @Override
  public void onWindowFocusChanged(boolean hasFocus) {
    super.onWindowFocusChanged(hasFocus);
    if (hasFocus && !isDestroyed() && !isFinishing()) {
      DisplayRefresh.applyWindow(this);
    }
  }

  int safeAreaWidth() {
    int total = getResources().getDisplayMetrics().widthPixels;
    return Math.max(1, total - safeArea.left - safeArea.right);
  }

  HashSet<Uri> selectionSnapshot() {
    return new HashSet<>(selection.keySet());
  }

  private void updateNavVisibility() {
    if (nav == null) return;
    boolean show = homeTabs.size() > 1 && !imeVisible;
    int vis = show ? View.VISIBLE : View.GONE;
    if (nav.getVisibility() != vis) nav.setVisibility(vis);
  }

  private void onPredictiveBackStarted() {
    if (predictiveBackMode != 0) motionRefreshLock.release(predictiveBackLockToken);
    predictiveBackMode = 0;
    predictiveBackDest = null;
    if (photoEditor != null || videoEditor != null || settings.duration(1) == 0) return;
    if (viewer != null) {
      predictiveBackMode = 1;
    } else if (!selecting() && !tab.isHome()) {
      predictiveBackMode = 2;
      predictiveBackDest = tab;
      cancelStandaloneMotion();
      standaloneDest = tab;
      standaloneBackStart = standaloneProgress > 0f ? standaloneProgress : 1f;
      homeContainer.setVisibility(View.VISIBLE);
      standaloneScrim.setVisibility(View.VISIBLE);
      standaloneHost.setVisibility(View.VISIBLE);
    } else if (!selecting() && tab == Destination.ALBUMS && folder != null) {
      predictiveBackMode = 3;
      cancelAlbumMotion();
      pages.get(Destination.ALBUMS).content.setVisibility(View.VISIBLE);
      albumFolder.view.setVisibility(View.VISIBLE);
    }
    if (predictiveBackMode != 0) {
      motionRefreshLock.acquire(predictiveBackLockToken, root);
    }
  }

  private void onPredictiveBackProgressed(float progress) {
    float p = Math.max(0f, Math.min(1f, progress));
    if (predictiveBackMode != 0) {
      motionRefreshLock.pulse(predictiveBackLockToken, root);
    }
    if (predictiveBackMode == 1 && viewer != null) {
      viewer.previewBack(p);
    } else if (predictiveBackMode == 2 && predictiveBackDest != null) {
      setStandaloneProgress(standaloneBackStart * (1f - p));
    } else if (predictiveBackMode == 3 && folder != null) {
      setAlbumProgress(1f - p);
    }
  }

  private void onPredictiveBackCancelled() {
    int mode = predictiveBackMode;
    Destination dest = predictiveBackDest;
    predictiveBackMode = 0;
    predictiveBackDest = null;
    try {
      if (mode == 1 && viewer != null) {
        viewer.cancelBackPreview();
      } else if (mode == 2 && dest != null) {
        animateStandalone(dest, true, true);
      } else if (mode == 3 && folder != null) {
        animateAlbum(true, true);
      }
    } finally {
      if (mode != 0) motionRefreshLock.release(predictiveBackLockToken);
    }
  }

  @Override
  public void onConfigurationChanged(android.content.res.Configuration newConfig) {
    super.onConfigurationChanged(newConfig);
    density = getResources().getDisplayMetrics().density;
    albumIndexShift = dp(22);
    albumFolderShift = dp(32);
    standalonePagerShift = dp(24);
    standalonePageShift = dp(48);
    onLibraryPreferencesChanged();
  }

  private void bars(boolean immersive) {
    boolean light =
        (photoEditor != null || videoEditor != null || viewer == null || !viewer.usesDarkBars())
            && (getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                != android.content.res.Configuration.UI_MODE_NIGHT_YES;
    WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(getWindow(), root);
    if (!barsInitialized) {
      controller.setSystemBarsBehavior(
          WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }
    if (!barsInitialized || light != lastBarsLight) {
      controller.setAppearanceLightStatusBars(light);
      controller.setAppearanceLightNavigationBars(light);
      lastBarsLight = light;
    }
    if (!barsInitialized || immersive != lastBarsImmersive) {
      if (immersive) controller.hide(WindowInsetsCompat.Type.systemBars());
      else controller.show(WindowInsetsCompat.Type.systemBars());
      lastBarsImmersive = immersive;
    }
    barsInitialized = true;
  }

  void viewerChrome(boolean shown) {
    if (viewer != null) bars(!shown);
  }

  private void buildLibrary() {
    tilePool = new RecyclerView.RecycledViewPool();
    tilePool.setMaxRecycledViews(0, 12);
    tilePool.setMaxRecycledViews(1, 80);
    albumIndexShift = dp(22);
    albumFolderShift = dp(32);
    standalonePagerShift = dp(24);
    standalonePageShift = dp(48);
    library = new FrameLayout(this);
    DisplayRefresh.requestHighFrameRate(library);
    DisplayRefresh.requestHighFrameRate(root);
    library.setFocusableInTouchMode(true);
    root.addView(library, -1, -1);
    homeContainer = Ui.column(this);
    DisplayRefresh.requestHighFrameRate(homeContainer);
    library.addView(homeContainer, -1, -1);
    selectionBar = Ui.row(this);
    selectionBar.setBackgroundColor(color(R.color.surface));
    selectionBar.setClickable(false);
    selectionBar.setAlpha(0f);
    selectionBar.setVisibility(View.INVISIBLE);
    selectionBar.addView(
        Ui.icon(
            this, R.drawable.ic_back, "Clear selection", color(R.color.ink), this::clearSelection),
        dp(48),
        dp(48));
    selectionCount = Ui.label(this, "", 17, color(R.color.ink));
    selectionCount.setSingleLine();
    selectionCount.setEllipsize(android.text.TextUtils.TruncateAt.END);
    selectionBar.addView(selectionCount, Ui.weight());
    selectionSelectAll = Ui.label(this, "All", 14, color(R.color.primary));
    selectionSelectAll.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    selectionSelectAll.setGravity(Gravity.CENTER);
    Ui.pad(selectionSelectAll, 12, 0, 12, 0);
    var selectAllAttr = new android.util.TypedValue();
    getTheme()
        .resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, selectAllAttr, true);
    selectionSelectAll.setBackgroundResource(selectAllAttr.resourceId);
    selectionSelectAll.setContentDescription("Select all items");
    selectionSelectAll.setTooltipText("Select all items");
    selectionSelectAll.setOnClickListener(v -> toggleSelectAll());
    selectionBar.addView(selectionSelectAll, -2, dp(48));
    selectionFavorite =
        Ui.icon(
            this,
            R.drawable.ic_heart_outline,
            "Favorite selected items",
            color(R.color.ink),
            this::favoriteSelection);
    selectionBar.addView(selectionFavorite, dp(48), dp(48));
    selectionShare =
        Ui.icon(
            this,
            R.drawable.ic_share,
            "Share",
            color(R.color.ink),
            () -> shareItems(List.copyOf(selection.values())));
    selectionBar.addView(selectionShare, dp(48), dp(48));
    selectionRestore =
        Ui.icon(
            this,
            R.drawable.ic_restore,
            "Restore",
            color(R.color.ink),
            () -> {
              if (selection.isEmpty()) return;
              var uris = List.copyOf(selection.keySet());
              trashRequest(uris, uris, uris.size(), RESTORE_TRASH);
            });
    selectionBar.addView(selectionRestore, dp(48), dp(48));
    selectionDelete =
        Ui.icon(this, R.drawable.ic_delete, "Delete", color(R.color.ink), this::deleteSelection);
    selectionBar.addView(selectionDelete, dp(48), dp(48));
    var coordinator = new androidx.coordinatorlayout.widget.CoordinatorLayout(this);
    homeContainer.addView(coordinator, new LinearLayout.LayoutParams(-1, 0, 1));
    header = new AppBarLayout(this);
    DisplayRefresh.requestHighFrameRate(header);
    header.setBackgroundColor(color(R.color.surface));
    header.addOnOffsetChangedListener((bar, offset) -> headerOffset = offset);
    coordinator.addView(header, -1, -2);
    var headerColumn = Ui.column(this);
    var headerParams = new AppBarLayout.LayoutParams(-1, -2);
    headerParams.setScrollFlags(
        AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL
            | AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS
            | AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP);
    header.addView(headerColumn, headerParams);
    libraryBar = Ui.row(this);
    Ui.pad(libraryBar, 16, 6, 12, 4);
    libraryBar.setMinimumHeight(dp(58));
    headerColumn.addView(libraryBar, -1, -2);
    libraryBack =
        Ui.icon(
            this,
            R.drawable.ic_back,
            "Back to albums",
            color(R.color.ink),
            this::closeAlbumOrBack);
    var backParams = new LinearLayout.LayoutParams(dp(40), dp(40));
    backParams.setMarginEnd(dp(6));
    libraryBar.addView(libraryBack, backParams);
    var titleStack = Ui.column(this);
    titleStack.setGravity(Gravity.CENTER_VERTICAL);
    title = Ui.label(this, "Photos", 26, color(R.color.ink));
    title.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    title.setLetterSpacing(-0.02f);
    title.setSingleLine();
    title.setEllipsize(android.text.TextUtils.TruncateAt.END);
    titleStack.addView(title, -1, -2);
    count = Ui.label(this, "", 12, color(R.color.muted));
    count.setSingleLine();
    count.setEllipsize(android.text.TextUtils.TruncateAt.END);
    Ui.pad(count, 1, 2, 0, 0);
    titleStack.addView(count, -1, -2);
    var titleStackParams = new LinearLayout.LayoutParams(0, -2, 1f);
    titleStackParams.setMarginEnd(dp(10));
    libraryBar.addView(titleStack, titleStackParams);
    optionsButton =
        Ui.icon(this, R.drawable.ic_more, "Library options", color(R.color.ink), this::options);
    styleTonalIconButton(optionsButton);
    libraryBar.addView(optionsButton, dp(40), dp(40));
    search =
        new LibrarySearch(
            this,
            filter,
            query,
            text -> {
              query = text;
              main.removeCallbacks(applySearch);
              main.postDelayed(applySearch, 125);
            },
            selected -> {
              filter = selected;
              updateSearchFilterStyle();
              applySearch();
            });
    styleSearchBar();
    headerColumn.addView(search.view, -1, -2);
    pager = new ViewPager2(this);
    DisplayRefresh.requestHighFrameRate(pager);
    pager.setOffscreenPageLimit(1);
    pager.setPageTransformer(
        (page, position) -> {
          float abs = Math.min(1f, Math.abs(position));
          if (abs == 0f || settings.duration(1) == 0) {
            page.setAlpha(1f);
            page.setScaleX(1f);
            page.setScaleY(1f);
          } else {
            page.setAlpha(1f - .14f * abs);
            float scale = 1f - .022f * abs;
            page.setScaleX(scale);
            page.setScaleY(scale);
          }
        });
    RecyclerView pagerRecycler = (RecyclerView) pager.getChildAt(0);
    DisplayRefresh.requestHighFrameRate(pagerRecycler);
    pagerRecycler.setItemAnimator(null);
    var scrollParams = new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(-1, -1);
    scrollParams.setBehavior(
        new com.google.android.material.appbar.AppBarLayout.ScrollingViewBehavior());
    coordinator.addView(pager, scrollParams);
    for (Destination destination : Destination.values())
      pages.put(destination, new LibraryPage(destination));
    albumFolder = new LibraryPage(Destination.ALBUMS, true);
    DisplayRefresh.requestHighFrameRate(albumFolder.view);
    var albums = pages.get(Destination.ALBUMS);
    DisplayRefresh.requestHighFrameRate(albums.content);
    albumFolder.view.setBackgroundColor(color(R.color.surface));
    albums.view.addView(albumFolder.view, -1, -1);
    finishAlbum(folder != null);
    scrollHandle = new ScrollHandle(this, header, pager);
    var handleParams =
        new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(dp(48), -1);
    handleParams.gravity = Gravity.END;
    coordinator.addView(scrollHandle, handleParams);
    scrollBubble = makeScrollBubble();
    var bubbleParams = new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(-2, -2);
    bubbleParams.gravity = Gravity.END | Gravity.TOP;
    bubbleParams.setMarginEnd(dp(50));
    coordinator.addView(scrollBubble, bubbleParams);
    scrollHandle.setBubble(scrollBubble);
    nav = new BottomNavigationView(this);
    if (settings.amoledBlack() && ThemeColors.isNight(this))
      nav.setBackgroundColor(color(R.color.surface));
    nav.setItemHorizontalTranslationEnabled(false);
    nav.setLabelVisibilityMode(BottomNavigationView.LABEL_VISIBILITY_LABELED);
    nav.setOnItemSelectedListener(
        item -> {
          if (syncingTabs) return true;
          int position = homeTabs.indexOf(Destination.fromId(item.getItemId()));
          if (position >= 0) pager.setCurrentItem(position, settings.duration(1) > 0);
          return true;
        });
    pager.registerOnPageChangeCallback(
        new ViewPager2.OnPageChangeCallback() {
          @Override
          public void onPageSelected(int position) {
            if (!syncingTabs && tab.isHome() && position < homeTabs.size())
              selectTab(homeTabs.get(position));
          }

          @Override
          public void onPageScrollStateChanged(int state) {
            if (!syncingTabs && state == ViewPager2.SCROLL_STATE_IDLE && tab != headerTab)
              updateHeader();
          }
        });
    homeContainer.addView(nav);

    standaloneScrim = new View(this);
    standaloneScrim.setBackgroundColor(0xFF000000);
    standaloneScrim.setAlpha(0f);
    standaloneScrim.setVisibility(View.GONE);
    standaloneScrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    library.addView(standaloneScrim, -1, -1);

    standaloneHost = new FrameLayout(this);
    DisplayRefresh.requestHighFrameRate(standaloneHost);
    standaloneHost.setBackgroundColor(color(R.color.surface));
    standaloneHost.setClickable(true);
    standaloneHost.setVisibility(View.GONE);
    var standaloneCoordinator = new androidx.coordinatorlayout.widget.CoordinatorLayout(this);
    standaloneHost.addView(standaloneCoordinator, -1, -1);
    standaloneHeader = new AppBarLayout(this);
    DisplayRefresh.requestHighFrameRate(standaloneHeader);
    standaloneHeader.setBackgroundColor(color(R.color.surface));
    standaloneHeader.addOnOffsetChangedListener((bar, offset) -> standaloneHeaderOffset = offset);
    standaloneCoordinator.addView(standaloneHeader, -1, -2);
    standaloneBar = Ui.row(this);
    Ui.pad(standaloneBar, 10, 4, 12, 4);
    var standaloneBarParams = new AppBarLayout.LayoutParams(-1, dp(56));
    standaloneBarParams.setScrollFlags(
        AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL
            | AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS
            | AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP);
    standaloneHeader.addView(standaloneBar, standaloneBarParams);
    standaloneBar.addView(
        Ui.icon(this, R.drawable.ic_back, "Back to library", color(R.color.ink), this::back),
        dp(44),
        dp(44));
    standaloneTitle = Ui.label(this, "", 22, color(R.color.ink));
    standaloneTitle.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    standaloneTitle.setLetterSpacing(-0.015f);
    standaloneTitle.setSingleLine();
    standaloneTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
    var standaloneTitleParams = Ui.weight();
    standaloneTitleParams.setMarginStart(dp(4));
    standaloneBar.addView(standaloneTitle, standaloneTitleParams);
    standaloneCount = Ui.label(this, "", 12, color(R.color.muted));
    Ui.pad(standaloneCount, 4, 0, 6, 0);
    standaloneBar.addView(standaloneCount);
    trashRestoreAll =
        Ui.icon(
            this,
            R.drawable.ic_restore,
            "Restore all from Trash",
            color(R.color.ink),
            this::restoreAllFromTrash);
    standaloneBar.addView(trashRestoreAll, dp(48), dp(48));
    trashDeleteAll =
        Ui.icon(
            this,
            R.drawable.ic_delete,
            "Delete all from Trash",
            color(R.color.ink),
            this::deleteAllFromTrash);
    standaloneBar.addView(trashDeleteAll, dp(48), dp(48));
    for (Destination destination : List.of(Destination.SETTINGS, Destination.TRASH)) {
      var params = new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(-1, -1);
      params.setBehavior(
          new com.google.android.material.appbar.AppBarLayout.ScrollingViewBehavior());
      View pageView = pages.get(destination).view;
      pageView.setBackgroundColor(color(R.color.surface));
      pageView.setVisibility(View.GONE);
      standaloneCoordinator.addView(pageView, params);
    }
    trashScrollHandle =
        new ScrollHandle(this, standaloneHeader, pages.get(Destination.TRASH).view);
    var trashHandleParams =
        new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(dp(48), -1);
    trashHandleParams.gravity = Gravity.END;
    standaloneCoordinator.addView(trashScrollHandle, trashHandleParams);
    trashScrollBubble = makeScrollBubble();
    var trashBubbleParams =
        new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(-2, -2);
    trashBubbleParams.gravity = Gravity.END | Gravity.TOP;
    trashBubbleParams.setMarginEnd(dp(50));
    standaloneCoordinator.addView(trashScrollBubble, trashBubbleParams);
    trashScrollHandle.setBubble(trashScrollBubble);
    library.addView(standaloneHost, -1, -1);

    library.addView(selectionBar, new FrameLayout.LayoutParams(-1, dp(60), Gravity.TOP));
    updateHomeTabs();
    refreshLibrary();
  }

  private TextView makeScrollBubble() {
    TextView bubble = Ui.label(this, "", 13, color(R.color.on_primary));
    bubble.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    bubble.setBackground(Ui.shape(color(R.color.primary), dp(18)));
    bubble.setElevation(dp(4));
    Ui.pad(bubble, 14, 8, 14, 8);
    bubble.setSingleLine();
    bubble.setAlpha(0f);
    bubble.setVisibility(View.INVISIBLE);
    bubble.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    return bubble;
  }

  void updateHomeTabs() {
    var order = settings.tabs();
    order.removeIf(destination -> !settings.shown(destination));
    boolean unchanged = order.equals(homeTabs) && pager.getAdapter() != null;
    homeTabs = order;
    if (!homeTabs.contains(homeTab)) homeTab = Destination.PHOTOS;
    if (tab.isHome()) tab = homeTab;
    if (unchanged) {
      updateHeader();
      return;
    }
    syncingTabs = true;
    pager.setOffscreenPageLimit(Math.max(1, homeTabs.size() - 1));
    var adapter =
        new RecyclerView.Adapter<PageHolder>() {
          @Override
          public int getItemCount() {
            return order.size();
          }

          @Override
          public long getItemId(int position) {
            return order.get(position).id;
          }

          @Override
          public PageHolder onCreateViewHolder(ViewGroup parent, int type) {
            return new PageHolder(MainActivity.this);
          }

          @Override
          public void onBindViewHolder(PageHolder holder, int position) {
            FrameLayout page = pages.get(order.get(position)).view;
            if (page.getParent() instanceof ViewGroup old) old.removeView(page);
            FrameLayout container = (FrameLayout) holder.itemView;
            container.removeAllViews();
            container.addView(page, -1, -1);
          }
        };
    adapter.setHasStableIds(true);
    pager.setAdapter(adapter);
    nav.getMenu().clear();
    for (int i = 0; i < homeTabs.size(); i++) {
      var destination = homeTabs.get(i);
      nav.getMenu().add(0, destination.id, i, destination.title).setIcon(destination.icon);
    }
    pager.setCurrentItem(homeTabs.indexOf(homeTab), false);
    nav.setSelectedItemId(homeTab.id);
    syncingTabs = false;
    updateNavVisibility();
    updateHeader();
  }

  private static final class PageHolder extends RecyclerView.ViewHolder {
    PageHolder(Context context) {
      super(new FrameLayout(context));
      itemView.setLayoutParams(new RecyclerView.LayoutParams(-1, -1));
    }
  }

  private void selectTab(Destination destination) {
    if (tab != destination) {
      Timeline previous = activePage().timeline;
      boolean clearedSelection = false;
      if (selecting()) {
        selectMode = false;
        selection.clear();
        if (previous != null) previous.updateSelection();
        clearedSelection = true;
      }
      if (tab == Destination.SETTINGS && destination != Destination.SETTINGS && settings != null) {
        settings.resetToHome();
      }
      if (previous != null) previous.view.stopScroll();
      search.finishEditing();
      tab = destination;
      if (tab.isHome()) {
        homeTab = tab;
        syncingTabs = true;
        nav.setSelectedItemId(tab.id);
        syncingTabs = false;
      }
      if (clearedSelection) updateSelectionBar();
    }
    if (pager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) updateHeader();
    if (tab == Destination.TRASH) main.post(this::maybeAutoDeleteTrash);
  }

  private void updateHeader() {
    Destination previousTab = headerTab;
    headerTab = tab;
    var page = activePage();
    page.ensureRendered();
    if (tab == Destination.SETTINGS) {
      settings.refreshTrashSummary();
      settings.refreshStorageSummary();
    }
    boolean home = tab.isHome();
    boolean inAlbum = tab == Destination.ALBUMS && folder != null;
    if (home) {
      if (headerOffset != 0) header.setExpanded(true, false);
      boolean backAppearing =
          previousTab != null && previousTab.isHome() && inAlbum && libraryBack.getVisibility() != View.VISIBLE;
      libraryBack.animate().cancel();
      libraryBack.setVisibility(inAlbum ? View.VISIBLE : View.GONE);
      libraryBack.setContentDescription("Back to albums");
      libraryBack.setTooltipText("Back to albums");
      if (backAppearing) {
        int backDur = settings.duration(180);
        if (backDur > 0) {
          libraryBack.setAlpha(0f);
          libraryBack.setScaleX(.75f);
          libraryBack.setScaleY(.75f);
          libraryBack
              .animate()
              .alpha(1f)
              .scaleX(1f)
              .scaleY(1f)
              .setDuration(backDur)
              .setInterpolator(Motion.EMPHASIZED_DECELERATE)
              .start();
        } else {
          libraryBack.setAlpha(1f);
          libraryBack.setScaleX(1f);
          libraryBack.setScaleY(1f);
        }
      } else if (inAlbum) {
        libraryBack.setAlpha(1f);
        libraryBack.setScaleX(1f);
        libraryBack.setScaleY(1f);
      }
      String nextTitle = inAlbum ? Library.albumName(folder) : tab.title;
      boolean titleChanged =
          previousTab != null && previousTab.isHome() && !nextTitle.contentEquals(title.getText());
      title.setText(nextTitle);
      if (titleChanged) {
        title.animate().cancel();
        int titleDur = settings.duration(180);
        if (titleDur > 0) {
          float dir = root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -1f : 1f;
          title.setAlpha(.3f);
          title.setTranslationX((inAlbum ? dir : -dir) * dp(10));
          title
              .animate()
              .alpha(1f)
              .translationX(0f)
              .setDuration(titleDur)
              .setInterpolator(Motion.EMPHASIZED_DECELERATE)
              .start();
        } else {
          title.setAlpha(1f);
          title.setTranslationX(0f);
        }
      }
    } else {
      if (standaloneHeaderOffset != 0) standaloneHeader.setExpanded(true, false);
      standaloneTitle.setText(tab == Destination.SETTINGS ? settings.activeTitle() : tab.title);
    }
    updateTrashActions();
    updateStandaloneTransition(previousTab, home);
    attachScrollHandle(page.timeline);
    updateCount(page);
    updateSelectionBar();
    prefetchTiles(page.timeline);
  }

  private void attachScrollHandle(Timeline timeline) {
    if (tab.isHome()) {
      scrollHandle.attach(timeline);
      trashScrollHandle.attach(null);
    } else {
      scrollHandle.attach(null);
      trashScrollHandle.attach(timeline);
    }
  }

  private void cancelStandaloneMotion() {
    if (standalonePreDraw != null) {
      standalonePreDraw.removeListener();
      standalonePreDraw = null;
    }
    if (standaloneMotion != null) {
      standaloneMotion.removeAllListeners();
      standaloneMotion.cancel();
      standaloneMotion = null;
    }
    motionRefreshLock.release(standaloneLockToken);
  }

  private void setStandaloneProgress(float p) {
    standaloneProgress = Math.max(0f, Math.min(1f, p));
    float inv = 1f - standaloneProgress;
    float dir = root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -1f : 1f;
    standaloneHost.setAlpha(1f - inv * inv);
    standaloneHost.setTranslationX(dir * standalonePageShift * inv);
    if (homeContainer.getVisibility() == View.VISIBLE) {
      homeContainer.setTranslationX(-dir * standalonePagerShift * standaloneProgress);
    }
    standaloneScrim.setAlpha(.16f * standaloneProgress);
  }

  private void finishStandalone(boolean inStandalone) {
    cancelStandaloneMotion();
    if (inStandalone
        && pager != null
        && pager.getChildCount() > 0
        && pager.getChildAt(0) instanceof RecyclerView rv) {
      rv.stopScroll();
    }
    standaloneProgress = inStandalone ? 1f : 0f;
    homeContainer.setTranslationX(0f);
    homeContainer.setVisibility(inStandalone ? View.INVISIBLE : View.VISIBLE);
    standaloneScrim.setAlpha(0f);
    standaloneScrim.setVisibility(View.GONE);
    standaloneHost.setAlpha(1f);
    standaloneHost.setTranslationX(0f);
    standaloneHost.setVisibility(inStandalone ? View.VISIBLE : View.GONE);
    for (var destination : List.of(Destination.SETTINGS, Destination.TRASH)) {
      View pageView = pages.get(destination).view;
      pageView.setVisibility(tab == destination ? View.VISIBLE : View.GONE);
    }
    if (!inStandalone) standaloneDest = null;
  }

  private void animateStandalone(Destination dest, boolean entering) {
    animateStandalone(dest, entering, false);
  }

  private void animateStandalone(
      Destination dest, boolean entering, boolean fromPredictiveBackCancel) {
    cancelStandaloneMotion();
    standaloneDest = dest;
    float target = entering ? 1f : 0f;
    float distance = Math.abs(target - standaloneProgress);
    int duration = settings.duration(Math.round((entering ? 270 : 230) * Math.max(.25f, distance)));
    if (duration == 0 || distance < .001f) {
      finishStandalone(entering);
      return;
    }
    for (var destination : List.of(Destination.SETTINGS, Destination.TRASH)) {
      pages.get(destination).view.setVisibility(destination == dest ? View.VISIBLE : View.GONE);
    }
    homeContainer.setVisibility(View.VISIBLE);
    standaloneScrim.setVisibility(View.VISIBLE);
    standaloneHost.setVisibility(View.VISIBLE);
    motionRefreshLock.acquire(standaloneLockToken, root);
    if (fromPredictiveBackCancel) {
      motionRefreshLock.startFling(standaloneLockToken, root);
    }
    Runnable startMotion =
        () -> {
          standaloneMotion = android.animation.ValueAnimator.ofFloat(standaloneProgress, target);
          standaloneMotion.setDuration(duration);
          standaloneMotion.setInterpolator(Motion.EMPHASIZED);
          standaloneMotion.addUpdateListener(
              frame -> {
                setStandaloneProgress((float) frame.getAnimatedValue());
                motionRefreshLock.pulse(standaloneLockToken, root);
              });
          standaloneMotion.addListener(
              new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                  finishStandalone(entering);
                }
              });
          standaloneMotion.start();
        };
    if (entering && standaloneProgress == 0f) {
      setStandaloneProgress(0f);
      standalonePreDraw =
          OneShotPreDrawListener.add(
              standaloneHost,
              () -> {
                standalonePreDraw = null;
                startMotion.run();
              });
    } else {
      setStandaloneProgress(standaloneProgress);
      startMotion.run();
    }
  }

  private void updateStandaloneTransition(Destination previousTab, boolean home) {
    boolean animate = previousTab != null && previousTab != tab;
    if (!animate || settings.duration(1) == 0) {
      standaloneDest = home ? null : tab;
      finishStandalone(!home);
      return;
    }
    if (!home) {
      if (previousTab.isHome()) {
        if (standaloneDest != tab) standaloneProgress = 0f;
        animateStandalone(tab, true);
      } else {
        // Switching directly between Settings <-> Trash inside standaloneHost.
        for (var destination : List.of(Destination.SETTINGS, Destination.TRASH)) {
          pages.get(destination).view.setVisibility(destination == tab ? View.VISIBLE : View.GONE);
        }
        standaloneDest = tab;
        finishStandalone(true);
      }
    } else if (!previousTab.isHome()) {
      if (standaloneDest != previousTab) standaloneProgress = 1f;
      animateStandalone(previousTab, false);
    } else {
      finishStandalone(false);
    }
  }

  void prefetchTiles(Timeline grid) {
    if (grid == null || grid != activePage().timeline || isDestroyed()) return;
    images.prefetchJxl(grid.upcomingJxl(), grid.tileEdge());
  }

  private int surfaceContainerHighColor() {
    if (settings != null && settings.amoledBlack() && ThemeColors.isNight(this)) {
      return color(R.color.tile);
    }
    return com.google.android.material.color.MaterialColors.getColor(
        this, com.google.android.material.R.attr.colorSurfaceContainerHigh, color(R.color.tile));
  }

  private int subtleOutlineColor() {
    int base =
        com.google.android.material.color.MaterialColors.getColor(
            this, com.google.android.material.R.attr.colorOutlineVariant, color(R.color.muted));
    return (base & 0x00ffffff) | 0x33000000;
  }

  private void styleTonalIconButton(View button) {
    var fill = new android.graphics.drawable.GradientDrawable();
    fill.setShape(android.graphics.drawable.GradientDrawable.OVAL);
    fill.setColor(surfaceContainerHighColor());
    fill.setStroke(Math.max(1, dp(0.75f)), subtleOutlineColor());
    var mask = new android.graphics.drawable.GradientDrawable();
    mask.setShape(android.graphics.drawable.GradientDrawable.OVAL);
    mask.setColor(0xFFFFFFFF);
    int ripple = (color(R.color.ink) & 0x00ffffff) | 0x1F000000;
    button.setBackground(
        new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(ripple), fill, mask));
  }

  private void styleSearchBar() {
    if (search == null || search.view.getChildCount() == 0) return;
    Ui.pad(search.view, 16, 4, 16, 10);
    int surfaceHigh = surfaceContainerHighColor();
    int outline = subtleOutlineColor();
    View pill = search.view.getChildAt(0);
    if (pill instanceof LinearLayout pillRow) {
      var bg = Ui.shape(surfaceHigh, dp(22));
      bg.setStroke(Math.max(1, dp(0.75f)), outline);
      pillRow.setBackground(bg);
      if (pillRow.getLayoutParams() instanceof LinearLayout.LayoutParams lp) {
        lp.height = dp(44);
        pillRow.setLayoutParams(lp);
      }
      for (int i = 0; i < pillRow.getChildCount(); i++) {
        View child = pillRow.getChildAt(i);
        if (child instanceof EditText et) {
          et.setTextSize(15);
        }
      }
    }
    if (search.view.getChildCount() > 1
        && search.view.getChildAt(1)
            instanceof com.google.android.material.button.MaterialButton filterBtn) {
      searchFilterButton = filterBtn;
      filterBtn.setCornerRadius(dp(22));
      filterBtn.setTextSize(14);
      filterBtn.setTypeface(
          android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
      filterBtn.setIconSize(dp(18));
      filterBtn.setIconPadding(dp(2));
      filterBtn.setPaddingRelative(dp(14), 0, dp(10), 0);
      if (filterBtn.getLayoutParams() instanceof LinearLayout.LayoutParams lp) {
        lp.height = dp(44);
        lp.setMarginStart(dp(8));
        filterBtn.setLayoutParams(lp);
      }
      updateSearchFilterStyle();
    }
  }

  private void updateSearchFilterStyle() {
    if (searchFilterButton == null) return;
    boolean active = filter != 0;
    int bg = active ? color(R.color.selected) : surfaceContainerHighColor();
    int fg = active ? color(R.color.primary) : color(R.color.ink);
    int iconColor = active ? color(R.color.primary) : color(R.color.muted);
    searchFilterButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(bg));
    searchFilterButton.setTextColor(fg);
    searchFilterButton.setIconTint(android.content.res.ColorStateList.valueOf(iconColor));
    searchFilterButton.setStrokeWidth(active ? 0 : Math.max(1, dp(0.75f)));
    searchFilterButton.setStrokeColor(
        android.content.res.ColorStateList.valueOf(subtleOutlineColor()));
  }

  private void updateCount(LibraryPage page) {
    TextView target = page.destination.isHome() ? count : standaloneCount;
    target.setVisibility(page.timeline == null ? View.GONE : View.VISIBLE);
    int total = page.total;
    target.setText(
        page.timeline == null
            ? ""
            : !loaded
                ? page.destination == Destination.TRASH ? "Reading Trash…" : "Reading library…"
                : java.text.NumberFormat.getIntegerInstance().format(total)
                    + (page.albums()
                        ? (total == 1 ? " album" : " albums")
                        : (total == 1 ? " item" : " items")));
  }

  private LibraryPage activePage() {
    return tab == Destination.ALBUMS && folder != null ? albumFolder : pages.get(tab);
  }

  void openAlbum(String group) {
    albumFolder.timeline.view.stopScroll();
    folder = group;
    albumFolder.render();
    albumFolder.timeline.view.scrollToPosition(0);
    animateAlbum(true);
    updateHeader();
  }

  private void closeAlbumOrBack() {
    if (tab == Destination.ALBUMS && folder != null) {
      folder = null;
      updateHeader();
      animateAlbum(false);
    } else {
      back();
    }
  }

  private void cancelAlbumPreDraw() {
    if (albumPreDraw != null) {
      albumPreDraw.removeListener();
      albumPreDraw = null;
    }
  }

  private void cancelAlbumMotion() {
    cancelAlbumPreDraw();
    if (albumMotion != null) {
      albumMotion.removeAllListeners();
      albumMotion.cancel();
      albumMotion = null;
    }
    motionRefreshLock.release(albumLockToken);
  }

  private void animateAlbum(boolean entering) {
    animateAlbum(entering, false);
  }

  private void animateAlbum(boolean entering, boolean fromPredictiveBackCancel) {
    cancelAlbumMotion();
    var albums = pages.get(Destination.ALBUMS);
    albums.timeline.view.stopScroll();
    albumFolder.timeline.view.stopScroll();
    albums.content.setVisibility(View.VISIBLE);
    albumFolder.view.setVisibility(View.VISIBLE);
    albums.content.setImportantForAccessibility(
        entering
            ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    albumFolder.view.setImportantForAccessibility(
        entering
            ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            : View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    float target = entering ? 1f : 0f;
    int duration =
        settings.duration(Math.round((entering ? 280 : 240) * Math.abs(target - albumProgress)));
    if (duration == 0) {
      finishAlbum(entering);
      return;
    }
    motionRefreshLock.acquire(albumLockToken, root);
    if (fromPredictiveBackCancel) {
      motionRefreshLock.startFling(albumLockToken, root);
    }
    Runnable startMotion =
        () -> {
          albumMotion = android.animation.ValueAnimator.ofFloat(albumProgress, target);
          albumMotion.setDuration(duration);
          albumMotion.setInterpolator(Motion.EMPHASIZED);
          albumMotion.addUpdateListener(
              frame -> {
                setAlbumProgress((float) frame.getAnimatedValue());
                motionRefreshLock.pulse(albumLockToken, root);
              });
          albumMotion.addListener(
              new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                  finishAlbum(entering);
                }
              });
          albumMotion.start();
        };
    if (entering && albumProgress == 0f) {
      setAlbumProgress(0f);
      albumPreDraw =
          OneShotPreDrawListener.add(
              albumFolder.view,
              () -> {
                albumPreDraw = null;
                startMotion.run();
              });
    } else {
      startMotion.run();
    }
  }

  private void finishAlbum(boolean inside) {
    cancelAlbumMotion();
    setAlbumProgress(inside ? 1f : 0f);
    pages.get(Destination.ALBUMS).content.setVisibility(inside ? View.INVISIBLE : View.VISIBLE);
    albumFolder.view.setVisibility(inside ? View.VISIBLE : View.INVISIBLE);
    if (tab == Destination.ALBUMS) attachScrollHandle(activePage().timeline);
  }

  private void setAlbumProgress(float progress) {
    albumProgress = progress;
    float direction = root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -1f : 1f;
    var index = pages.get(Destination.ALBUMS).content;
    index.setTranslationX(-direction * albumIndexShift * progress);
    float indexScale = 1f - .04f * progress;
    index.setScaleX(indexScale);
    index.setScaleY(indexScale);
    index.setAlpha(1f - .35f * progress);
    albumFolder.view.setAlpha(progress);
    albumFolder.view.setTranslationX(direction * albumFolderShift * (1f - progress));
    float folderScale = .96f + .04f * progress;
    albumFolder.view.setScaleX(folderScale);
    albumFolder.view.setScaleY(folderScale);
  }

  void refreshLibrary() {
    refreshTrashSummary();
    for (var page : pages.values()) page.dirty = true;
    albumFolder.dirty = true;
    var active = activePage();
    active.ensureRendered();
    if (folder != null) albumFolder.ensureRendered();
    updateCount(active);
    attachScrollHandle(active.timeline);
    updateSelectionBar();
    updateTrashActions();
    settings.refreshTrashSummary();
    if (tab == Destination.SETTINGS) settings.refreshStorageSummary();
    prefetchTiles(active.timeline);
    main.removeCallbacks(renderInactivePages);
    main.post(renderInactivePages);
  }

  private void renderPendingPages() {
    if (isDestroyed()) return;
    for (var dest : homeTabs) {
      LibraryPage page = pages.get(dest);
      if (page != null && page.dirty) {
        page.ensureRendered();
        main.post(renderInactivePages);
        return;
      }
    }
  }

  void onLibraryPreferencesChanged() {
    refreshLibrary();
  }

  void onGridAppearanceChanged() {
    for (var page : pages.values()) {
      if (page.timeline != null) page.timeline.refreshAppearance();
    }
    if (albumFolder != null && albumFolder.timeline != null) {
      albumFolder.timeline.refreshAppearance();
    }
  }

  void applyWindowColorMode(int mode, float headroom) {
    if (mode != appliedColorMode) {
      appliedColorMode = mode;
      getWindow().setColorMode(mode);
    }
    if (Build.VERSION.SDK_INT >= 35 && Float.compare(headroom, appliedHdrHeadroom) != 0) {
      appliedHdrHeadroom = headroom;
      getWindow().setDesiredHdrHeadroom(headroom);
    }
  }

  void applyLibraryWindowHdr() {
    applyWindowColorMode(
        android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT,
        settings.hdrDisabled() ? 1.0f : 0f);
  }

  void onHdrSettingsChanged() {
    if (viewer != null) viewer.onHdrModeChanged();
    else applyLibraryWindowHdr();
  }

  void promptHideAlbum(String folderPath, String albumName) {
    if (folderPath == null || folderPath.isEmpty()) return;
    String label = albumName != null && !albumName.isEmpty() ? albumName : folderPath;
    new MaterialAlertDialogBuilder(this)
        .setTitle("Hide album?")
        .setMessage("Hide \"" + label + "\" from Photos and Albums? You can unhide it in Settings.")
        .setNegativeButton("Cancel", null)
        .setPositiveButton(
            "Hide",
            (d, w) -> {
              settings.setAlbumHidden(folderPath, true);
              if (Objects.equals(folder, folderPath)) {
                folder = null;
                updateHeader();
                finishAlbum(false);
              }
              refreshLibrary();
              snackbar(
                  "Hid " + label,
                  "Undo",
                  () -> {
                    settings.setAlbumHidden(folderPath, false);
                    refreshLibrary();
                  });
            })
        .show();
  }

  int addedFoldersCount() {
    Set<String> folders = getSharedPreferences("library", 0).getStringSet("folders", Set.of());
    return folders == null ? 0 : folders.size();
  }

  String addedFoldersSummary() {
    int n = addedFoldersCount();
    return n == 0 ? "None" : n + (n == 1 ? " folder" : " folders");
  }

  void onSettingsTitleChanged(String nextTitle) {
    if (tab == Destination.SETTINGS && standaloneTitle != null) {
      standaloneTitle.setText(nextTitle);
    }
  }

  void expandSettingsHeader() {
    if (standaloneHeader != null && standaloneHeaderOffset != 0) {
      standaloneHeader.setExpanded(true, true);
    }
  }

  void pickFromSettings() {
    pick();
  }

  void addFolderFromSettings() {
    addFolder();
  }

  void permissionsFromSettings() {
    permissions();
  }

  void refreshLibraryFromSettings() {
    libraryDirty = true;
    reload();
    snackbar(getString(R.string.library_refreshing), null, null);
  }

  void manageFolders() {
    var prefs = getSharedPreferences("library", 0);
    var saved = new ArrayList<>(prefs.getStringSet("folders", Set.of()));
    if (saved.isEmpty()) {
      new MaterialAlertDialogBuilder(this)
          .setTitle("Added folders")
          .setMessage(
              "No extra folders added yet. Add a folder to browse files outside MediaStore.")
          .setNegativeButton("Close", null)
          .setPositiveButton(
              "Add folder",
              (d, w) ->
                  startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), OPEN_FOLDER))
          .show();
      return;
    }
    String[] labels = new String[saved.size()];
    for (int i = 0; i < saved.size(); i++) labels[i] = folderDisplayName(saved.get(i));
    new MaterialAlertDialogBuilder(this)
        .setTitle("Added folders (tap to remove)")
        .setItems(
            labels,
            (d, which) -> {
              String removed = saved.get(which);
              var next = new HashSet<>(prefs.getStringSet("folders", Set.of()));
              next.remove(removed);
              prefs.edit().putStringSet("folders", next).apply();
              try {
                getContentResolver()
                    .releasePersistableUriPermission(
                        Uri.parse(removed),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
              } catch (SecurityException ignored) {
              }
              libraryDirty = true;
              settings.refreshStorageSummary();
              reload();
              snackbar("Removed folder " + labels[which], null, null);
            })
        .setNegativeButton("Close", null)
        .setPositiveButton(
            "Add folder",
            (d, w) ->
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), OPEN_FOLDER))
        .show();
  }

  private static String trimTrailingSlashes(String value) {
    int end = value.length();
    while (end > 0 && value.charAt(end - 1) == '/') end--;
    return value.substring(0, end);
  }

  private static String folderDisplayName(String uriText) {
    try {
      String id = DocumentsContract.getTreeDocumentId(Uri.parse(uriText));
      if (id != null && !id.isEmpty()) {
        int colon = id.indexOf(':');
        return colon >= 0 && colon + 1 < id.length() ? id.substring(colon + 1) : id;
      }
    } catch (RuntimeException ignored) {
    }
    return uriText;
  }

  void manageHiddenAlbums() {
    var hidden = new ArrayList<>(settings.hiddenAlbums());
    if (hidden.isEmpty()) {
      new MaterialAlertDialogBuilder(this)
          .setTitle("Hidden albums")
          .setMessage("Long-press any album in the Albums tab to hide it from your library.")
          .setPositiveButton("OK", null)
          .show();
      return;
    }
    hidden.sort(String::compareToIgnoreCase);
    String[] labels = new String[hidden.size()];
    for (int i = 0; i < hidden.size(); i++) {
      String path = trimTrailingSlashes(hidden.get(i));
      int slash = path.lastIndexOf('/');
      labels[i] = slash >= 0 ? path.substring(slash + 1) + " (" + path + ")" : path;
    }
    new MaterialAlertDialogBuilder(this)
        .setTitle("Hidden albums (tap to unhide)")
        .setItems(
            labels,
            (d, which) -> {
              settings.setAlbumHidden(hidden.get(which), false);
              refreshLibrary();
              snackbar("Unhid album", null, null);
            })
        .setNegativeButton("Close", null)
        .setNeutralButton(
            "Unhide all",
            (d, w) -> {
              for (String path : hidden) settings.setAlbumHidden(path, false);
              refreshLibrary();
              snackbar("Unhid all albums", null, null);
            })
        .show();
  }

  void refreshCacheSizeLabel(java.util.function.LongConsumer onResult) {
    if (isDestroyed() || ioExecutor.isShutdown()) return;
    ioExecutor.execute(
        () -> {
          long bytes = images.diskCacheSizeBytes();
          main.post(
              () -> {
                if (!isDestroyed()) onResult.accept(bytes);
              });
        });
  }

  void clearThumbnailCache() {
    new MaterialAlertDialogBuilder(this)
        .setTitle("Clear thumbnail cache?")
        .setMessage("Cached thumbnails will be regenerated automatically as you browse.")
        .setNegativeButton("Cancel", null)
        .setPositiveButton(
            "Clear",
            (d, w) ->
                images.clearDiskCache(
                    () -> {
                      if (isDestroyed()) return;
                      settings.refreshStorageSummary();
                      snackbar("Thumbnail cache cleared", null, null);
                    }))
        .show();
  }

  boolean canManageMediaSilently() {
    return Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(this);
  }

  void requestManageMediaAccess() {
    if (Build.VERSION.SDK_INT < 31) return;
    try {
      startActivity(
          new Intent(
              android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA,
              Uri.parse("package:" + getPackageName())));
    } catch (ActivityNotFoundException | SecurityException e) {
      toast("Unable to open Media management settings.");
    }
  }

  void openTrash() {
    selectTab(Destination.TRASH);
  }

  void openTrashSchedule() {
    settings.showTrashScheduleDialog();
  }

  TrashRetention.Summary trashSummary() {
    return trashSummary;
  }

  private TrashRetention.Summary refreshTrashSummary() {
    trashSummary = retention.summarize(trashed, settings.trashDays(), System.currentTimeMillis());
    return trashSummary;
  }

  String trashSummaryText() {
    if (trashSummary.totalStacks() == 0) return "Empty";
    int n = trashSummary.totalStacks();
    String size = Formatter.formatShortFileSize(this, trashSummary.totalBytes());
    return n + (n == 1 ? " item · " : " items · ") + size;
  }

  String trashScheduleSubtitle(TrashRetention.Summary summary) {
    long now = System.currentTimeMillis();
    if (summary.expiredStacks() > 0) {
      int n = summary.expiredStacks();
      String size =
          summary.expiredBytes() > 0L
              ? " (" + Formatter.formatShortFileSize(this, summary.expiredBytes()) + ")"
              : "";
      return n + " expired" + size;
    }
    String next = TrashRetention.nextExpiryPhrase(summary.nextExpiryMs(), now);
    if (!next.isEmpty()) return next;
    return settings.trashDays() > 0
        ? "No items currently in Trash"
        : "Android clears Trash after 30 days";
  }

  private void updateTrashActions() {
    int vis = tab == Destination.TRASH && !trashed.isEmpty() ? View.VISIBLE : View.GONE;
    trashRestoreAll.setVisibility(vis);
    trashDeleteAll.setVisibility(vis);
  }

  private final class LibraryPage {
    final Destination destination;
    final FrameLayout view = new FrameLayout(MainActivity.this);
    final FrameLayout content = new FrameLayout(MainActivity.this);
    final boolean albumContents;
    final Timeline timeline;
    final LinearLayout empty;
    final Map<Uri, Integer> positions = new HashMap<>();
    List<Library.Stack> visible = List.of();
    private List<Library.Stack> renderedTrash;
    private boolean renderedTrashLoaded, renderedTrashSilent;
    private int renderedTrashColumns = -1, renderedTrashDays = -1;
    private long renderedTrashRevision = -1L, renderedTrashDay = -1L;
    private boolean renderedTrashBadges;
    boolean dirty = true;
    int total;

    LibraryPage(Destination destination) {
      this(destination, false);
    }

    LibraryPage(Destination destination, boolean albumContents) {
      this.destination = destination;
      this.albumContents = albumContents;
      view.addView(content, -1, -1);
      if (destination == Destination.SETTINGS) {
        timeline = null;
        empty = null;
        content.addView(settings.create(), -1, -1);
        return;
      }
      timeline = new Timeline(MainActivity.this, images, tilePool);
      content.addView(timeline.view, -1, -1);
      empty = Ui.column(MainActivity.this);
      empty.setGravity(Gravity.CENTER);
      Ui.pad(empty, 32, 0, 32, 0);
      content.addView(empty, -1, -1);
    }

    boolean albums() {
      return destination == Destination.ALBUMS && !albumContents;
    }

    void ensureRendered() {
      if (dirty) render();
    }

    void render() {
      dirty = false;
      if (timeline == null) return;
      boolean albums = albums();
      if (destination == Destination.TRASH) {
        long rev = retention.revision();
        int cols = settings.columns(getResources().getConfiguration().screenWidthDp, false);
        int days = settings.trashDays();
        boolean silent = canManageMediaSilently();
        long day = System.currentTimeMillis() / TrashRetention.DAY_MILLIS;
        boolean badges = settings.showBadges();
        if (renderedTrash == trashed
            && renderedTrashLoaded == loaded
            && renderedTrashColumns == cols
            && renderedTrashDays == days
            && renderedTrashRevision == rev
            && renderedTrashSilent == silent
            && renderedTrashDay == day
            && renderedTrashBadges == badges) {
          return;
        }
        renderedTrash = trashed;
        renderedTrashLoaded = loaded;
        renderedTrashColumns = cols;
        renderedTrashDays = days;
        renderedTrashRevision = rev;
        renderedTrashSilent = silent;
        renderedTrashDay = day;
        renderedTrashBadges = badges;
      }
      List<Library.Stack> shown = new ArrayList<>();
      positions.clear();
      boolean checkHidden = destination.isHome() && !albumContents;
      for (var stack : destination == Destination.TRASH ? trashed : stacks) {
        if (albumContents && !Objects.equals(folder, stack.cover().folder())) continue;
        if (checkHidden && settings.isAlbumHidden(stack.cover().folder())) continue;
        if (destination == Destination.FAVORITES) {
          List<Library.Item> members = new ArrayList<>();
          for (var i : stack.members()) if (isFavorite(i)) members.add(i);
          if (members.isEmpty()) continue;
          stack = new Library.Stack(members, stack.motion());
        }
        if (destination.isHome() && !Library.matches(stack, filter, appliedQuery)) continue;
        shown.add(stack);
      }
      boolean isTrashPage = destination == Destination.TRASH;
      if (!isTrashPage && !albums) {
        int sortMode = settings.photoSort();
        if (sortMode != GallerySettings.SORT_NEWEST || destination == Destination.FAVORITES) {
          shown.sort(Library.stackComparator(sortMode));
        }
      }
      for (int i = 0; i < shown.size(); i++) {
        for (var member : shown.get(i).members()) positions.putIfAbsent(member.uri(), i);
      }
      visible = shown;
      Timeline.TrashBanner banner =
          isTrashPage && !shown.isEmpty()
              ? buildTrashBanner(shown.size() == trashed.size() ? trashSummary : null, shown)
              : null;
      total = timeline.show(shown, albums, isTrashPage, banner);
      int emptyVis = total == 0 ? View.VISIBLE : View.GONE;
      boolean emptyAppearing = emptyVis == View.VISIBLE && empty.getVisibility() != View.VISIBLE;
      if (empty.getVisibility() != emptyVis) empty.setVisibility(emptyVis);
      if (empty.getChildCount() > 0) empty.removeAllViews();
      if (total > 0) {
        empty.animate().cancel();
        empty.setAlpha(1f);
        empty.setTranslationY(0f);
        return;
      }
      if (!loaded) {
        empty.addView(new ProgressBar(MainActivity.this));
        return;
      }
      fillEmpty(empty, destination, albumContents);
      if (emptyAppearing) {
        int emptyDur = settings.duration(200);
        if (emptyDur > 0) {
          empty.animate().cancel();
          empty.setAlpha(0f);
          empty.setTranslationY(dp(12));
          empty
              .animate()
              .alpha(1f)
              .translationY(0f)
              .setDuration(emptyDur)
              .setInterpolator(Motion.EMPHASIZED_DECELERATE)
              .start();
        }
      }
    }
  }

  private void applySearch() {
    main.removeCallbacks(applySearch);
    appliedQuery = normalizeQuery(query);
    for (var page : pages.values()) {
      if (page.timeline != null) page.timeline.view.scrollToPosition(0);
    }
    if (folder != null) albumFolder.timeline.view.scrollToPosition(0);
    refreshLibrary();
  }

  private static String normalizeQuery(String query) {
    return query.trim().toLowerCase(Locale.ROOT);
  }

  private void fillEmpty(LinearLayout empty, Destination destination, boolean albumContents) {
    boolean trash = destination == Destination.TRASH;
    boolean needAccess = !trash && !hasAccess() && stacks.isEmpty();
    ImageView icon = new ImageView(this);
    icon.setImageResource(destination.icon);
    icon.setImageTintList(android.content.res.ColorStateList.valueOf(color(R.color.primary)));
    icon.setBackground(Ui.shape(color(R.color.selected), dp(22)));
    Ui.pad(icon, 18, 18, 18, 18);
    empty.addView(icon, dp(66), dp(66));
    boolean favoritesPage = destination == Destination.FAVORITES;
    boolean filtered = filter != 0 || !appliedQuery.isEmpty();
    boolean albumEmpty =
        destination == Destination.ALBUMS
            && albumContents
            && folder != null
            && !stacks.isEmpty()
            && !filtered;
    boolean allHidden =
        destination.isHome()
            && !albumContents
            && !favoritesPage
            && !filtered
            && !stacks.isEmpty()
            && !settings.hiddenAlbums().isEmpty();
    String headingEmpty =
        trash
            ? "Trash is empty"
            : loadError != null
                ? "Library unavailable"
                : needAccess
                    ? "Your photo library"
                    : filtered
                        ? "No matching items"
                        : albumEmpty
                            ? "Album is empty"
                            : allHidden
                                ? "All albums are hidden"
                                : favoritesPage ? "No favorites yet" : "No photos yet";
    TextView headline = Ui.label(this, headingEmpty, 23, color(R.color.ink));
    Ui.pad(headline, 0, 17, 0, 8);
    headline.setGravity(Gravity.CENTER);
    empty.addView(headline, -1, -2);
    String hint =
        trash
            ? Build.VERSION.SDK_INT >= 30
                ? "Photos and videos moved to Trash appear here."
                : "System Trash is available on Android 11 and later."
            : loadError != null
                ? loadError
                : needAccess
                    ? "Choose which photos and videos Rosper can show."
                    : filtered
                        ? "Try a different search or media type."
                        : albumEmpty
                            ? "Items in this album were moved or removed."
                            : allHidden
                                ? "Unhide albums to see your photos and videos here."
                                : favoritesPage
                                    ? "Tap the heart on a photo to find it here."
                                    : "Open an image or video from your files.";
    TextView message = Ui.label(this, hint, 15, color(R.color.muted));
    message.setGravity(Gravity.CENTER);
    Ui.pad(message, 0, 0, 0, 12);
    empty.addView(message, -1, -2);
    if (trash) return;
    if (needAccess) empty.addView(Ui.button(this, "Choose photo access", this::permissions));
    else if (loadError != null) empty.addView(Ui.button(this, "Try again", this::reload));
    else if (filtered)
      empty.addView(
          Ui.button(
              this,
              "Clear filters",
              () -> {
                filter = 0;
                query = "";
                search.resetFilter();
                updateSearchFilterStyle();
                search.clear();
                applySearch();
              }));
    else if (allHidden)
      empty.addView(Ui.button(this, "Manage hidden albums", this::manageHiddenAlbums));
    else if (stacks.isEmpty()) empty.addView(Ui.button(this, "Open files", this::pick));
  }

  private boolean hasAccess() {
    if (Build.VERSION.SDK_INT < 33) return granted(Manifest.permission.READ_EXTERNAL_STORAGE);
    return granted(Manifest.permission.READ_MEDIA_IMAGES)
        || granted(Manifest.permission.READ_MEDIA_VIDEO)
        || Build.VERSION.SDK_INT >= 34
            && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
  }

  private boolean granted(String p) {
    return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
  }

  @android.annotation.SuppressLint("InlinedApi")
  static String[] mediaPermissions(int sdkInt) {
    if (sdkInt >= 34) {
      return new String[] {
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        Manifest.permission.ACCESS_MEDIA_LOCATION
      };
    }
    if (sdkInt >= 33) {
      return new String[] {
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.ACCESS_MEDIA_LOCATION
      };
    }
    return new String[] {
      Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION
    };
  }

  private void permissions() {
    requestPermissions(mediaPermissions(Build.VERSION.SDK_INT), PERMISSION);
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
    super.onRequestPermissionsResult(code, perms, results);
    libraryDirty = true;
    reload();
  }

  private void options() {
    var menu = new androidx.appcompat.widget.PopupMenu(this, optionsButton, Gravity.END);
    var page = activePage();
    boolean canSelect = page.timeline != null && !page.albums() && !page.visible.isEmpty();
    menu.getMenu().add(0, SORT_LIBRARY, 0, getString(R.string.menu_sort));
    if (canSelect) menu.getMenu().add(0, SELECT_ITEMS, 1, getString(R.string.menu_select));
    menu.getMenu().add(0, R.id.trash, 2, getString(R.string.menu_trash));
    menu.getMenu().add(0, R.id.settings, 3, getString(R.string.menu_settings));
    menu.setOnMenuItemClickListener(
        item -> {
          int id = item.getItemId();
          if (id == R.id.settings || id == R.id.trash) selectTab(Destination.fromId(id));
          else if (id == SORT_LIBRARY) settings.showSortDialog(activePage().albums());
          else if (id == SELECT_ITEMS) enterSelectMode();
          return true;
        });
    menu.show();
  }

  private void addFolder() {
    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), OPEN_FOLDER);
  }

  private void enterSelectMode() {
    var page = activePage();
    if (page.timeline == null || page.albums() || page.visible.isEmpty()) return;
    selectMode = true;
    updateSelectionBar();
    page.timeline.updateSelection();
  }

  private void pick() {
    Intent i =
        new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE);
    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    startActivityForResult(i, OPEN_FILES);
  }

  void exportJpeg(Library.Item item) {
    pendingExport = item.uri().toString();
    startActivityForResult(
        new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/jpeg")
            .putExtra(
                Intent.EXTRA_TITLE, item.name().replaceFirst("(?i)\\.(jxl|jpxl)$", "") + ".jpg"),
        EXPORT_JPEG);
  }

  @Override
  protected void onActivityResult(int code, int result, Intent data) {
    super.onActivityResult(code, result, data);
    if (code == BATCH_DELETE || code == MOVE_TO_TRASH || code == RESTORE_TRASH) {
      var batch = List.copyOf(pendingBatch);
      var targets = List.copyOf(pendingTrashTargets);
      var directFollowUp = List.copyOf(pendingDirectDeletes);
      var fileFollowUp = List.copyOf(pendingFileActions);
      var priorUndo = List.copyOf(pendingFileActionUndo);
      int itemCount = pendingActionCount > 0 ? pendingActionCount : batch.size();
      int priorDone = pendingFileActionDoneCount;
      int priorFailed = pendingFileActionFailedCount;
      boolean priorSecurityError = pendingFileActionSecurityError;
      pendingBatch.clear();
      pendingTrashTargets.clear();
      pendingDirectDeletes.clear();
      pendingActionCount = 0;
      clearPendingFileActions();
      if (result == RESULT_OK && !batch.isEmpty()) {
        if (code == BATCH_DELETE) {
          clearMetadataForDeleted(batch);
          removeFromCurrentPage(batch);
        } else {
          images.evict(batch, false);
          removeFromCurrentPage(batch);
        }
        int totalDone = priorDone + itemCount;
        var combinedUndo = new ArrayList<Uri>(priorUndo.size() + targets.size());
        if (code == MOVE_TO_TRASH) {
          combinedUndo.addAll(priorUndo);
          combinedUndo.addAll(targets);
        }
        if (!fileFollowUp.isEmpty() && Build.VERSION.SDK_INT >= 30) {
          startFileTrashActions(
              fileFollowUp,
              code,
              totalDone,
              priorFailed,
              combinedUndo,
              code == MOVE_TO_TRASH ? directFollowUp : List.of(),
              priorSecurityError);
          return;
        }
        if (code == MOVE_TO_TRASH && !directFollowUp.isEmpty()) {
          remainingDeletes.addAll(directFollowUp);
          nextDelete();
        }
        showTrashResultFeedback(code, totalDone, priorFailed, priorSecurityError, combinedUndo);
      } else {
        if (code == BATCH_DELETE) {
          var snoozeKeys = new ArrayList<String>(batch.size() + fileFollowUp.size());
          for (Uri uri : batch) snoozeKeys.add(uri.toString());
          for (Uri uri : fileFollowUp) snoozeKeys.add(uri.toString());
          retention.snooze(snoozeKeys, System.currentTimeMillis());
          refreshTrashSummary();
          settings.refreshTrashSummary();
          if (inTrash()) pages.get(Destination.TRASH).render();
        }
        if (priorDone > 0 || priorFailed > 0) {
          showTrashResultFeedback(
              code,
              priorDone,
              priorFailed,
              priorSecurityError,
              code == MOVE_TO_TRASH ? priorUndo : List.of());
        }
      }
      return;
    }
    if (code == AUTHORIZE_FILE_ACTION && Build.VERSION.SDK_INT >= 30) {
      Uri uri = pendingFileActionUri;
      pendingFileActionUri = null;
      if (uri != null) {
        if (result == RESULT_OK) {
          pendingFileActions.add(0, uri);
          runFileTrashQueue(false);
        } else {
          pendingFileActionFailedCount++;
          if (pendingFileActionCode == BATCH_DELETE) {
            retention.snooze(List.of(uri.toString()), System.currentTimeMillis());
            refreshTrashSummary();
            settings.refreshTrashSummary();
            if (inTrash()) pages.get(Destination.TRASH).render();
          }
          runFileTrashQueue(true);
        }
      } else {
        finishFileTrashActions();
      }
      return;
    }
    if (code == AUTHORIZE_DELETE) {
      Uri uri = pendingDelete;
      pendingDelete = null;
      if (result == RESULT_OK && uri != null) deleteDirect(uri, false);
      else remainingDeletes.clear();
      return;
    }
    if (result != RESULT_OK || data == null) return;
    if (code == EXPORT_JPEG && pendingExport != null && data.getData() != null) {
      Uri src = Uri.parse(pendingExport), dst = data.getData();
      pendingExport = null;
      if (ioExecutor.isShutdown()) return;
      ioExecutor.execute(
          () -> {
            try {
              var item = Library.document(this, src);
              try (var s = new Images.Session(this, item, 1, 0)) {
                s.export(this, dst);
              }
              main.post(() -> toast("JPEG saved"));
            } catch (Exception e) {
              main.post(() -> toast("Couldn’t save JPEG: " + e.getMessage()));
            }
          });
      return;
    }
    if (code == OPEN_FOLDER && data.getData() != null) {
      Uri tree = data.getData();
      try {
        getContentResolver().takePersistableUriPermission(tree, persistModes(data));
        Set<String> folders =
            new HashSet<>(getSharedPreferences("library", 0).getStringSet("folders", Set.of()));
        folders.add(tree.toString());
        getSharedPreferences("library", 0).edit().putStringSet("folders", folders).apply();
        libraryDirty = true;
        settings.refreshStorageSummary();
        reload();
      } catch (SecurityException e) {
        toast("Folder access wasn’t granted");
      }
      return;
    }
    if (code != OPEN_FILES) return;
    List<Uri> selected = new ArrayList<>();
    if (data.getClipData() != null)
      for (int i = 0; i < data.getClipData().getItemCount(); i++)
        selected.add(data.getClipData().getItemAt(i).getUri());
    else if (data.getData() != null) selected.add(data.getData());
    Set<String> imports =
        new HashSet<>(getSharedPreferences("library", 0).getStringSet("imports", Set.of()));
    for (Uri uri : selected) {
      try {
        getContentResolver().takePersistableUriPermission(uri, persistModes(data));
        imports.add(uri.toString());
      } catch (SecurityException e) {
        toast("This provider grants temporary access only");
      }
    }
    getSharedPreferences("library", 0).edit().putStringSet("imports", imports).apply();
    if (!selected.isEmpty()) {
      if (selected.size() == 1) openExternal(selected.get(0));
      else nav.setSelectedItemId(R.id.photos);
      libraryDirty = true;
      reload();
    }
  }

  private void reload() {
    if (isDestroyed()) return;
    libraryDirty = false;
    int token = ++generation;
    long mediaGen = Library.mediaStoreGeneration(this);
    indexer.execute(
        () -> {
          try {
            if (token != generation) return;
            List<Library.Stack> result = Library.load(this);
            Library.TrashLoad trashLoad = Library.trashedWithStatus(this);
            if (token != generation) return;
            List<Library.Stack> trash = trashLoad.stacks();
            TrashRetention.SyncResult seenSync =
                retention.syncBackground(trash, trashLoad.complete());
            main.post(
                () -> {
                  if (isDestroyed() || token != generation) return;
                  loaded = true;
                  lastMediaStoreGen = mediaGen;
                  loadError = null;
                  stacks = result;
                  trashed = trash;
                  retention.applySync(seenSync);
                  List<Library.Stack> current = inTrash() ? trash : result;
                  if (!selection.isEmpty() || !restoreSelection.isEmpty()) {
                    Set<Uri> present = new HashSet<>();
                    for (var group : current)
                      for (var item : group.members()) {
                        present.add(item.uri());
                        if (restoreSelection.contains(item.uri().toString()))
                          selection.put(item.uri(), item);
                      }
                    selection.keySet().retainAll(present);
                    restoreSelection.clear();
                  }
                  refreshLibrary();
                  if (restoreScrollPos >= 0) {
                    Timeline tl = activePage().timeline;
                    if (tl != null && tl.view.getLayoutManager() instanceof androidx.recyclerview.widget.LinearLayoutManager lm) {
                      lm.scrollToPositionWithOffset(restoreScrollPos, restoreScrollOffset);
                    }
                    restoreScrollPos = -1;
                    restoreScrollOffset = 0;
                  }
                  if (canManageMediaSilently()) maybeSilentAutoDeleteTrash();
                  else if (inTrash()) maybeAutoDeleteTrash();
                  else maybeShowLaunchTrashReminder();
                  if (restoreUri != null) {
                    String saved = restoreUri;
                    long savedPos = restoreVideoPos;
                    Boolean savedPlaying = restoreVideoPlaying;
                    restoreUri = null;
                    restoreVideoPos = -1L;
                    restoreVideoPlaying = null;
                    for (var stack : current)
                      for (var item : stack.members())
                        if (item.uri().toString().equals(saved)) {
                          showViewer(
                              stack, stack.members().indexOf(item), null, savedPos, savedPlaying);
                          return;
                        }
                    if (!inTrash()) openExternal(Uri.parse(saved));
                  }
                });
          } catch (Exception e) {
            main.post(
                () -> {
                  if (!isDestroyed() && token == generation) {
                    loaded = true;
                    libraryDirty = true;
                    loadError = e.getMessage();
                    refreshLibrary();
                  }
                });
          }
        });
  }

  private void openExternal(Uri uri) {
    if (ioExecutor.isShutdown()) return;
    ioExecutor.execute(
        () -> {
          try {
            Library.Item item = Library.document(this, uri);
            main.post(
                () -> {
                  if (!isDestroyed()) open(new Library.Stack(List.of(item), null));
                });
          } catch (Exception e) {
            main.post(() -> toast("Couldn’t open file: " + e.getMessage()));
          }
        });
  }

  boolean isFavorite(Library.Item i) {
    return favorites.contains(i.uri().toString());
  }

  void toggleFavorite(Library.Item i) {
    String id = i.uri().toString();
    if (!favorites.remove(id)) favorites.add(id);
    if (viewer == null) {
      pages.get(Destination.FAVORITES).render();
      Timeline grid = activePage().timeline;
      if (grid != null) grid.updateFavorites();
    } else refreshFavorites = true;
    getSharedPreferences("library", 0)
        .edit()
        .putStringSet("favorites", new HashSet<>(favorites))
        .apply();
  }

  private static int persistModes(Intent result) {
    return result.getFlags()
        & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
  }

  int tileEdge() {
    Timeline grid = activePage().timeline;
    return (grid == null ? pages.get(Destination.PHOTOS).timeline : grid).tileEdge();
  }

  boolean selecting() {
    return selectMode || !selection.isEmpty();
  }

  boolean selected(Library.Item item) {
    return selection.containsKey(item.uri());
  }

  void toggleSelection(Library.Item item) {
    if (selection.remove(item.uri()) == null) selection.put(item.uri(), item);
    if (selection.isEmpty()) selectMode = false;
    updateSelectionBar();
    activePage().timeline.updateSelection();
  }

  boolean setItemSelected(Library.Item item, boolean selected) {
    if (selected) {
      if (selection.containsKey(item.uri())) return false;
      selection.put(item.uri(), item);
      return true;
    }
    return selection.remove(item.uri()) != null;
  }

  void onBatchSelectionChanged() {
    updateSelectionBar();
    Timeline timeline = activePage().timeline;
    if (timeline != null) timeline.updateSelection();
  }

  private void setSelectionBarHardwareLayer(boolean active) {
    if (selectionBarLayerActive == active || selectionBar == null) return;
    selectionBarLayerActive = active;
    selectionBar.setLayerType(active ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE, null);
  }

  private LinearLayout activeTopBar() {
    return tab.isHome() ? libraryBar : standaloneBar;
  }

  private void updateSelectionBar() {
    boolean selecting = selecting();
    boolean wasVisible = selectionBar.getVisibility() == View.VISIBLE;
    boolean wasActive = wasVisible && selectionBar.isClickable();
    boolean entering = selecting && !wasActive;
    LinearLayout topBar = activeTopBar();
    LinearLayout otherBar = topBar == libraryBar ? standaloneBar : libraryBar;
    otherBar.animate().cancel();
    otherBar.setVisibility(View.VISIBLE);
    otherBar.setAlpha(1f);
    selectionBar.setClickable(selecting);
    if (selecting && !wasVisible) {
      selectionBar.animate().cancel();
      topBar.animate().cancel();
      setSelectionBarHardwareLayer(false);
      selectionBar.setVisibility(View.VISIBLE);
      topBar.setVisibility(View.INVISIBLE);
      int dur = settings.duration(180);
      if (dur == 0) {
        selectionBar.setAlpha(1f);
        selectionBar.setTranslationY(0f);
      } else {
        setSelectionBarHardwareLayer(true);
        selectionBar.setAlpha(0f);
        selectionBar.setTranslationY(-dp(8));
        selectionBar
            .animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(dur)
            .setInterpolator(Motion.EMPHASIZED_DECELERATE)
            .withEndAction(() -> setSelectionBarHardwareLayer(false))
            .start();
      }
    } else if (selecting) {
      if (entering) {
        selectionBar.animate().cancel();
        topBar.animate().cancel();
        if (selectionBar.getAlpha() >= 1f && selectionBar.getTranslationY() == 0f) {
          setSelectionBarHardwareLayer(false);
          selectionBar.setAlpha(1f);
          selectionBar.setTranslationY(0f);
        } else {
          int dur = settings.duration(150);
          if (dur == 0) {
            setSelectionBarHardwareLayer(false);
            selectionBar.setAlpha(1f);
            selectionBar.setTranslationY(0f);
          } else {
            setSelectionBarHardwareLayer(true);
            selectionBar
                .animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(dur)
                .setInterpolator(Motion.EMPHASIZED_DECELERATE)
                .withEndAction(() -> setSelectionBarHardwareLayer(false))
                .start();
          }
        }
      }
      topBar.setVisibility(View.INVISIBLE);
    } else if (wasActive) {
      selectionBar.animate().cancel();
      topBar.animate().cancel();
      topBar.setVisibility(View.VISIBLE);
      int dur = settings.duration(140);
      if (dur == 0) {
        setSelectionBarHardwareLayer(false);
        selectionBar.setAlpha(0f);
        selectionBar.setTranslationY(0f);
        selectionBar.setVisibility(View.INVISIBLE);
        topBar.setAlpha(1f);
      } else {
        setSelectionBarHardwareLayer(true);
        topBar.setAlpha(.4f);
        topBar
            .animate()
            .alpha(1f)
            .setDuration(settings.duration(160))
            .setInterpolator(Motion.EMPHASIZED_DECELERATE)
            .start();
        selectionBar
            .animate()
            .alpha(0f)
            .translationY(-dp(6))
            .setDuration(dur)
            .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
            .withEndAction(
                () -> {
                  setSelectionBarHardwareLayer(false);
                  if (!selecting()) {
                    selectionBar.setVisibility(View.INVISIBLE);
                    selectionBar.setTranslationY(0f);
                  }
                })
            .start();
      }
    } else if (!wasVisible) {
      selectionBar.setVisibility(View.INVISIBLE);
      topBar.setVisibility(View.VISIBLE);
      topBar.setAlpha(1f);
    }
    if (entering) search.finishEditing();
    search.setEnabled(!selecting);
    selectionCount.setText(
        getResources()
            .getQuantityString(R.plurals.selection_count, selection.size(), selection.size()));
    var page = activePage();
    boolean canSelectAll = page.timeline != null && !page.albums() && !page.visible.isEmpty();
    selectionSelectAll.setVisibility(canSelectAll ? View.VISIBLE : View.GONE);
    if (canSelectAll) {
      boolean allSelected = isAllSelected(page);
      selectionSelectAll.setText(allSelected ? "None" : "All");
      String selectLabel = allSelected ? "Deselect all items" : "Select all items";
      selectionSelectAll.setContentDescription(selectLabel);
      selectionSelectAll.setTooltipText(selectLabel);
    }
    boolean trash = inTrash();
    selectionFavorite.setVisibility(trash ? View.GONE : View.VISIBLE);
    if (!trash && !selection.isEmpty()) {
      boolean allFav = true;
      for (Library.Item item : selection.values()) {
        if (!isFavorite(item)) {
          allFav = false;
          break;
        }
      }
      selectionFavorite.setImageResource(allFav ? R.drawable.ic_heart : R.drawable.ic_heart_outline);
      String favLabel = allFav ? "Remove selected from favorites" : "Favorite selected items";
      selectionFavorite.setContentDescription(favLabel);
      selectionFavorite.setTooltipText(favLabel);
    }
    selectionShare.setVisibility(trash ? View.GONE : View.VISIBLE);
    selectionRestore.setVisibility(trash ? View.VISIBLE : View.GONE);
    boolean hasItems = !selection.isEmpty();
    float actionAlpha = hasItems ? 1f : 0.38f;
    selectionFavorite.setEnabled(hasItems);
    selectionFavorite.setAlpha(actionAlpha);
    selectionShare.setEnabled(hasItems);
    selectionShare.setAlpha(actionAlpha);
    selectionRestore.setEnabled(hasItems);
    selectionRestore.setAlpha(actionAlpha);
    selectionDelete.setEnabled(hasItems);
    selectionDelete.setAlpha(actionAlpha);
    boolean canTrashAny = false;
    if (!trash) {
      for (Library.Item item : selection.values()) {
        if (canMoveToTrash(item)) {
          canTrashAny = true;
          break;
        }
      }
    }
    String action = trash || !canTrashAny ? "Delete permanently" : "Move to Trash";
    selectionDelete.setContentDescription(action);
    selectionDelete.setTooltipText(action);
    pager.setUserInputEnabled(!selecting);
  }

  private boolean isAllSelected(LibraryPage page) {
    if (page.visible.isEmpty() || selection.size() < page.visible.size()) return false;
    for (var stack : page.visible) {
      if (!selection.containsKey(stack.cover().uri())) return false;
    }
    return true;
  }

  private void toggleSelectAll() {
    var page = activePage();
    if (page.timeline == null || page.albums() || page.visible.isEmpty()) return;
    if (isAllSelected(page)) {
      clearSelection();
      return;
    }
    for (var stack : page.visible) {
      var cover = stack.cover();
      selection.put(cover.uri(), cover);
    }
    updateSelectionBar();
    page.timeline.updateSelection();
  }

  private void clearSelection() {
    selectMode = false;
    selection.clear();
    updateSelectionBar();
    Timeline timeline = activePage().timeline;
    if (timeline != null) timeline.updateSelection();
  }

  private void favoriteSelection() {
    if (selection.isEmpty()) return;
    boolean add = selection.values().stream().anyMatch(item -> !isFavorite(item));
    for (Uri uri : selection.keySet()) {
      if (add) favorites.add(uri.toString());
      else favorites.remove(uri.toString());
    }
    getSharedPreferences("library", 0)
        .edit()
        .putStringSet("favorites", new HashSet<>(favorites))
        .apply();
    clearSelection();
    hapticConfirm(selectionFavorite);
    LibraryPage page = pages.get(Destination.FAVORITES);
    page.render();
    for (var p : pages.values()) {
      if (p.timeline != null) p.timeline.updateFavorites();
    }
    if (albumFolder != null && albumFolder.timeline != null) {
      albumFolder.timeline.updateFavorites();
    }
    if (tab == Destination.FAVORITES) {
      updateCount(page);
      attachScrollHandle(page.timeline);
      prefetchTiles(page.timeline);
    }
  }

  static Intent shareIntent(List<Library.Item> items) {
    var first = items.get(0);
    boolean allVideo = items.stream().allMatch(Library.Item::video);
    boolean allPhoto = items.stream().noneMatch(Library.Item::video);
    String mime = items.size() == 1 ? (first.jxl() ? "image/jxl" : first.mime()) : "";
    if (mime.isEmpty() || mime.equals("application/octet-stream"))
      mime = allVideo ? "video/*" : allPhoto ? "image/*" : "*/*";
    var uris = new ArrayList<Uri>();
    ClipData clip = ClipData.newRawUri(first.name(), first.uri());
    for (Library.Item item : items) {
      if (!uris.isEmpty()) clip.addItem(new ClipData.Item(item.uri()));
      uris.add(item.uri());
    }
    Intent send =
        new Intent(uris.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE)
            .setType(mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    if (uris.size() == 1) send.putExtra(Intent.EXTRA_STREAM, first.uri());
    else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
    send.setClipData(clip);
    return Intent.createChooser(send, null);
  }

  void share(Library.Item item) {
    shareItems(List.of(item));
  }

  private void shareItems(List<Library.Item> items) {
    if (items.isEmpty()) return;
    if (!GallerySettings.needsJxlConversion(items, settings != null && settings.shareJxlAsJpeg())) {
      launchShareChooser(items);
      return;
    }
    if (preparingShare || ioExecutor.isShutdown()) return;
    preparingShare = true;
    int jxlCount = 0;
    for (Library.Item item : items) if (item.jxl()) jxlCount++;
    int quality = settings.shareJpegQuality();
    String msg =
        jxlCount == 1
            ? getString(R.string.share_preparing_jpeg)
            : getString(R.string.share_preparing_jpegs, jxlCount);
    if (activeSnackbar != null) activeSnackbar.dismiss();
    Snackbar progressBar = Snackbar.make(root, msg, Snackbar.LENGTH_INDEFINITE);
    if (tab.isHome() && nav != null && nav.isShown()) progressBar.setAnchorView(nav);
    activeSnackbar = progressBar;
    progressBar.show();
    List<Library.Item> snapshot = List.copyOf(items);
    ioExecutor.execute(
        () -> {
          List<Library.Item> prepared = new ArrayList<>(snapshot.size());
          int failedCount = 0;
          java.io.File sharedDir = new java.io.File(getCacheDir(), "shared");
          cleanupStaleSharedFiles(sharedDir);
          Set<String> usedNames = new HashSet<>();
          for (Library.Item item : snapshot) {
            if (!item.jxl()) {
              prepared.add(item);
              continue;
            }
            try {
              java.io.File outFile = convertJxlForSharing(item, sharedDir, usedNames, quality);
              Uri contentUri =
                  androidx.core.content.FileProvider.getUriForFile(
                      this, getPackageName() + ".fileprovider", outFile);
              prepared.add(
                  new Library.Item(
                      contentUri,
                      outFile.getName(),
                      "image/jpeg",
                      item.folder(),
                      item.time(),
                      outFile.length(),
                      item.modified(),
                      false,
                      item.expires(),
                      item.duration()));
            } catch (Exception e) {
              failedCount++;
              prepared.add(item);
            }
          }
          int failures = failedCount;
          main.post(
              () -> {
                preparingShare = false;
                if (activeSnackbar == progressBar) {
                  progressBar.dismiss();
                  activeSnackbar = null;
                }
                if (isDestroyed() || isFinishing()) return;
                if (failures > 0) {
                  toast(getString(R.string.share_jxl_convert_failed));
                }
                launchShareChooser(prepared);
              });
        });
  }

  private void launchShareChooser(List<Library.Item> items) {
    try {
      startActivity(shareIntent(items));
    } catch (ActivityNotFoundException | SecurityException e) {
      toast("Unable to share the selection.");
    }
  }

  private void cleanupStaleSharedFiles(java.io.File sharedDir) {
    if (!sharedDir.exists()) return;
    java.io.File[] files = sharedDir.listFiles();
    if (files == null) return;
    long now = System.currentTimeMillis();
    for (java.io.File f : files) {
      if (f.isFile()
          && GallerySettings.isStaleSharedFile(
              f.lastModified(), now, GallerySettings.SHARED_FILE_TTL_MS)) {
        //noinspection ResultOfMethodCallIgnored
        f.delete();
      }
    }
  }

  private java.io.File convertJxlForSharing(
      Library.Item item, java.io.File sharedDir, Set<String> usedNames, int quality)
      throws Exception {
    if (!sharedDir.exists() && !sharedDir.mkdirs()) {
      throw new java.io.IOException("Unable to create share cache directory");
    }
    String fileName = GallerySettings.sharedJpegFileName(item.name(), usedNames);
    java.io.File outFile = new java.io.File(sharedDir, fileName);
    java.io.File tempFile = new java.io.File(sharedDir, fileName + ".tmp");
    boolean reconstructed = false;
    try (var probe = new Images.Session(this, item, 1, 0)) {
      if (probe.info.optBoolean("reconstruct")) {
        try {
          probe.export(this, Uri.fromFile(tempFile));
          if (tempFile.length() > 0L) reconstructed = true;
        } catch (Exception ignored) {
          // Fall back to pixel re-encoding if JPEG reconstruction fails.
          //noinspection ResultOfMethodCallIgnored
          tempFile.delete();
        }
      }
    }
    if (!reconstructed) {
      try (var session = new Images.Session(this, item, 8192, 0)) {
        byte[] exif = null;
        try {
          exif = session.exifBytes();
        } catch (Exception ignored) {
          // Proceed without EXIF if metadata extraction fails.
        }
        android.graphics.Bitmap bitmap = session.render(0);
        byte[] jpegBytes;
        try {
          var baos = new java.io.ByteArrayOutputStream(Math.max(16384, bitmap.getByteCount() / 6));
          if (!bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, baos)) {
            throw new java.io.IOException("JPEG compression failed");
          }
          jpegBytes = baos.toByteArray();
        } finally {
          bitmap.recycle();
        }
        boolean hasExif = false;
        if (exif != null && exif.length >= 8) {
          byte[] withExif = GallerySettings.injectExifApp1(jpegBytes, exif);
          hasExif = withExif != jpegBytes;
          jpegBytes = withExif;
        }
        try (var out = new java.io.FileOutputStream(tempFile)) {
          out.write(jpegBytes);
        }
        if (hasExif) {
          try {
            // session.render(0) already returns oriented pixels; avoid double rotation.
            var ei = new androidx.exifinterface.media.ExifInterface(tempFile);
            ei.setAttribute(
                androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                String.valueOf(androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL));
            ei.saveAttributes();
          } catch (Exception ignored) {
            // Keep written JPEG with original EXIF if orientation rewrite fails.
          }
        }
      }
    }
    if (outFile.exists()) {
      //noinspection ResultOfMethodCallIgnored
      outFile.delete();
    }
    if (!tempFile.renameTo(outFile)) {
      //noinspection ResultOfMethodCallIgnored
      tempFile.delete();
      throw new java.io.IOException("Failed to finalize shared JPEG");
    }
    return outFile;
  }

  private void deleteSelection() {
    if (!selecting() || selection.isEmpty()) return;
    boolean trash = inTrash();
    var burstChoices = new LinkedHashMap<Uri, Library.Item>();
    boolean hasBurst = false;
    for (var item : selection.values()) {
      Library.Stack stack = visibleStack(item);
      if (stack != null && stack.members().size() > 1) hasBurst = true;
      for (var frame : stack == null ? List.of(item) : stack.members())
        burstChoices.putIfAbsent(frame.uri(), frame);
    }
    if (hasBurst && !trash && burstChoices.size() > selection.size()) {
      chooseBurstFrames(List.copyOf(burstChoices.values()), selection.keySet());
      return;
    }
    var items = new LinkedHashMap<Uri, Library.Item>();
    for (var item : selection.values()) {
      Library.Stack stack = visibleStack(item);
      if (stack == null) {
        items.putIfAbsent(item.uri(), item);
      } else {
        for (var member : trash ? stack.members() : stack.allItems())
          items.putIfAbsent(member.uri(), member);
      }
    }
    removeItems(List.copyOf(items.values()));
  }

  private Library.Stack visibleStack(Library.Item item) {
    var page = activePage();
    Integer index = page.positions.get(item.uri());
    return index == null ? null : page.visible.get(index);
  }

  private void chooseBurstFrames(List<Library.Item> items, Set<Uri> preselected) {
    String[] labels = items.stream().map(Library.Item::name).toArray(String[]::new);
    var dialog =
        new MaterialAlertDialogBuilder(this)
            .setTitle("Choose frames to remove")
            .setMultiChoiceItems(
                labels, null, (d, index, selected) -> updateBurstChoices((AlertDialog) d))
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Select all", null)
            .setPositiveButton(
                "Continue",
                (d, w) -> {
                  var chosen = new LinkedHashMap<Uri, Library.Item>();
                  var list = ((AlertDialog) d).getListView();
                  for (int i = 0; i < items.size(); i++) {
                    if (!list.isItemChecked(i)) continue;
                    var item = items.get(i);
                    chosen.putIfAbsent(item.uri(), item);
                    Library.Stack stack = visibleStack(item);
                    if (stack != null && stack.motion() != null)
                      chosen.putIfAbsent(stack.motion().uri(), stack.motion());
                  }
                  if (!chosen.isEmpty()) removeItems(List.copyOf(chosen.values()));
                })
            .create();
    dialog.setOnShowListener(
        d -> {
          var list = dialog.getListView();
          for (int i = 0; i < items.size(); i++)
            if (preselected.contains(items.get(i).uri())) list.setItemChecked(i, true);
          var all = dialog.getButton(DialogInterface.BUTTON_NEUTRAL);
          all.setOnClickListener(
              v -> {
                boolean selectAll = list.getCheckedItemCount() != items.size();
                for (int i = 0; i < items.size(); i++) list.setItemChecked(i, selectAll);
                updateBurstChoices(dialog);
              });
          updateBurstChoices(dialog);
        });
    dialog.setOnDismissListener(
        d -> {
          if (viewer != null) viewer.setDialogPaused(false);
        });
    if (viewer != null) viewer.setDialogPaused(true);
    dialog.show();
  }

  private static void updateBurstChoices(AlertDialog dialog) {
    var list = dialog.getListView();
    int count = list.getCheckedItemCount();
    dialog.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(count > 0);
    dialog
        .getButton(DialogInterface.BUTTON_NEUTRAL)
        .setText(count == list.getCount() ? "Clear all" : "Select all");
  }

  void trashSettingsChanged() {
    retention.clearSnoozes();
    refreshTrashSummary();
    pages.get(Destination.TRASH).render();
    settings.refreshTrashSummary();
    main.post(
        canManageMediaSilently() ? this::maybeSilentAutoDeleteTrash : this::maybeAutoDeleteTrash);
  }

  private boolean isTrashBusy() {
    return resolvingTrash
        || deletingSilently
        || !pendingBatch.isEmpty()
        || pendingFileActionUri != null
        || !pendingFileActions.isEmpty();
  }

  void cleanupExpiredTrashDirect() {
    if (Build.VERSION.SDK_INT < 30 || isTrashBusy()) return;
    retention.clearSnoozes();
    TrashRetention.Summary summary = refreshTrashSummary();
    if (summary.expiredUris().isEmpty()) return;
    trashRequest(
        summary.expiredUris(), summary.expiredUris(), summary.expiredStacks(), BATCH_DELETE);
  }

  private void restoreAllFromTrash() {
    if (!inTrash() || viewer != null || trashed.isEmpty() || isTrashBusy()) return;
    var uris = new LinkedHashSet<Uri>();
    for (var stack : trashed) for (var item : stack.allItems()) uris.add(item.uri());
    if (uris.isEmpty()) return;
    int count = trashed.size();
    String size = Formatter.formatShortFileSize(this, Library.totalSizeBytes(trashed));
    new MaterialAlertDialogBuilder(this)
        .setTitle("Restore all from Trash?")
        .setMessage(
            "Restore "
                + count
                + (count == 1 ? " item (" : " items (")
                + size
                + ") back to your library?")
        .setNegativeButton("Cancel", null)
        .setPositiveButton(
            "Restore all",
            (dialog, which) -> {
              var list = List.copyOf(uris);
              trashRequest(list, list, count, RESTORE_TRASH);
            })
        .show();
  }

  private void deleteAllFromTrash() {
    if (!inTrash() || viewer != null || trashed.isEmpty() || isTrashBusy()) return;
    var uris = new LinkedHashSet<Uri>();
    for (var stack : trashed) for (var item : stack.allItems()) uris.add(item.uri());
    if (uris.isEmpty()) return;
    int count = trashed.size();
    String size = Formatter.formatShortFileSize(this, Library.totalSizeBytes(trashed));
    new MaterialAlertDialogBuilder(this)
        .setTitle("Delete all from Trash?")
        .setMessage(
            "Permanently delete "
                + count
                + (count == 1
                    ? " item (" + size + ")? This cannot be undone."
                    : " items (" + size + ")? This cannot be undone."))
        .setNegativeButton("Cancel", null)
        .setPositiveButton(
            "Delete all",
            (dialog, which) -> {
              var list = List.copyOf(uris);
              trashRequest(list, list, count, BATCH_DELETE);
            })
        .show();
  }

  long trashSeenAt(Library.Item item) {
    return retention.seenAt(item);
  }

  long trashExpiresAt(Library.Item item) {
    return retention.expiresAt(item, settings.trashDays());
  }

  String trashExpiryLabel(Library.Item item) {
    return retention.expiryLabel(item, settings.trashDays(), System.currentTimeMillis());
  }

  String trashShortExpiry(Library.Item item) {
    return retention.shortExpiry(item, settings.trashDays(), System.currentTimeMillis());
  }

  boolean isTrashUrgent(Library.Item item) {
    return retention.isUrgent(item, settings.trashDays(), System.currentTimeMillis());
  }

  TrashRetention.Snapshot trashSnapshot() {
    return retention.snapshot(settings.trashDays(), System.currentTimeMillis());
  }

  private Timeline.TrashBanner buildTrashBanner(
      TrashRetention.Summary cachedSummary, List<Library.Stack> items) {
    long now = System.currentTimeMillis();
    TrashRetention.Summary summary =
        cachedSummary != null
            ? cachedSummary
            : retention.summarize(items, settings.trashDays(), now);
    int count = summary.totalStacks();
    String size = Formatter.formatShortFileSize(this, summary.totalBytes());
    String titleText = count + (count == 1 ? " item · " : " items · ") + size + " in Trash";
    int days = settings.trashDays();
    String expiredSize =
        summary.expiredBytes() > 0L
            ? Formatter.formatShortFileSize(this, summary.expiredBytes())
            : "";
    boolean silent = canManageMediaSilently();
    String policy;
    if (days > 0) {
      String schedule =
          "Auto-delete after "
              + (days == 1 ? "1 day" : days + " days")
              + (silent ? " (silent)" : "");
      if (summary.expiredStacks() > 0) {
        String expNote = expiredSize.isEmpty() ? "" : " (" + expiredSize + ")";
        policy = schedule + " · " + summary.expiredStacks() + " expired" + expNote;
      } else {
        String next = TrashRetention.nextExpiryPhrase(summary.nextExpiryMs(), now);
        policy =
            next.isEmpty()
                ? schedule + " · Android clears Trash after 30 days"
                : schedule + " · " + next;
      }
    } else {
      String next = TrashRetention.nextExpiryPhrase(summary.nextExpiryMs(), now);
      policy =
          next.isEmpty()
              ? "Off · Android clears Trash after 30 days"
              : "Off · Android clears Trash after 30 days · " + next;
    }
    boolean showEnableSilent = Build.VERSION.SDK_INT >= 31 && days > 0 && !silent;
    return new Timeline.TrashBanner(
        titleText, policy, summary.expiredStacks(), expiredSize, showEnableSilent);
  }

  private void maybeSilentAutoDeleteTrash() {
    if (Build.VERSION.SDK_INT < 31
        || !canManageMediaSilently()
        || settings.trashDays() <= 0
        || isTrashBusy()
        || trashed.isEmpty()) {
      return;
    }
    TrashRetention.Summary summary = refreshTrashSummary();
    if (summary.dueUris().isEmpty()) return;
    List<Uri> uris = summary.dueUris();
    int dueStacks = summary.dueStacks();
    long dueBytes = summary.dueBytes();
    deletingSilently = true;
    if (ioExecutor.isShutdown()) {
      deletingSilently = false;
      return;
    }
    ioExecutor.execute(
        () -> {
          var succeeded = new ArrayList<Uri>(uris.size());
          var failed = new ArrayList<Uri>();
          var resolver = getContentResolver();
          var extras = new Bundle();
          extras.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
          for (Uri uri : uris) {
            if (!TrashRetention.isTrashManagedUri(uri)) {
              failed.add(uri);
              continue;
            }
            try {
              if (Build.VERSION.SDK_INT >= 30 && resolver.delete(uri, extras) > 0)
                succeeded.add(uri);
              else failed.add(uri);
            } catch (RuntimeException ignored) {
              failed.add(uri);
            }
          }
          main.post(
              () -> {
                deletingSilently = false;
                if (isDestroyed()) return;
                if (!succeeded.isEmpty()) {
                  clearMetadataForDeleted(succeeded);
                  removeFromCurrentPage(succeeded);
                  int n = failed.isEmpty() ? dueStacks : succeeded.size();
                  String sizeNote =
                      failed.isEmpty() && dueBytes > 0L
                          ? " (" + Formatter.formatShortFileSize(this, dueBytes) + ")"
                          : "";
                  snackbar(
                      "Auto-deleted "
                          + n
                          + (n == 1 ? " expired item" : " expired items")
                          + sizeNote,
                      null,
                      null);
                }
                if (!failed.isEmpty()) {
                  var snoozeKeys = new ArrayList<String>(failed.size());
                  for (Uri uri : failed) snoozeKeys.add(uri.toString());
                  retention.snooze(snoozeKeys, System.currentTimeMillis());
                  refreshTrashSummary();
                  settings.refreshTrashSummary();
                  if (inTrash()) pages.get(Destination.TRASH).render();
                }
              });
        });
  }

  private void maybeShowLaunchTrashReminder() {
    if (launchReminderShown
        || Build.VERSION.SDK_INT < 30
        || canManageMediaSilently()
        || settings.trashDays() <= 0
        || !settings.trashLaunchReminder()
        || inTrash()
        || selecting()
        || viewer != null
        || isTrashBusy()
        || trashSummary.dueStacks() <= 0) {
      return;
    }
    launchReminderShown = true;
    int n = trashSummary.dueStacks();
    String size =
        trashSummary.dueBytes() > 0L
            ? " (" + Formatter.formatShortFileSize(this, trashSummary.dueBytes()) + ")"
            : "";
    String text = n + (n == 1 ? " expired item in Trash" : " expired items in Trash") + size;
    snackbar(
        text,
        "Clean up",
        () -> {
          selectTab(Destination.TRASH);
          cleanupExpiredTrashDirect();
        });
  }

  private void maybeAutoDeleteTrash() {
    if (canManageMediaSilently()) {
      maybeSilentAutoDeleteTrash();
      return;
    }
    int days = settings.trashDays();
    if (days <= 0
        || tab != Destination.TRASH
        || selecting()
        || viewer != null
        || autoDeleteShowing
        || isTrashBusy()
        || trashed.isEmpty()) return;
    long now = System.currentTimeMillis();
    TrashRetention.Summary summary = refreshTrashSummary();
    if (summary.dueStacks() <= 0 || summary.dueUris().isEmpty()) return;
    int count = summary.dueStacks();
    String age = days == 1 ? "1 day" : days + " days";
    String sizeNote =
        summary.dueBytes() > 0L
            ? " (" + Formatter.formatShortFileSize(this, summary.dueBytes()) + ")"
            : "";
    boolean[] acted = {false};
    autoDeleteShowing = true;
    autoDeleteDialog =
        new MaterialAlertDialogBuilder(this)
            .setTitle("Delete expired items?")
            .setMessage(
                count
                    + (count == 1 ? " item" : " items")
                    + sizeNote
                    + (count == 1 ? " has" : " have")
                    + " been in Trash longer than "
                    + age
                    + ". Permanently delete "
                    + (count == 1 ? "it?" : "them?"))
            .setNegativeButton("Keep", null)
            .setNeutralButton(
                "Schedule",
                (dialog, which) -> {
                  acted[0] = true;
                  openTrashSchedule();
                })
            .setPositiveButton(
                "Delete",
                (dialog, which) -> {
                  acted[0] = true;
                  trashRequest(
                      summary.dueUris(), summary.dueUris(), summary.dueStacks(), BATCH_DELETE);
                })
            .setOnDismissListener(
                dialog -> {
                  autoDeleteShowing = false;
                  autoDeleteDialog = null;
                  if (!acted[0] && !isDestroyed()) {
                    retention.snooze(summary.dueKeys(), now);
                    refreshTrashSummary();
                    settings.refreshTrashSummary();
                  }
                })
            .show();
  }

  boolean inTrash() {
    return tab == Destination.TRASH;
  }

  boolean canMoveToTrash(Library.Item item) {
    if (Build.VERSION.SDK_INT < 30) return false;
    Uri uri = item.uri();
    String authority = uri.getAuthority();
    return TrashRetention.isTrashManagedUri(uri)
        || ("com.android.externalstorage.documents".equals(authority)
                || "com.android.providers.media.documents".equals(authority))
            && DocumentsContract.isDocumentUri(this, uri);
  }

  private void removeItems(List<Library.Item> items) {
    if (isTrashBusy()) return;
    var uris = items.stream().map(Library.Item::uri).collect(java.util.stream.Collectors.toList());
    if (inTrash()) {
      trashRequest(uris, uris, uris.size(), BATCH_DELETE);
    } else if (items.stream().allMatch(item -> TrashRetention.isTrashManagedUri(item.uri()))
        && Build.VERSION.SDK_INT >= 30) {
      trashRequest(uris, uris, uris.size(), MOVE_TO_TRASH);
    } else if (items.stream().noneMatch(this::canMoveToTrash)) {
      confirmPermanentDelete(uris);
    } else {
      resolvingTrash = true;
      if (ioExecutor.isShutdown()) {
        resolvingTrash = false;
        return;
      }
      ioExecutor.execute(
          () -> {
            var targets = new LinkedHashSet<Uri>();
            var affected = new LinkedHashSet<Uri>();
            var unsupported = new ArrayList<Uri>();
            int supported = 0;
            for (var item : items) {
              Uri target = mediaTrashUri(item);
              if (target == null) {
                unsupported.add(item.uri());
                continue;
              }
              targets.add(target);
              affected.add(item.uri());
              affected.add(target);
              supported++;
            }
            int supportedCount = supported;
            main.post(
                () -> {
                  if (isDestroyed()) return;
                  resolvingTrash = false;
                  if (targets.isEmpty()) {
                    confirmPermanentDelete(uris);
                  } else if (unsupported.isEmpty()) {
                    trashRequest(
                        List.copyOf(targets), List.copyOf(affected), supportedCount, MOVE_TO_TRASH);
                  } else {
                    confirmMixedTrash(
                        List.copyOf(targets), List.copyOf(affected), supportedCount, unsupported);
                  }
                });
          });
    }
  }

  private void confirmMixedTrash(
      List<Uri> targets, List<Uri> affected, int supportedCount, List<Uri> unsupported) {
    int permanentCount = unsupported.size();
    var dialog =
        new MaterialAlertDialogBuilder(this)
            .setTitle("Some files don’t support Trash")
            .setMessage(
                supportedCount
                    + (supportedCount == 1 ? " item" : " items")
                    + " can be moved to Trash, while "
                    + permanentCount
                    + (permanentCount == 1
                        ? " file can only be deleted permanently."
                        : " files can only be deleted permanently."))
            .setNegativeButton("Cancel", null)
            .setNeutralButton(
                "Trash " + supportedCount + " only",
                (d, w) -> trashRequest(targets, affected, supportedCount, MOVE_TO_TRASH))
            .setPositiveButton(
                "Trash & delete all",
                (d, w) -> {
                  pendingDirectDeletes.clear();
                  pendingDirectDeletes.addAll(unsupported);
                  trashRequest(targets, affected, supportedCount, MOVE_TO_TRASH);
                })
            .setOnDismissListener(
                d -> {
                  if (viewer != null) viewer.setDialogPaused(false);
                })
            .create();
    if (viewer != null) viewer.setDialogPaused(true);
    dialog.show();
  }

  private Uri mediaTrashUri(Library.Item item) {
    if (Build.VERSION.SDK_INT < 30 || !canMoveToTrash(item)) return null;
    Uri uri = item.uri();
    if (TrashRetention.isTrashManagedUri(uri)) return uri;
    try {
      Uri media = MediaStore.getMediaUri(this, uri);
      if (media == null) return null;
      if (Library.isPhotoOrVideoUri(media)) return media;
      try (var cursor =
          getContentResolver().query(media, new String[] {"media_type"}, null, null, null)) {
        if (cursor == null || !cursor.moveToFirst()) return null;
        int type = cursor.getInt(0);
        String volume = MediaStore.getVolumeName(media);
        if (type == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE)
          return MediaStore.Images.Media.getContentUri(volume, ContentUris.parseId(media));
        if (type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
          return MediaStore.Video.Media.getContentUri(volume, ContentUris.parseId(media));
      }
    } catch (RuntimeException ignored) {
      // Document providers may have no corresponding MediaStore item.
    }
    return null;
  }

  private void confirmPermanentDelete(List<Uri> uris) {
    boolean single = uris.size() == 1;
    var dialog =
        new MaterialAlertDialogBuilder(this)
            .setTitle(
                single
                    ? "Delete file permanently?"
                    : "Delete " + uris.size() + " files permanently?")
            .setMessage(
                "Trash is unavailable for these files. Permanent deletion cannot be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton(
                "Delete permanently",
                (d, w) -> {
                  remainingDeletes.clear();
                  remainingDeletes.addAll(uris);
                  nextDelete();
                })
            .setOnDismissListener(
                d -> {
                  if (viewer != null) viewer.setDialogPaused(false);
                })
            .create();
    if (viewer != null) viewer.setDialogPaused(true);
    dialog.show();
  }

  private static List<Uri> subtractUris(List<Uri> all, List<Uri> excluded) {
    if (all.isEmpty() || excluded.isEmpty()) return all;
    var skip = new HashSet<>(excluded);
    var kept = new ArrayList<Uri>(all.size());
    for (Uri uri : all) {
      if (!skip.contains(uri)) kept.add(uri);
    }
    return kept;
  }

  private List<Uri> takePendingDirectDeletes() {
    if (pendingDirectDeletes.isEmpty()) return List.of();
    var copy = List.copyOf(pendingDirectDeletes);
    pendingDirectDeletes.clear();
    return copy;
  }

  private void clearPendingFileActions() {
    pendingFileActions.clear();
    pendingFileActionUndo.clear();
    pendingFileActionDirectDeletes.clear();
    pendingFileActionUri = null;
    pendingFileActionCode = 0;
    pendingFileActionDoneCount = 0;
    pendingFileActionFailedCount = 0;
    pendingFileActionSecurityError = false;
  }

  private void trashRequest(List<Uri> uris, List<Uri> affected, int count, int action) {
    if (Build.VERSION.SDK_INT < 30 || uris.isEmpty() || isTrashBusy()) return;
    TrashRetention.UriPartition<Uri> partition = TrashRetention.partitionUris(uris);
    if (partition.isEmpty()) return;
    if (Build.VERSION.SDK_INT >= 31 && canManageMediaSilently()) {
      executeSilentTrashAction(partition, affected, count, action);
      return;
    }
    if (partition.mediaUris().isEmpty()) {
      startFileTrashActions(
          partition.fileUris(), action, 0, 0, List.of(), takePendingDirectDeletes(), false);
      return;
    }
    List<Uri> mediaAffected =
        partition.fileUris().isEmpty() ? affected : subtractUris(affected, partition.fileUris());
    int mediaCount =
        partition.fileUris().isEmpty() ? count : Math.max(1, count - partition.fileUris().size());
    clearPendingFileActions();
    if (!partition.fileUris().isEmpty()) {
      pendingFileActions.addAll(partition.fileUris());
      pendingFileActionCode = action;
    }
    launchSystemTrashRequest(partition.mediaUris(), mediaAffected, mediaCount, action);
  }

  @androidx.annotation.RequiresApi(31)
  private void executeSilentTrashAction(
      TrashRetention.UriPartition<Uri> partition, List<Uri> affected, int count, int action) {
    deletingSilently = true;
    if (ioExecutor.isShutdown()) {
      deletingSilently = false;
      return;
    }
    List<Uri> mediaUris = partition.mediaUris();
    List<Uri> fileUris = partition.fileUris();
    ioExecutor.execute(
        () -> {
          var succeeded = new ArrayList<Uri>(mediaUris.size() + fileUris.size());
          var mediaFallback = new ArrayList<Uri>();
          var fileRecoverable = new ArrayList<Uri>();
          var fileFailed = new ArrayList<Uri>();
          boolean sawFileSecurityError = false;
          var resolver = getContentResolver();
          var extras = new Bundle();
          extras.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
          ContentValues values = null;
          if (action != BATCH_DELETE) {
            values = new ContentValues(1);
            values.put(MediaStore.MediaColumns.IS_TRASHED, action == MOVE_TO_TRASH ? 1 : 0);
          }
          for (Uri uri : mediaUris) {
            try {
              int updated =
                  action == BATCH_DELETE
                      ? resolver.delete(uri, extras)
                      : resolver.update(uri, values, extras);
              if (updated > 0) succeeded.add(uri);
              else mediaFallback.add(uri);
            } catch (RuntimeException ignored) {
              mediaFallback.add(uri);
            }
          }
          for (Uri uri : fileUris) {
            try {
              int updated =
                  action == BATCH_DELETE
                      ? resolver.delete(uri, extras)
                      : resolver.update(uri, values, extras);
              if (updated > 0) succeeded.add(uri);
              else fileFailed.add(uri);
            } catch (RecoverableSecurityException ignored) {
              fileRecoverable.add(uri);
            } catch (SecurityException ignored) {
              sawFileSecurityError = true;
              fileFailed.add(uri);
            } catch (RuntimeException ignored) {
              fileFailed.add(uri);
            }
          }
          boolean fileSecErr = sawFileSecurityError;
          main.post(
              () -> {
                deletingSilently = false;
                if (isDestroyed()) return;
                boolean allDone =
                    mediaFallback.isEmpty() && fileRecoverable.isEmpty() && fileFailed.isEmpty();
                int doneCount = allDone ? count : succeeded.size();
                if (!succeeded.isEmpty()) {
                  List<Uri> affectedDone;
                  if (allDone) {
                    affectedDone = affected;
                  } else if (mediaFallback.isEmpty()) {
                    var notDoneFiles = new ArrayList<Uri>(fileRecoverable.size() + fileFailed.size());
                    notDoneFiles.addAll(fileRecoverable);
                    notDoneFiles.addAll(fileFailed);
                    affectedDone = subtractUris(affected, notDoneFiles);
                  } else {
                    affectedDone = succeeded;
                  }
                  if (action == BATCH_DELETE) {
                    clearMetadataForDeleted(affectedDone);
                  } else {
                    images.evict(affectedDone, false);
                  }
                  removeFromCurrentPage(affectedDone);
                }
                if (!fileFailed.isEmpty() && action == BATCH_DELETE) {
                  var snoozeKeys = new ArrayList<String>(fileFailed.size());
                  for (Uri uri : fileFailed) snoozeKeys.add(uri.toString());
                  retention.snooze(snoozeKeys, System.currentTimeMillis());
                  refreshTrashSummary();
                  settings.refreshTrashSummary();
                  if (inTrash()) pages.get(Destination.TRASH).render();
                }
                if (!mediaFallback.isEmpty()) {
                  clearPendingFileActions();
                  pendingFileActions.addAll(fileRecoverable);
                  if (action == MOVE_TO_TRASH) pendingFileActionUndo.addAll(succeeded);
                  pendingFileActionCode = action;
                  pendingFileActionDoneCount = doneCount;
                  pendingFileActionFailedCount = fileFailed.size();
                  pendingFileActionSecurityError = fileSecErr;
                  launchSystemTrashRequest(
                      mediaFallback, mediaFallback, mediaFallback.size(), action);
                  return;
                }
                if (!fileRecoverable.isEmpty()) {
                  startFileTrashActions(
                      fileRecoverable,
                      action,
                      doneCount,
                      fileFailed.size(),
                      action == MOVE_TO_TRASH ? List.copyOf(succeeded) : List.of(),
                      action == MOVE_TO_TRASH ? takePendingDirectDeletes() : List.of(),
                      fileSecErr);
                  return;
                }
                if (action == MOVE_TO_TRASH && !pendingDirectDeletes.isEmpty()) {
                  remainingDeletes.addAll(takePendingDirectDeletes());
                  nextDelete();
                }
                showTrashResultFeedback(
                    action,
                    doneCount,
                    fileFailed.size(),
                    fileSecErr,
                    action == MOVE_TO_TRASH ? List.copyOf(succeeded) : List.of());
              });
        });
  }

  @androidx.annotation.RequiresApi(30)
  private void startFileTrashActions(
      List<Uri> fileUris,
      int action,
      int priorSucceededCount,
      int priorFailedCount,
      List<Uri> priorUndoTargets,
      List<Uri> directFollowUp,
      boolean priorSecurityError) {
    pendingFileActions.clear();
    pendingFileActions.addAll(fileUris);
    pendingFileActionUndo.clear();
    pendingFileActionUndo.addAll(priorUndoTargets);
    pendingFileActionDirectDeletes.clear();
    pendingFileActionDirectDeletes.addAll(directFollowUp);
    pendingFileActionUri = null;
    pendingFileActionCode = action;
    pendingFileActionDoneCount = priorSucceededCount;
    pendingFileActionFailedCount = priorFailedCount;
    pendingFileActionSecurityError = priorSecurityError;
    runFileTrashQueue(true);
  }

  @androidx.annotation.RequiresApi(30)
  private void runFileTrashQueue(boolean canRequestFirst) {
    if (pendingFileActions.isEmpty()) {
      finishFileTrashActions();
      return;
    }
    var queue = List.copyOf(pendingFileActions);
    pendingFileActions.clear();
    int action = pendingFileActionCode;
    deletingSilently = true;
    if (ioExecutor.isShutdown()) {
      deletingSilently = false;
      clearPendingFileActions();
      return;
    }
    ioExecutor.execute(
        () -> {
          var succeeded = new ArrayList<Uri>(queue.size());
          var failed = new ArrayList<Uri>();
          var remaining = new ArrayList<Uri>();
          Uri recoverableUri = null;
          IntentSender recoverableSender = null;
          boolean sawSecurityError = false;
          var resolver = getContentResolver();
          var extras = new Bundle();
          extras.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
          ContentValues values = null;
          if (action != BATCH_DELETE) {
            values = new ContentValues(1);
            values.put(MediaStore.MediaColumns.IS_TRASHED, action == MOVE_TO_TRASH ? 1 : 0);
          }
          for (int i = 0; i < queue.size(); i++) {
            Uri uri = queue.get(i);
            boolean allowRecover = i > 0 || canRequestFirst;
            try {
              int updated =
                  action == BATCH_DELETE
                      ? resolver.delete(uri, extras)
                      : resolver.update(uri, values, extras);
              if (updated > 0) succeeded.add(uri);
              else failed.add(uri);
            } catch (RecoverableSecurityException e) {
              if (allowRecover) {
                recoverableUri = uri;
                recoverableSender = e.getUserAction().getActionIntent().getIntentSender();
                if (i + 1 < queue.size()) remaining.addAll(queue.subList(i + 1, queue.size()));
                break;
              }
              sawSecurityError = true;
              failed.add(uri);
            } catch (SecurityException e) {
              sawSecurityError = true;
              failed.add(uri);
            } catch (RuntimeException e) {
              failed.add(uri);
            }
          }
          Uri authUri = recoverableUri;
          IntentSender authSender = recoverableSender;
          boolean secErr = sawSecurityError;
          main.post(
              () -> {
                deletingSilently = false;
                if (isDestroyed()) return;
                if (!succeeded.isEmpty()) {
                  if (action == BATCH_DELETE) {
                    clearMetadataForDeleted(succeeded);
                  } else {
                    images.evict(succeeded, false);
                  }
                  removeFromCurrentPage(succeeded);
                  pendingFileActionDoneCount += succeeded.size();
                  if (action == MOVE_TO_TRASH) pendingFileActionUndo.addAll(succeeded);
                }
                if (!failed.isEmpty()) {
                  pendingFileActionFailedCount += failed.size();
                  if (secErr) pendingFileActionSecurityError = true;
                  if (action == BATCH_DELETE) {
                    var snoozeKeys = new ArrayList<String>(failed.size());
                    for (Uri uri : failed) snoozeKeys.add(uri.toString());
                    retention.snooze(snoozeKeys, System.currentTimeMillis());
                    refreshTrashSummary();
                    settings.refreshTrashSummary();
                    if (inTrash()) pages.get(Destination.TRASH).render();
                  }
                }
                if (authUri != null && authSender != null) {
                  pendingFileActionUri = authUri;
                  pendingFileActions.clear();
                  pendingFileActions.addAll(remaining);
                  try {
                    startIntentSenderForResult(authSender, AUTHORIZE_FILE_ACTION, null, 0, 0, 0);
                  } catch (RuntimeException | IntentSender.SendIntentException e) {
                    pendingFileActionUri = null;
                    pendingFileActionFailedCount++;
                    pendingFileActionSecurityError = true;
                    if (action == BATCH_DELETE) {
                      retention.snooze(List.of(authUri.toString()), System.currentTimeMillis());
                      refreshTrashSummary();
                      settings.refreshTrashSummary();
                      if (inTrash()) pages.get(Destination.TRASH).render();
                    }
                    runFileTrashQueue(true);
                  }
                  return;
                }
                finishFileTrashActions();
              });
        });
  }

  private void finishFileTrashActions() {
    int action = pendingFileActionCode;
    int doneCount = pendingFileActionDoneCount;
    int failedCount = pendingFileActionFailedCount;
    boolean securityError = pendingFileActionSecurityError;
    var undoTargets = List.copyOf(pendingFileActionUndo);
    var directFollowUp = List.copyOf(pendingFileActionDirectDeletes);
    clearPendingFileActions();
    if (action == MOVE_TO_TRASH && !directFollowUp.isEmpty()) {
      remainingDeletes.addAll(directFollowUp);
      nextDelete();
    }
    showTrashResultFeedback(action, doneCount, failedCount, securityError, undoTargets);
  }

  private void showTrashResultFeedback(
      int action, int doneCount, int failedCount, boolean securityError, List<Uri> undoTargets) {
    if (doneCount > 0 && failedCount == 0) {
      if (action == BATCH_DELETE) {
        snackbar(doneCount == 1 ? "File deleted" : doneCount + " files deleted", null, null);
      } else if (action == MOVE_TO_TRASH) {
        String label =
            doneCount == 1 ? "Moved to Trash" : "Moved " + doneCount + " items to Trash";
        if (!undoTargets.isEmpty()) {
          snackbar(
              label,
              "Undo",
              () -> trashRequest(undoTargets, undoTargets, doneCount, RESTORE_TRASH));
        } else {
          snackbar(label, null, null);
        }
      } else {
        String label =
            doneCount == 1
                ? "Restored from Trash"
                : "Restored " + doneCount + " items from Trash";
        snackbar(label, null, null);
      }
    } else if (doneCount > 0) {
      String message =
          switch (action) {
            case MOVE_TO_TRASH ->
                doneCount
                    + " moved to Trash; "
                    + failedCount
                    + (failedCount == 1 ? " file couldn’t be moved." : " files couldn’t be moved.");
            case RESTORE_TRASH ->
                doneCount
                    + " restored; "
                    + failedCount
                    + (failedCount == 1
                        ? " file couldn’t be restored."
                        : " files couldn’t be restored.");
            default ->
                doneCount
                    + " deleted; "
                    + failedCount
                    + (failedCount == 1
                        ? " file couldn’t be deleted."
                        : " files couldn’t be deleted.");
          };
      if (action == MOVE_TO_TRASH && !undoTargets.isEmpty()) {
        snackbar(
            message,
            "Undo",
            () -> trashRequest(undoTargets, undoTargets, doneCount, RESTORE_TRASH));
      } else {
        snackbar(message, null, null);
      }
    } else if (failedCount > 0) {
      String hint =
          securityError && Build.VERSION.SDK_INT >= 31 && !canManageMediaSilently()
              ? " Allow Media management in Settings to modify these files."
              : "";
      String base =
          switch (action) {
            case MOVE_TO_TRASH ->
                failedCount == 1
                    ? "Couldn’t move file to Trash."
                    : "Couldn’t move " + failedCount + " files to Trash.";
            case RESTORE_TRASH ->
                failedCount == 1
                    ? "Couldn’t restore file from Trash."
                    : "Couldn’t restore " + failedCount + " files from Trash.";
            default ->
                failedCount == 1
                    ? "Couldn’t delete file."
                    : "Couldn’t delete " + failedCount + " files.";
          };
      snackbar(base + hint, null, null);
    }
  }

  private void launchSystemTrashRequest(List<Uri> uris, List<Uri> affected, int count, int action) {
    if (Build.VERSION.SDK_INT < 30 || uris.isEmpty() || !pendingBatch.isEmpty()) return;
    try {
      var resolver = getContentResolver();
      var request =
          action == BATCH_DELETE
              ? MediaStore.createDeleteRequest(resolver, uris)
              : MediaStore.createTrashRequest(resolver, uris, action == MOVE_TO_TRASH);
      pendingBatch.addAll(affected);
      pendingTrashTargets.clear();
      if (action == MOVE_TO_TRASH) pendingTrashTargets.addAll(uris);
      pendingActionCount = count;
      startIntentSenderForResult(request.getIntentSender(), action, null, 0, 0, 0);
    } catch (RuntimeException | IntentSender.SendIntentException e) {
      int priorDone = pendingFileActionDoneCount;
      int priorFailed = pendingFileActionFailedCount;
      boolean priorSecurityError = pendingFileActionSecurityError;
      var priorUndo = List.copyOf(pendingFileActionUndo);
      int skippedFiles = pendingFileActions.size();
      pendingBatch.clear();
      pendingTrashTargets.clear();
      pendingDirectDeletes.clear();
      clearPendingFileActions();
      pendingActionCount = 0;
      if (priorDone > 0) {
        showTrashResultFeedback(
            action,
            priorDone,
            priorFailed + uris.size() + skippedFiles,
            priorSecurityError,
            action == MOVE_TO_TRASH ? priorUndo : List.of());
      } else {
        toast(
            switch (action) {
              case MOVE_TO_TRASH -> "Android couldn’t move the files to Trash.";
              case RESTORE_TRASH -> "Android couldn’t restore the files.";
              default -> "Android couldn’t delete the files.";
            });
      }
    }
  }

  void restore(Library.Item item) {
    var list = List.of(item.uri());
    trashRequest(list, list, 1, RESTORE_TRASH);
  }

  void delete(Library.Stack stack, Library.Item item) {
    if (stack.members().size() > 1 && !inTrash()) {
      chooseBurstFrames(stack.members(), Set.of(item.uri()));
    } else if (!inTrash() && stack.motion() != null) {
      removeItems(stack.allItems());
    } else {
      removeItems(List.of(item));
    }
  }

  private void nextDelete() {
    var uri = remainingDeletes.pollFirst();
    if (uri != null) deleteDirect(uri, true);
  }

  private void launchDeleteAuthorization(Uri uri, IntentSender sender) {
    pendingDelete = uri;
    try {
      startIntentSenderForResult(sender, AUTHORIZE_DELETE, null, 0, 0, 0);
    } catch (IntentSender.SendIntentException e) {
      pendingDelete = null;
      remainingDeletes.clear();
      toast("The delete request could not be opened.");
    }
  }

  private static List<Library.Stack> filterStacks(List<Library.Stack> source, Set<Uri> removed) {
    if (source.isEmpty()) return source;
    List<Library.Stack> updated = null;
    for (int i = 0; i < source.size(); i++) {
      var stack = source.get(i);
      boolean anyRemoved = false;
      for (var item : stack.allItems()) {
        if (removed.contains(item.uri())) {
          anyRemoved = true;
          break;
        }
      }
      if (!anyRemoved) {
        if (updated != null) updated.add(stack);
        continue;
      }
      if (updated == null) {
        updated = new ArrayList<>(source.size());
        for (int j = 0; j < i; j++) updated.add(source.get(j));
      }
      var remainingMembers = new ArrayList<Library.Item>(stack.members().size());
      for (var member : stack.members()) {
        if (!removed.contains(member.uri())) remainingMembers.add(member);
      }
      if (!remainingMembers.isEmpty()) {
        Library.Item motion =
            stack.motion() != null && !removed.contains(stack.motion().uri())
                ? stack.motion()
                : null;
        updated.add(new Library.Stack(remainingMembers, motion));
      }
    }
    return updated != null ? updated : source;
  }

  private Library.Stack findReplacementStack(Library.Stack current, Set<Uri> removed) {
    if (current == null) return null;
    Set<Uri> remainingUris = null;
    for (var member : current.members()) {
      if (!removed.contains(member.uri())) {
        if (remainingUris == null) remainingUris = new HashSet<>();
        remainingUris.add(member.uri());
      }
    }
    if (remainingUris == null) return null;
    for (var stack : activePage().visible) {
      for (var member : stack.members()) {
        if (remainingUris.contains(member.uri())) return stack;
      }
    }
    return null;
  }

  private void removeFromCurrentPage(List<Uri> uris) {
    libraryDirty = true;
    Set<Uri> removed = new HashSet<>(uris);
    selection
        .values()
        .removeIf(
            item -> {
              if (removed.contains(item.uri())) return true;
              Library.Stack stack = visibleStack(item);
              if (stack == null) return false;
              for (var frame : stack.allItems()) if (removed.contains(frame.uri())) return true;
              return false;
            });
    if (restoreUri != null && removed.contains(Uri.parse(restoreUri))) restoreUri = null;
    stacks = filterStacks(stacks, removed);
    trashed = filterStacks(trashed, removed);
    refreshTrashSummary();
    var active = activePage();
    for (var page : pages.values()) page.dirty = true;
    albumFolder.dirty = true;
    active.render();
    updateCount(active);
    updateTrashActions();
    settings.refreshTrashSummary();
    updateSelectionBar();
    attachScrollHandle(active.timeline);
    if (active.timeline != null) active.timeline.updateSelection();
    if (viewer != null) {
      Viewer opened = viewer;
      Library.Stack replacement = findReplacementStack(opened.currentStack(), removed);
      opened.onItemsRemoved(
          removed,
          replacement,
          () -> {
            if (viewer == opened) closeViewer();
          });
    }
    lastSelfReloadMs = SystemClock.uptimeMillis();
    reload();
  }

  private void deleteDirect(Uri uri, boolean canRequest) {
    if (ioExecutor.isShutdown()) return;
    ioExecutor.execute(
        () -> {
          try {
            boolean removed =
                DocumentsContract.isDocumentUri(this, uri)
                    ? DocumentsContract.deleteDocument(getContentResolver(), uri)
                    : getContentResolver().delete(uri, null, null) > 0;
            main.post(
                () -> {
                  if (!isDestroyed()) {
                    if (removed) deleted(List.of(uri), 1);
                    else toast("The file was not deleted.");
                    nextDelete();
                  }
                });
          } catch (RecoverableSecurityException e) {
            main.post(
                () -> {
                  if (isDestroyed()) return;
                  if (canRequest)
                    launchDeleteAuthorization(
                        uri, e.getUserAction().getActionIntent().getIntentSender());
                  else {
                    remainingDeletes.clear();
                    toast("Delete access was not granted.");
                  }
                });
          } catch (SecurityException e) {
            main.post(
                () -> {
                  remainingDeletes.clear();
                  toast(
                      "Read-only access. Reopen the file or add its folder with write access to"
                          + " delete it.");
                });
          } catch (Exception e) {
            main.post(
                () -> {
                  remainingDeletes.clear();
                  toast("Couldn’t delete the file.");
                });
          }
        });
  }

  private void clearMetadataForDeleted(List<Uri> uris) {
    images.evict(uris, true);
    var prefs = getSharedPreferences("library", 0);
    var imports = new HashSet<>(prefs.getStringSet("imports", Set.of()));
    for (Uri uri : uris) {
      imports.remove(uri.toString());
      favorites.remove(uri.toString());
    }
    prefs
        .edit()
        .putStringSet("imports", imports)
        .putStringSet("favorites", new HashSet<>(favorites))
        .apply();
  }

  private void deleted(List<Uri> uris, int count) {
    clearMetadataForDeleted(uris);
    removeFromCurrentPage(uris);
    int n = count > 0 ? count : uris.size();
    snackbar(n == 1 ? "File deleted" : n + " files deleted", null, null);
  }

  private void snackbar(String message, String actionLabel, Runnable action) {
    if (isDestroyed() || root == null) return;
    if (activeSnackbar != null) activeSnackbar.dismiss();
    var bar =
        Snackbar.make(root, message, action != null ? Snackbar.LENGTH_LONG : Snackbar.LENGTH_SHORT);
    if (tab.isHome() && nav != null && nav.isShown()) {
      bar.setAnchorView(nav);
    } else if (safeArea.bottom > 0 || safeArea.left > 0 || safeArea.right > 0) {
      View snackView = bar.getView();
      if (snackView.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
        mlp.bottomMargin += safeArea.bottom;
        mlp.leftMargin += safeArea.left;
        mlp.rightMargin += safeArea.right;
        snackView.setLayoutParams(mlp);
      }
    }
    if (action != null && actionLabel != null) bar.setAction(actionLabel, v -> action.run());
    activeSnackbar = bar;
    bar.show();
  }

  void toast(String s) {
    if (!isDestroyed()) Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
  }

  void open(Library.Stack s) {
    showViewer(s, 0);
  }

  void openFromTile(Library.Stack s, ImageView tile) {
    showViewer(s, 0, tile);
  }

  private void showViewer(Library.Stack s, int index) {
    showViewer(s, index, null);
  }

  private void showViewer(Library.Stack s, int index, ImageView tile) {
    showViewer(s, index, tile, -1L, null);
  }

  private void showViewer(
      Library.Stack s, int index, ImageView tile, long seekMs, Boolean playWhenReady) {
    if (viewer != null) closeViewer();
    android.graphics.RectF catchBounds = null;
    float catchCorner = 0f;
    float catchBackdrop = 0f;
    if (tile != null) {
      Uri targetUri = s.members().get(index).uri();
      for (int i = closingViewers.size() - 1; i >= 0; i--) {
        Viewer exiting = closingViewers.get(i);
        if (exiting.transitionTile() == tile) {
          TileTransition active = exiting.activeTransition();
          boolean sameTileItem =
              active != null
                  ? active.isTileBound()
                  : exiting.item().uri().equals(targetUri);
          if (!sameTileItem) continue;
          if (active != null) {
            android.graphics.RectF current = new android.graphics.RectF();
            if (active.currentVisualBounds(current)) {
              catchBounds = current;
              catchCorner = active.currentVisualCorner();
              catchBackdrop = active.currentVisualBackdrop();
            }
          }
          finishClosingViewer(exiting, false);
        }
      }
    }
    search.finishEditing();
    library.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    viewer = new Viewer(this, s, index, tile != null);
    if (seekMs > 0L || playWhenReady != null) {
      viewer.restoreVideoState(
          seekMs, playWhenReady != null ? playWhenReady : settings.autoplayVideos());
    }
    viewer.insets(safeArea);
    viewer.view.setClickable(true);
    root.addView(viewer.view, -1, -1);
    viewer.show();
    if (tile == null) {
      viewerChrome(true);
    } else {
      Viewer opened = viewer;
      opened.openFrom(
          tile,
          catchBounds,
          catchCorner,
          catchBackdrop,
          () -> {
            if (viewer == opened) {
              opened.finishOpening();
              main.post(
                  () -> {
                    if (viewer == opened
                        && !opened.isOpening()
                        && !opened.isDismissing()
                        && closingViewers.isEmpty()) {
                      viewerChrome(true);
                    }
                  });
            }
          },
          () -> {
            if (viewer == opened) closeViewer();
            else if (closingViewers.contains(opened)) finishClosingViewer(opened, true);
          },
          () -> detachViewerToClosing(opened));
    }
  }

  Library.Stack neighbor(Library.Stack stack, int delta) {
    var page = activePage();
    Integer current = page.positions.get(stack.cover().uri());
    if (current == null) return null;
    int next = current + delta;
    return next >= 0 && next < page.visible.size() ? page.visible.get(next) : null;
  }

  void returnToLibrary() {
    returnToLibrary(0f, 0f);
  }

  void returnToLibrary(float velocityX, float velocityY) {
    if (viewer == null) return;
    Viewer exiting = viewer;
    float pagingVx = exiting.prepareExitFromPaging();
    float exitVx = velocityX != 0f ? velocityX : pagingVx;
    detachViewerToClosing(exiting);
    Timeline timeline = activePage().timeline;
    Library.Item coverTarget =
        exiting.currentStack() != null ? exiting.currentStack().cover() : exiting.item();
    exiting.closeTo(
        timeline == null ? null : timeline.visibleTile(coverTarget),
        exitVx,
        velocityY,
        () -> finishClosingViewer(exiting, true));
  }

  private void detachViewerToClosing(Viewer target) {
    if (viewer != target) return;
    viewer = null;
    closingViewers.add(target);
    target.beginPassThrough();
    library.setVisibility(View.VISIBLE);
    library.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    if (refreshFavorites && tab == Destination.FAVORITES) {
      flushPendingFavoritesRefresh();
    }
    // Defer WM color-mode/system-bar IPCs off Frame 0 of ACTION_UP so SwipeStage -> TileTransition
    // runs without relayout stalls; non-Favorites refreshes flush in finishClosingViewer().
    main.post(
        () -> {
          if (isDestroyed() || viewer != null) return;
          applyLibraryWindowHdr();
          bars(false);
        });
  }

  private void finishClosingViewer(Viewer old, boolean restoreTile) {
    closingViewers.remove(old);
    boolean noActiveViewer = viewer == null;
    old.close(noActiveViewer, restoreTile);
    root.removeView(old.view);
    if (noActiveViewer) {
      applyLibraryWindowHdr();
      library.setVisibility(View.VISIBLE);
      library.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
      bars(false);
      flushPendingFavoritesRefresh();
    }
  }

  void closeViewer() {
    if (viewer == null) return;
    Viewer old = viewer;
    viewer = null;
    old.close();
    root.removeView(old.view);
    applyLibraryWindowHdr();
    library.setVisibility(View.VISIBLE);
    library.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    bars(false);
    flushPendingFavoritesRefresh();
  }

  private void flushPendingFavoritesRefresh() {
    if (!refreshFavorites) return;
    refreshFavorites = false;
    var page = pages.get(Destination.FAVORITES);
    page.render();
    if (tab == Destination.FAVORITES) updateCount(page);
    for (var p : pages.values()) {
      if (p.timeline != null) p.timeline.updateFavorites();
    }
    if (albumFolder != null && albumFolder.timeline != null) {
      albumFolder.timeline.updateFavorites();
    }
  }

  void openPhotoEditor(Library.Item item, android.graphics.Bitmap preview) {
    if (item == null
        || item.video()
        || preview == null
        || preview.isRecycled()
        || photoEditor != null
        || videoEditor != null) {
      return;
    }
    if (viewer != null) viewer.setDialogPaused(true);
    PhotoEditor[] holder = new PhotoEditor[1];
    holder[0] =
        new PhotoEditor(
            this,
            item,
            preview,
            () -> closePhotoEditor(holder[0]),
            savedUri -> {
              closePhotoEditor(holder[0]);
              libraryDirty = true;
              reload();
              snackbar(
                  getString(R.string.editor_saved_copy),
                  getString(R.string.editor_open_copy),
                  () -> openExternal(savedUri));
            });
    photoEditor = holder[0];
    photoEditor.insets(safeArea);
    root.addView(photoEditor.view, -1, -1);
    bars(false);
  }

  private void closePhotoEditor(PhotoEditor editor) {
    if (photoEditor != editor) return;
    photoEditor = null;
    root.removeView(editor.view);
    if (viewer != null) {
      viewer.setDialogPaused(false);
      viewerChrome(true);
    } else {
      bars(false);
    }
  }

  void openVideoEditor(Library.Item item) {
    if (item == null || !item.video() || photoEditor != null || videoEditor != null) return;
    if (viewer != null) viewer.setDialogPaused(true);
    VideoEditor[] holder = new VideoEditor[1];
    holder[0] =
        new VideoEditor(
            this,
            item,
            savedUri -> {
              closeVideoEditor(holder[0]);
              libraryDirty = true;
              reload();
              snackbar(
                  getString(R.string.editor_saved_copy),
                  getString(R.string.editor_open_copy),
                  () -> openExternal(savedUri));
            },
            () -> closeVideoEditor(holder[0]));
    videoEditor = holder[0];
    videoEditor.insets(safeArea);
    root.addView(videoEditor.view, -1, -1);
    bars(false);
  }

  private void closeVideoEditor(VideoEditor editor) {
    if (videoEditor != editor) return;
    videoEditor = null;
    root.removeView(editor.view);
    if (viewer != null) {
      viewer.setDialogPaused(false);
      viewerChrome(true);
    } else {
      bars(false);
    }
  }

  private void back() {
    if (videoEditor != null) videoEditor.handleBack();
    else if (photoEditor != null) photoEditor.requestClose();
    else if (viewer != null) returnToLibrary();
    else if (selecting()) clearSelection();
    else if (tab == Destination.SETTINGS && settings.handleBack()) return;
    else if (!tab.isHome()) selectTab(homeTab);
    else if (tab == Destination.ALBUMS && folder != null) {
      folder = null;
      updateHeader();
      animateAlbum(false);
    } else if (!query.isEmpty()) {
      search.clear();
      applySearch();
    } else if (tab != Destination.PHOTOS) nav.setSelectedItemId(R.id.photos);
    else finish();
  }

  private boolean hasMediaStoreChanged() {
    if (Build.VERSION.SDK_INT < 30) return !loaded;
    long currentGen = Library.mediaStoreGeneration(this);
    return currentGen < 0L || currentGen != lastMediaStoreGen;
  }

  @Override
  protected void onStart() {
    super.onStart();
    if (!displayListenerRegistered) {
      DisplayManager dm = getSystemService(DisplayManager.class);
      if (dm != null) {
        dm.registerDisplayListener(displayListener, main);
        displayListenerRegistered = true;
      }
    }
    if (!observerRegistered) {
      getContentResolver()
          .registerContentObserver(MediaStore.Files.getContentUri("external"), true, observer);
      observerRegistered = true;
    }
  }

  @Override
  protected void onStop() {
    motionRefreshLock.detach();
    if (displayListenerRegistered) {
      DisplayManager dm = getSystemService(DisplayManager.class);
      if (dm != null) dm.unregisterDisplayListener(displayListener);
      displayListenerRegistered = false;
    }
    if (observerRegistered) {
      getContentResolver().unregisterContentObserver(observer);
      observerRegistered = false;
    }
    if (Build.VERSION.SDK_INT < 30) libraryDirty = true;
    if (!isChangingConfigurations()) {
      boolean finishing = isFinishing();
      if (viewer != null) viewer.trimForBackground();
      if (images != null) {
        if (finishing) images.evictAllMemory();
        else images.trimForBackground();
      }
      if (!ioExecutor.isShutdown()) {
        ioExecutor.execute(
            () -> {
              if (finishing) System.gc();
              Native.tryPurgeMemory();
            });
      }
    }
    super.onStop();
  }

  @Override
  protected void onResume() {
    super.onResume();
    DisplayRefresh.applyWindow(this);
    boolean nowManage = canManageMediaSilently();
    if (nowManage != lastManageMedia) {
      lastManageMedia = nowManage;
      libraryDirty = true;
    }
    if (settings != null) {
      settings.refreshTrashSummary();
      if (tab == Destination.SETTINGS) settings.refreshStorageSummary();
    }
    if (!loaded || libraryDirty || hasMediaStoreChanged()) reload();
    if (videoEditor != null) videoEditor.resume();
    else if (viewer != null) viewer.resume();
  }

  @Override
  protected void onPause() {
    motionRefreshLock.clearImmediately();
    if (videoEditor != null) videoEditor.pause();
    if (viewer != null) viewer.pause();
    super.onPause();
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    var selectedUris = new ArrayList<String>();
    for (Uri uri : selection.keySet()) selectedUris.add(uri.toString());
    out.putStringArrayList("selection", selectedUris);
    out.putParcelableArrayList("batch", pendingBatch);
    out.putParcelableArrayList("trashTargets", pendingTrashTargets);
    out.putParcelableArrayList("directDeletes", pendingDirectDeletes);
    out.putParcelableArrayList("fileActions", pendingFileActions);
    out.putParcelableArrayList("fileActionUndo", pendingFileActionUndo);
    out.putParcelableArrayList("fileActionDirectDeletes", pendingFileActionDirectDeletes);
    if (pendingFileActionUri != null) {
      out.putString("fileActionUri", pendingFileActionUri.toString());
    }
    out.putInt("actionCount", pendingActionCount);
    out.putInt("fileActionCode", pendingFileActionCode);
    out.putInt("fileActionDoneCount", pendingFileActionDoneCount);
    out.putInt("fileActionFailedCount", pendingFileActionFailedCount);
    out.putBoolean("fileActionSecurityError", pendingFileActionSecurityError);
    out.putBoolean("launchReminderShown", launchReminderShown);
    out.putParcelableArrayList("deleteQueue", new ArrayList<>(remainingDeletes));
    out.putInt("tab", tab.id);
    out.putInt("homeTab", homeTab.id);
    if (settings != null && tab == Destination.SETTINGS) {
      out.putString("settingsCategory", settings.currentCategory().name());
    }
    out.putInt("filter", filter);
    out.putString("search", query);
    out.putString("folder", folder);
    Timeline activeTimeline = activePage() != null ? activePage().timeline : null;
    if (activeTimeline != null
        && activeTimeline.view.getLayoutManager()
            instanceof androidx.recyclerview.widget.LinearLayoutManager lm) {
      int pos = lm.findFirstVisibleItemPosition();
      if (pos >= 0) {
        View first = lm.findViewByPosition(pos);
        out.putInt("scrollPos", pos);
        out.putInt(
            "scrollOffset", first != null ? first.getTop() - activeTimeline.view.getPaddingTop() : 0);
      }
    }
    if (viewer != null) {
      out.putString("viewer", viewer.item().uri().toString());
      long pos = viewer.videoPositionMs();
      if (pos >= 0L) {
        out.putLong("viewerVideoPos", pos);
        out.putBoolean("viewerVideoPlaying", viewer.videoPlaying());
      }
    }
    out.putString("export", pendingExport);
    if (pendingDelete != null) out.putString("delete", pendingDelete.toString());
  }

  @Override
  protected void onDestroy() {
    if (displayListenerRegistered) {
      DisplayManager dm = getSystemService(DisplayManager.class);
      if (dm != null) dm.unregisterDisplayListener(displayListener);
      displayListenerRegistered = false;
    }
    if (observerRegistered) {
      getContentResolver().unregisterContentObserver(observer);
      observerRegistered = false;
    }
    main.removeCallbacksAndMessages(null);
    if (viewer != null) viewer.close();
    if (photoEditor != null) {
      photoEditor.forceClose();
      root.removeView(photoEditor.view);
      photoEditor = null;
    }
    if (videoEditor != null) {
      videoEditor.close();
      root.removeView(videoEditor.view);
      videoEditor = null;
    }
    for (int i = closingViewers.size() - 1; i >= 0; i--) {
      closingViewers.get(i).close(false, true);
    }
    closingViewers.clear();
    cancelStandaloneMotion();
    cancelAlbumMotion();
    if (selectionBar != null) {
      selectionBar.animate().cancel();
      setSelectionBarHardwareLayer(false);
    }
    if (libraryBar != null) libraryBar.animate().cancel();
    if (standaloneBar != null) standaloneBar.animate().cancel();
    if (title != null) title.animate().cancel();
    if (libraryBack != null) libraryBack.animate().cancel();
    if (scrollBubble != null) scrollBubble.animate().cancel();
    if (trashScrollBubble != null) trashScrollBubble.animate().cancel();
    if (pager != null) pager.animate().cancel();
    for (var destination : List.of(Destination.SETTINGS, Destination.TRASH)) {
      LibraryPage page = pages.get(destination);
      if (page != null) page.view.animate().cancel();
    }
    if (autoDeleteDialog != null) {
      autoDeleteDialog.setOnDismissListener(null);
      autoDeleteDialog.dismiss();
      autoDeleteDialog = null;
      autoDeleteShowing = false;
    }
    if (activeSnackbar != null) {
      activeSnackbar.dismiss();
      activeSnackbar = null;
    }
    for (var page : pages.values()) {
      if (page.timeline != null) page.timeline.clearAnimations();
    }
    if (albumFolder != null && albumFolder.timeline != null) {
      albumFolder.timeline.clearAnimations();
    }
    if (settings != null) settings.close();
    indexer.shutdownNow();
    ioExecutor.shutdownNow();
    viewerWorker.shutdownNow();
    viewerPreloader.shutdownNow();
    viewerDetail.shutdownNow();
    viewerWarm.shutdownNow();
    viewerMeta.shutdownNow();
    images.close();
    motionRefreshLock.destroy();
    System.gc();
    Native.tryPurgeMemory();
    super.onDestroy();
  }
}
