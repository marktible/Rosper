package dev.rosper.gallery;

import android.Manifest;
import android.app.RecoverableSecurityException;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.format.Formatter;
import android.view.*;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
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
      RESTORE_TRASH = 49;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService indexer = Executors.newSingleThreadExecutor();
  private final Runnable refresh = this::reload;
  private final ContentObserver observer =
      new ContentObserver(main) {
        @Override
        public void onChange(boolean self) {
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
  private boolean loaded;
  Images images;
  GallerySettings settings;
  private ScrollHandle scrollHandle;
  private View openButton, optionsButton;
  private final LinkedHashMap<Uri, Library.Item> selection = new LinkedHashMap<>();
  private Set<String> restoreSelection = new HashSet<>();
  private LinearLayout libraryBar, selectionBar;
  private TextView selectionCount, selectionSelectAll;
  private View selectionFavorite, selectionShare, selectionRestore;
  private ImageButton selectionDelete, trashRestoreAll, trashDeleteAll;
  private AppBarLayout header;
  private final ArrayList<Uri> pendingBatch = new ArrayList<>();
  private final ArrayList<Uri> pendingTrashTargets = new ArrayList<>();
  private final ArrayList<Uri> pendingDirectDeletes = new ArrayList<>();
  private int pendingActionCount;
  private final ArrayDeque<Uri> remainingDeletes = new ArrayDeque<>();
  private boolean resolvingTrash, autoDeleteShowing;
  private final Set<String> autoDeleteDeferred = new HashSet<>();
  private final Map<String, Long> trashSeenCache = new HashMap<>();
  private String lastLoadedTrashSeenRaw;
  private SharedPreferences trashPrefs;
  private Snackbar activeSnackbar;
  private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;
  private static final String TRASH_PREFS = "trash", TRASH_SEEN = "seen";
  private static final Interpolator ALBUM_INTERPOLATOR = new PathInterpolator(.22f, 0f, .20f, 1f);
  private final EnumMap<Destination, LibraryPage> pages = new EnumMap<>(Destination.class);
  private float density;
  private int headerOffset, albumIndexShift, albumFolderShift;
  private RecyclerView.RecycledViewPool tilePool;
  private ViewPager2 pager;
  private List<Destination> homeTabs = List.of();
  private boolean syncingTabs;
  private FrameLayout root;
  private LinearLayout library;
  private Insets safeArea = Insets.NONE;
  private TextView title, count;
  private LibrarySearch search;
  private ImageButton libraryBack;
  private BottomNavigationView nav;
  private Viewer viewer;
  private boolean refreshFavorites;
  private LibraryPage albumFolder;
  private android.animation.ValueAnimator albumMotion;
  private OneShotPreDrawListener albumPreDraw;
  private boolean albumLayerActive, selectionBarLayerActive;
  private float albumProgress;
  private List<Library.Stack> stacks = List.of();
  private List<Library.Stack> trashed = List.of();
  private Set<String> favorites;
  private String pendingExport;
  private Uri pendingDelete;

  int color(int id) {
    return getColor(id);
  }

  int dp(float n) {
    return Math.round(n * density);
  }

  @Override
  public void onCreate(Bundle state) {
    density = getResources().getDisplayMetrics().density;
    settings = new GallerySettings(this);
    getDelegate().setLocalNightMode(settings.nightMode());
    super.onCreate(state);
    if (state != null) {
      var savedSelection = state.getStringArrayList("selection");
      if (savedSelection != null) restoreSelection.addAll(savedSelection);
      var batch = state.<Uri>getParcelableArrayList("batch");
      if (batch != null) pendingBatch.addAll(batch);
      var targets = state.<Uri>getParcelableArrayList("trashTargets");
      if (targets != null) pendingTrashTargets.addAll(targets);
      var direct = state.<Uri>getParcelableArrayList("directDeletes");
      if (direct != null) pendingDirectDeletes.addAll(direct);
      pendingActionCount = state.getInt("actionCount", 0);
      var deferred = state.getStringArrayList("autoDeleteDeferred");
      if (deferred != null) autoDeleteDeferred.addAll(deferred);
      var queue = state.<Uri>getParcelableArrayList("deleteQueue");
      if (queue != null) remainingDeletes.addAll(queue);
      tab = Destination.fromId(state.getInt("tab", R.id.photos));
      homeTab = tab.isHome() ? tab : Destination.fromId(state.getInt("homeTab", R.id.photos));
      filter = state.getInt("filter");
      query = state.getString("search", "");
      appliedQuery = normalizeQuery(query);
      folder = state.getString("folder");
      restoreUri = state.getString("viewer");
      pendingExport = state.getString("export");
      if (state.getString("delete") != null) pendingDelete = Uri.parse(state.getString("delete"));
    }
    trashPrefs = getSharedPreferences(TRASH_PREFS, 0);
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
          int bottom =
              Math.max(safeArea.bottom, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom);
          library.setPadding(safeArea.left, safeArea.top, safeArea.right, bottom);
          if (viewer != null) viewer.insets(safeArea);
          return WindowInsetsCompat.CONSUMED;
        });
    getOnBackPressedDispatcher()
        .addCallback(
            this,
            new androidx.activity.OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
                back();
              }
            });
    buildLibrary();
    setContentView(root);
    getWindow().setBackgroundDrawable(null);
    bars(false);
    getContentResolver()
        .registerContentObserver(MediaStore.Files.getContentUri("external"), true, observer);
    if (state == null
        && Intent.ACTION_VIEW.equals(getIntent().getAction())
        && getIntent().getData() != null) openExternal(getIntent().getData());
  }

  private void bars(boolean immersive) {
    boolean light =
        (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            != android.content.res.Configuration.UI_MODE_NIGHT_YES;
    WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(getWindow(), root);
    controller.setAppearanceLightStatusBars(light);
    controller.setAppearanceLightNavigationBars(light);
    controller.setSystemBarsBehavior(
        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    if (immersive) controller.hide(WindowInsetsCompat.Type.systemBars());
    else controller.show(WindowInsetsCompat.Type.systemBars());
  }

  void viewerChrome(boolean shown) {
    if (viewer != null) bars(!shown);
  }

  void showLibraryBehindViewer(boolean show) {
    if (viewer != null) library.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
  }

  private void buildLibrary() {
    tilePool = new RecyclerView.RecycledViewPool();
    tilePool.setMaxRecycledViews(0, 12);
    tilePool.setMaxRecycledViews(1, 40);
    albumIndexShift = dp(16);
    albumFolderShift = dp(28);
    library = Ui.column(this);
    library.setFocusableInTouchMode(true);
    root.addView(library, -1, -1);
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
              var uris = List.copyOf(selection.keySet());
              trashRequest(uris, uris, uris.size(), RESTORE_TRASH);
            });
    selectionBar.addView(selectionRestore, dp(48), dp(48));
    selectionDelete =
        Ui.icon(this, R.drawable.ic_delete, "Delete", color(R.color.ink), this::deleteSelection);
    selectionBar.addView(selectionDelete, dp(48), dp(48));
    var coordinator = new androidx.coordinatorlayout.widget.CoordinatorLayout(this);
    library.addView(coordinator, new LinearLayout.LayoutParams(-1, 0, 1));
    header = new AppBarLayout(this);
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
    Ui.pad(libraryBar, 12, 0, 4, 0);
    headerColumn.addView(libraryBar, -1, dp(48));
    libraryBack =
        Ui.icon(this, R.drawable.ic_back, "Back to albums", color(R.color.ink), this::back);
    libraryBar.addView(libraryBack, dp(48), dp(48));
    title = Ui.label(this, "Photos", 22, color(R.color.ink));
    title.setSingleLine();
    title.setEllipsize(android.text.TextUtils.TruncateAt.END);
    libraryBar.addView(title, Ui.weight());
    count = Ui.label(this, "", 12, color(R.color.muted));
    Ui.pad(count, 4, 0, 6, 0);
    libraryBar.addView(count);
    trashRestoreAll =
        Ui.icon(
            this,
            R.drawable.ic_restore,
            "Restore all from Trash",
            color(R.color.ink),
            this::restoreAllFromTrash);
    libraryBar.addView(trashRestoreAll, dp(48), dp(48));
    trashDeleteAll =
        Ui.icon(
            this,
            R.drawable.ic_delete,
            "Delete all from Trash",
            color(R.color.ink),
            this::deleteAllFromTrash);
    libraryBar.addView(trashDeleteAll, dp(48), dp(48));
    openButton = Ui.icon(this, R.drawable.ic_add, "Open files", color(R.color.ink), this::pick);
    optionsButton =
        Ui.icon(this, R.drawable.ic_more, "Library options", color(R.color.ink), this::options);
    libraryBar.addView(openButton, dp(48), dp(48));
    libraryBar.addView(optionsButton, dp(48), dp(48));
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
              applySearch();
            });
    headerColumn.addView(search.view, -1, -2);
    pager = new ViewPager2(this);
    pager.setOffscreenPageLimit(1);
    ((RecyclerView) pager.getChildAt(0)).setItemAnimator(null);
    var scrollParams = new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(-1, -1);
    scrollParams.setBehavior(
        new com.google.android.material.appbar.AppBarLayout.ScrollingViewBehavior());
    coordinator.addView(pager, scrollParams);
    for (Destination destination : Destination.values())
      pages.put(destination, new LibraryPage(destination));
    for (Destination destination : List.of(Destination.SETTINGS, Destination.TRASH)) {
      var params = new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(-1, -1);
      params.setBehavior(
          new com.google.android.material.appbar.AppBarLayout.ScrollingViewBehavior());
      coordinator.addView(pages.get(destination).view, params);
    }
    albumFolder = new LibraryPage(Destination.ALBUMS, true);
    var albums = pages.get(Destination.ALBUMS);
    albumFolder.view.setBackgroundColor(color(R.color.surface));
    albums.view.addView(albumFolder.view, -1, -1);
    finishAlbum(folder != null);
    scrollHandle = new ScrollHandle(this, header, pager);
    var handleParams =
        new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(dp(48), -1);
    handleParams.gravity = Gravity.RIGHT;
    coordinator.addView(scrollHandle, handleParams);
    coordinator.addView(selectionBar, -1, dp(48));
    nav = new BottomNavigationView(this);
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
    library.addView(nav);
    updateHomeTabs();
    refreshLibrary();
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
      if (selecting()) {
        selection.clear();
        if (previous != null) previous.updateSelection();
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
    }
    if (pager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) updateHeader();
    if (tab == Destination.TRASH) main.post(this::maybeAutoDeleteTrash);
  }

  private void updateHeader() {
    headerTab = tab;
    var page = activePage();
    boolean home = tab.isHome();
    boolean inAlbum = tab == Destination.ALBUMS && folder != null;
    pager.setVisibility(home ? View.VISIBLE : View.INVISIBLE);
    nav.setVisibility(home ? View.VISIBLE : View.GONE);
    for (var destination : List.of(Destination.SETTINGS, Destination.TRASH))
      pages.get(destination).view.setVisibility(tab == destination ? View.VISIBLE : View.GONE);
    if (headerOffset != 0) header.setExpanded(true, false);
    scrollHandle.attach(page.timeline);
    openButton.setVisibility(home ? View.VISIBLE : View.GONE);
    optionsButton.setVisibility(home ? View.VISIBLE : View.GONE);
    updateTrashActions();
    libraryBack.setVisibility(!home || inAlbum ? View.VISIBLE : View.GONE);
    libraryBack.setContentDescription(inAlbum ? "Back to albums" : "Back to library");
    libraryBack.setTooltipText(inAlbum ? "Back to albums" : "Back to library");
    title.setText(inAlbum ? folder.replaceAll("/+$", "").replaceAll("^.*/", "") : tab.title);
    search.view.setVisibility(home ? View.VISIBLE : View.GONE);
    updateCount(page);
    updateSelectionBar();
    prefetchTiles(page.timeline);
  }

  void prefetchTiles(Timeline grid) {
    if (grid == null || grid != activePage().timeline || isDestroyed()) return;
    images.prefetchJxl(grid.upcomingJxl(), grid.tileEdge());
  }

  private void updateCount(LibraryPage page) {
    count.setVisibility(page.timeline == null ? View.GONE : View.VISIBLE);
    int total = page.total;
    count.setText(
        page.timeline == null
            ? ""
            : !loaded
                ? page.destination == Destination.TRASH ? "Reading Trash…" : "Reading library…"
                : total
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
    updateHeader();
    animateAlbum(true);
  }

  private void setAlbumHardwareLayer(boolean active) {
    if (albumLayerActive == active || albumFolder == null) return;
    albumLayerActive = active;
    albumFolder.view.setLayerType(active ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE, null);
  }

  private void cancelAlbumPreDraw() {
    if (albumPreDraw != null) {
      albumPreDraw.removeListener();
      albumPreDraw = null;
    }
  }

  private void animateAlbum(boolean entering) {
    cancelAlbumPreDraw();
    if (albumMotion != null) {
      albumMotion.removeAllListeners();
      albumMotion.cancel();
      albumMotion = null;
    }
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
    int duration = settings.duration(Math.round(260 * Math.abs(target - albumProgress)));
    if (duration == 0) {
      finishAlbum(entering);
      return;
    }
    setAlbumHardwareLayer(true);
    Runnable startMotion =
        () -> {
          albumMotion = android.animation.ValueAnimator.ofFloat(albumProgress, target);
          albumMotion.setDuration(duration);
          albumMotion.setInterpolator(ALBUM_INTERPOLATOR);
          albumMotion.addUpdateListener(frame -> setAlbumProgress((float) frame.getAnimatedValue()));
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
    cancelAlbumPreDraw();
    setAlbumHardwareLayer(false);
    setAlbumProgress(inside ? 1f : 0f);
    pages.get(Destination.ALBUMS).content.setVisibility(inside ? View.INVISIBLE : View.VISIBLE);
    albumFolder.view.setVisibility(inside ? View.VISIBLE : View.INVISIBLE);
    albumMotion = null;
  }

  private void setAlbumProgress(float progress) {
    albumProgress = progress;
    float direction = root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -1f : 1f;
    var index = pages.get(Destination.ALBUMS).content;
    index.setTranslationX(-direction * albumIndexShift * progress);
    albumFolder.view.setAlpha(progress);
    albumFolder.view.setTranslationX(direction * albumFolderShift * (1 - progress));
  }

  void refreshLibrary() {
    for (var page : pages.values()) page.render();
    if (folder != null) albumFolder.render();
    var active = activePage();
    updateCount(active);
    scrollHandle.attach(active.timeline);
    updateSelectionBar();
    updateTrashActions();
    settings.refreshTrashSummary();
    prefetchTiles(active.timeline);
  }

  void openTrash() {
    selectTab(Destination.TRASH);
  }

  String trashSummaryText() {
    if (trashed.isEmpty()) return "Empty";
    int n = trashed.size();
    String size = Formatter.formatShortFileSize(this, Library.totalSizeBytes(trashed));
    return n + (n == 1 ? " item · " : " items · ") + size;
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
    private boolean renderedTrashLoaded;
    private int renderedTrashColumns = -1, renderedTrashDays = -1;
    private String renderedTrashSeen;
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

    void render() {
      if (timeline == null) return;
      boolean albums = albums();
      if (destination == Destination.TRASH) {
        ensureTrashSeenLoaded();
        int cols = settings.columns(getResources().getConfiguration().screenWidthDp, false);
        int days = settings.trashDays();
        if (renderedTrash == trashed
            && renderedTrashLoaded == loaded
            && renderedTrashColumns == cols
            && renderedTrashDays == days
            && Objects.equals(renderedTrashSeen, lastLoadedTrashSeenRaw)) {
          return;
        }
        renderedTrash = trashed;
        renderedTrashLoaded = loaded;
        renderedTrashColumns = cols;
        renderedTrashDays = days;
        renderedTrashSeen = lastLoadedTrashSeenRaw;
      }
      List<Library.Stack> shown = new ArrayList<>();
      positions.clear();
      for (var stack : destination == Destination.TRASH ? trashed : stacks) {
        if (albumContents && !Objects.equals(folder, stack.cover().folder())) continue;
        if (destination == Destination.FAVORITES) {
          List<Library.Item> members = new ArrayList<>();
          for (var i : stack.members()) if (isFavorite(i)) members.add(i);
          if (members.isEmpty()) continue;
          stack = new Library.Stack(members, stack.motion());
        }
        if (destination.isHome() && !matches(stack)) continue;
        for (var member : stack.members()) positions.putIfAbsent(member.uri(), shown.size());
        shown.add(stack);
      }
      visible = shown;
      boolean isTrashPage = destination == Destination.TRASH;
      Timeline.TrashBanner banner = isTrashPage && !shown.isEmpty() ? buildTrashBanner(shown) : null;
      total = timeline.show(shown, albums, isTrashPage, banner);
      int emptyVis = total == 0 ? View.VISIBLE : View.GONE;
      if (empty.getVisibility() != emptyVis) empty.setVisibility(emptyVis);
      if (empty.getChildCount() > 0) empty.removeAllViews();
      if (total > 0) return;
      if (!loaded) {
        empty.addView(new ProgressBar(MainActivity.this));
        return;
      }
      fillEmpty(empty, destination);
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

  private boolean matches(Library.Stack stack) {
    var cover = stack.cover();
    boolean matchesType =
        switch (filter) {
          case 1 -> !cover.video();
          case 2 -> cover.video();
          case 3 -> stack.members().size() > 1;
          case 4 -> cover.jxl();
          default -> true;
        };
    if (!matchesType) return false;
    if (appliedQuery.isEmpty() || containsIgnoreCase(cover.folder(), appliedQuery)) return true;
    for (var member : stack.members()) {
      if (containsIgnoreCase(member.name(), appliedQuery)) return true;
    }
    return false;
  }

  private static boolean containsIgnoreCase(String text, String needleLower) {
    int needleLen = needleLower.length();
    if (needleLen == 0) return true;
    int limit = text.length() - needleLen;
    if (limit < 0) return false;
    char first = needleLower.charAt(0);
    for (int i = 0; i <= limit; i++) {
      char c = text.charAt(i);
      if (c == first || Character.toLowerCase(c) == first) {
        int j = 1;
        while (j < needleLen) {
          char tc = text.charAt(i + j);
          char nc = needleLower.charAt(j);
          if (tc != nc && Character.toLowerCase(tc) != nc) break;
          j++;
        }
        if (j == needleLen) return true;
      }
    }
    return false;
  }

  private void fillEmpty(LinearLayout empty, Destination destination) {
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
    String headingEmpty =
        trash
            ? "Trash is empty"
            : loadError != null
                ? "Library unavailable"
                : needAccess
                    ? "Your photo library"
                    : filtered
                        ? "No matching items"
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

  private void permissions() {
    String[] p =
        Build.VERSION.SDK_INT >= 34
            ? new String[] {
              Manifest.permission.READ_MEDIA_IMAGES,
              Manifest.permission.READ_MEDIA_VIDEO,
              Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            }
            : Build.VERSION.SDK_INT >= 33
                ? new String[] {
                  Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO
                }
                : new String[] {Manifest.permission.READ_EXTERNAL_STORAGE};
    requestPermissions(p, PERMISSION);
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
    super.onRequestPermissionsResult(code, perms, results);
    reload();
  }

  private void options() {
    var menu = new androidx.appcompat.widget.PopupMenu(this, optionsButton, Gravity.END);
    menu.getMenu().add(0, R.id.settings, 0, "Settings");
    menu.getMenu().add(0, R.id.trash, 1, "Trash");
    menu.getMenu().add(0, OPEN_FILES, 2, "Open files");
    menu.getMenu().add(0, OPEN_FOLDER, 3, "Add folder");
    menu.getMenu().add(0, PERMISSION, 4, "Manage photo access");
    menu.getMenu().add(0, Menu.NONE, 5, "Refresh library");
    menu.setOnMenuItemClickListener(
        item -> {
          int id = item.getItemId();
          if (id == R.id.settings || id == R.id.trash) selectTab(Destination.fromId(id));
          else if (id == OPEN_FILES) pick();
          else if (id == OPEN_FOLDER)
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), OPEN_FOLDER);
          else if (id == PERMISSION) permissions();
          else reload();
          return true;
        });
    menu.show();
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
      int itemCount = pendingActionCount > 0 ? pendingActionCount : batch.size();
      pendingBatch.clear();
      pendingTrashTargets.clear();
      pendingDirectDeletes.clear();
      pendingActionCount = 0;
      if (result == RESULT_OK && !batch.isEmpty()) {
        if (code == BATCH_DELETE) {
          deleted(batch, itemCount);
        } else {
          images.evict(batch, false);
          removeFromCurrentPage(batch);
          if (code == MOVE_TO_TRASH) {
            if (!directFollowUp.isEmpty()) {
              remainingDeletes.addAll(directFollowUp);
              nextDelete();
            }
            String label =
                itemCount == 1 ? "Moved to Trash" : "Moved " + itemCount + " items to Trash";
            if (!targets.isEmpty()) {
              snackbar(
                  label,
                  "Undo",
                  () -> trashRequest(targets, targets, itemCount, RESTORE_TRASH));
            } else {
              snackbar(label, null, null);
            }
          } else {
            String label =
                itemCount == 1
                    ? "Restored from Trash"
                    : "Restored " + itemCount + " items from Trash";
            snackbar(label, null, null);
          }
        }
      } else if (code == BATCH_DELETE) {
        for (Uri uri : batch) autoDeleteDeferred.add(uri.toString());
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
      indexer.execute(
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
      reload();
    }
  }

  private void reload() {
    if (isDestroyed()) return;
    int token = ++generation;
    indexer.execute(
        () -> {
          try {
            if (token != generation) return;
            List<Library.Stack> result = Library.load(this);
            List<Library.Stack> trash = Library.trashed(this);
            TrashSeenSync seenSync = syncTrashSeenBackground(trash);
            main.post(
                () -> {
                  if (isDestroyed() || token != generation) return;
                  loaded = true;
                  loadError = null;
                  stacks = result;
                  trashed = trash;
                  applyTrashSeenSync(seenSync);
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
                  if (inTrash()) maybeAutoDeleteTrash();
                  if (restoreUri != null) {
                    String saved = restoreUri;
                    restoreUri = null;
                    for (var stack : current)
                      for (var item : stack.members())
                        if (item.uri().toString().equals(saved)) {
                          showViewer(stack, stack.members().indexOf(item));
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
                    loadError = e.getMessage();
                    refreshLibrary();
                  }
                });
          }
        });
  }

  private void openExternal(Uri uri) {
    indexer.execute(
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
    if (viewer == null) pages.get(Destination.FAVORITES).render();
    else refreshFavorites = true;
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
    return !selection.isEmpty();
  }

  boolean selected(Library.Item item) {
    return selection.containsKey(item.uri());
  }

  void toggleSelection(Library.Item item) {
    if (selection.remove(item.uri()) == null) selection.put(item.uri(), item);
    updateSelectionBar();
    activePage().timeline.updateSelection();
  }

  private void setSelectionBarHardwareLayer(boolean active) {
    if (selectionBarLayerActive == active || selectionBar == null) return;
    selectionBarLayerActive = active;
    selectionBar.setLayerType(active ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE, null);
  }

  private void updateSelectionBar() {
    boolean selecting = selecting();
    boolean wasVisible = selectionBar.getVisibility() == View.VISIBLE;
    boolean wasActive = wasVisible && selectionBar.isClickable();
    boolean entering = selecting && !wasActive;
    selectionBar.setClickable(selecting);
    if (selecting && !wasVisible) {
      selectionBar.animate().cancel();
      setSelectionBarHardwareLayer(false);
      selectionBar.setVisibility(View.VISIBLE);
      libraryBar.setVisibility(View.INVISIBLE);
      int dur = settings.duration(150);
      if (dur == 0) {
        selectionBar.setAlpha(1f);
      } else {
        setSelectionBarHardwareLayer(true);
        selectionBar.setAlpha(0f);
        selectionBar
            .animate()
            .alpha(1f)
            .setDuration(dur)
            .withEndAction(() -> setSelectionBarHardwareLayer(false))
            .start();
      }
    } else if (selecting) {
      if (entering) {
        selectionBar.animate().cancel();
        if (selectionBar.getAlpha() >= 1f) {
          setSelectionBarHardwareLayer(false);
          selectionBar.setAlpha(1f);
        } else {
          int dur = settings.duration(120);
          if (dur == 0) {
            setSelectionBarHardwareLayer(false);
            selectionBar.setAlpha(1f);
          } else {
            setSelectionBarHardwareLayer(true);
            selectionBar
                .animate()
                .alpha(1f)
                .setDuration(dur)
                .withEndAction(() -> setSelectionBarHardwareLayer(false))
                .start();
          }
        }
      }
      libraryBar.setVisibility(View.INVISIBLE);
    } else if (wasActive) {
      selectionBar.animate().cancel();
      libraryBar.setVisibility(View.VISIBLE);
      int dur = settings.duration(120);
      if (dur == 0) {
        setSelectionBarHardwareLayer(false);
        selectionBar.setAlpha(0f);
        selectionBar.setVisibility(View.INVISIBLE);
      } else {
        setSelectionBarHardwareLayer(true);
        selectionBar
            .animate()
            .alpha(0f)
            .setDuration(dur)
            .withEndAction(
                () -> {
                  setSelectionBarHardwareLayer(false);
                  if (!selecting()) selectionBar.setVisibility(View.INVISIBLE);
                })
            .start();
      }
    } else if (!wasVisible) {
      selectionBar.setVisibility(View.INVISIBLE);
      libraryBar.setVisibility(View.VISIBLE);
    }
    if (entering) search.finishEditing();
    search.setEnabled(!selecting);
    selectionCount.setText(selection.size() + " selected");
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
    selectionShare.setVisibility(trash ? View.GONE : View.VISIBLE);
    selectionRestore.setVisibility(trash ? View.VISIBLE : View.GONE);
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
    selection.clear();
    updateSelectionBar();
    Timeline timeline = activePage().timeline;
    if (timeline != null) timeline.updateSelection();
  }

  private void favoriteSelection() {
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
    LibraryPage page = pages.get(Destination.FAVORITES);
    page.render();
    if (tab == Destination.FAVORITES) {
      updateCount(page);
      scrollHandle.attach(page.timeline);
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
    try {
      startActivity(shareIntent(items));
    } catch (ActivityNotFoundException | SecurityException e) {
      toast("Unable to share the selection.");
    }
  }

  private void deleteSelection() {
    if (!selecting()) return;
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
    autoDeleteDeferred.clear();
    pages.get(Destination.TRASH).render();
    settings.refreshTrashSummary();
    main.post(this::maybeAutoDeleteTrash);
  }

  void promptExpiredTrashNow() {
    autoDeleteDeferred.clear();
    maybeAutoDeleteTrash();
  }

  private void restoreAllFromTrash() {
    if (!inTrash()
        || viewer != null
        || trashed.isEmpty()
        || resolvingTrash
        || !pendingBatch.isEmpty()) return;
    var uris = new LinkedHashSet<Uri>();
    for (var stack : trashed)
      for (var item : stack.allItems()) uris.add(item.uri());
    if (uris.isEmpty()) return;
    int count = uris.size();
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
              trashRequest(list, list, list.size(), RESTORE_TRASH);
            })
        .show();
  }

  private void deleteAllFromTrash() {
    if (!inTrash()
        || viewer != null
        || trashed.isEmpty()
        || resolvingTrash
        || !pendingBatch.isEmpty()) return;
    var uris = new LinkedHashSet<Uri>();
    for (var stack : trashed)
      for (var item : stack.allItems()) uris.add(item.uri());
    if (uris.isEmpty()) return;
    int count = uris.size();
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
              trashRequest(list, list, list.size(), BATCH_DELETE);
            })
        .show();
  }

  private record TrashSeenSync(String raw, Map<String, Long> map) {}

  private TrashSeenSync syncTrashSeenBackground(List<Library.Stack> trash) {
    String existingRaw = trashPrefs.getString(TRASH_SEEN, "{}");
    org.json.JSONObject seen;
    try {
      seen = new org.json.JSONObject(existingRaw);
    } catch (org.json.JSONException e) {
      seen = new org.json.JSONObject();
    }
    var current = new HashSet<String>();
    var map = new HashMap<String, Long>(trash.size());
    long now = System.currentTimeMillis();
    boolean changed = false;
    for (var stack : trash) {
      for (var item : stack.allItems()) {
        String key = item.uri().toString();
        current.add(key);
        long ts = seen.optLong(key, 0L);
        if (ts <= 0L) {
          ts = Library.inferredTrashedAtMillis(item, now);
          try {
            seen.put(key, ts);
            changed = true;
          } catch (org.json.JSONException ignored) {
            /* Keep the previous record if this item cannot be written. */
          }
        }
        map.put(key, ts);
      }
    }
    var keys = new ArrayList<String>();
    for (var iterator = seen.keys(); iterator.hasNext(); ) keys.add(iterator.next());
    for (String key : keys) {
      if (!current.contains(key)) {
        seen.remove(key);
        changed = true;
      }
    }
    String nextRaw = changed ? seen.toString() : existingRaw;
    if (changed) trashPrefs.edit().putString(TRASH_SEEN, nextRaw).apply();
    return new TrashSeenSync(nextRaw, map);
  }

  private void applyTrashSeenSync(TrashSeenSync sync) {
    if (sync == null) return;
    String currentRaw = trashPrefs.getString(TRASH_SEEN, "{}");
    if (currentRaw.equals(sync.raw)) {
      trashSeenCache.clear();
      trashSeenCache.putAll(sync.map);
      lastLoadedTrashSeenRaw = sync.raw;
    } else {
      ensureTrashSeenLoaded();
    }
  }

  private void ensureTrashSeenLoaded() {
    String raw = trashPrefs.getString(TRASH_SEEN, "{}");
    if (raw.equals(lastLoadedTrashSeenRaw)) return;
    trashSeenCache.clear();
    try {
      var json = new org.json.JSONObject(raw);
      for (var it = json.keys(); it.hasNext(); ) {
        String key = it.next();
        long ts = json.optLong(key, 0L);
        if (ts > 0L) trashSeenCache.put(key, ts);
      }
    } catch (org.json.JSONException ignored) {
    }
    lastLoadedTrashSeenRaw = raw;
  }

  long trashSeenAt(Library.Item item) {
    ensureTrashSeenLoaded();
    Long seen = trashSeenCache.get(item.uri().toString());
    return seen != null ? seen : 0L;
  }

  long trashExpiresAt(Library.Item item) {
    return Library.effectiveExpiryMillis(item, trashSeenAt(item), settings.trashDays());
  }

  String trashExpiryLabel(Library.Item item) {
    long expiresAt = trashExpiresAt(item);
    if (expiresAt <= 0L) return "";
    long remainingMs = expiresAt - System.currentTimeMillis();
    if (remainingMs <= 0L) return "Expired";
    if (remainingMs < DAY_MILLIS) return "Expires today";
    long days = remainingMs / DAY_MILLIS;
    return days == 1 ? "1 day left" : days + " days left";
  }

  String trashShortExpiry(Library.Item item) {
    long expiresAt = trashExpiresAt(item);
    if (expiresAt <= 0L) return "";
    long remainingMs = expiresAt - System.currentTimeMillis();
    if (remainingMs <= 0L) return "Expired";
    if (remainingMs < DAY_MILLIS) return "<1d";
    return (remainingMs / DAY_MILLIS) + "d";
  }

  boolean isTrashUrgent(Library.Item item) {
    long expiresAt = trashExpiresAt(item);
    return expiresAt > 0L && expiresAt - System.currentTimeMillis() <= 3L * DAY_MILLIS;
  }

  private Timeline.TrashBanner buildTrashBanner(List<Library.Stack> items) {
    int count = items.size();
    String size = Formatter.formatShortFileSize(this, Library.totalSizeBytes(items));
    String summary = count + (count == 1 ? " item · " : " items · ") + size + " in Trash";
    int days = settings.trashDays();
    String policy =
        days > 0
            ? "Auto-delete after "
                + (days == 1 ? "1 day" : days + " days")
                + " · Android clears Trash after 30 days"
            : "Android permanently deletes items in Trash after 30 days";
    int expired = 0;
    if (days > 0) {
      long cutoff = System.currentTimeMillis() - days * DAY_MILLIS;
      for (var stack : items) {
        long since = trashSeenAt(stack.cover());
        if (since > 0L && since <= cutoff) expired++;
      }
    }
    return new Timeline.TrashBanner(summary, policy, expired);
  }

  private void maybeAutoDeleteTrash() {
    int days = settings.trashDays();
    if (days <= 0
        || tab != Destination.TRASH
        || selecting()
        || viewer != null
        || autoDeleteShowing
        || resolvingTrash
        || !pendingBatch.isEmpty()
        || trashed.isEmpty()) return;
    ensureTrashSeenLoaded();
    long cutoff = System.currentTimeMillis() - days * DAY_MILLIS;
    var due = new LinkedHashSet<Uri>();
    var dueKeys = new LinkedHashSet<String>();
    long dueBytes = 0L;
    for (var stack : trashed) {
      for (var item : stack.allItems()) {
        String key = item.uri().toString();
        if (autoDeleteDeferred.contains(key)) continue;
        Long sinceObj = trashSeenCache.get(key);
        long since = sinceObj != null ? sinceObj : 0L;
        if (since > 0 && since <= cutoff) {
          if (due.add(item.uri())) dueBytes += Math.max(0L, item.size());
          dueKeys.add(key);
        }
      }
    }
    if (due.isEmpty()) return;
    int count = due.size();
    String age = days == 1 ? "1 day" : days + " days";
    String sizeNote = dueBytes > 0L ? " (" + Formatter.formatShortFileSize(this, dueBytes) + ")" : "";
    boolean[] deleting = {false};
    autoDeleteShowing = true;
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
        .setPositiveButton(
            "Delete",
            (dialog, which) -> {
              deleting[0] = true;
              var list = List.copyOf(due);
              trashRequest(list, list, list.size(), BATCH_DELETE);
            })
        .setOnDismissListener(
            dialog -> {
              autoDeleteShowing = false;
              if (!deleting[0]) autoDeleteDeferred.addAll(dueKeys);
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
    return Library.isPhotoOrVideoUri(uri)
        || ("com.android.externalstorage.documents".equals(authority)
                || "com.android.providers.media.documents".equals(authority))
            && DocumentsContract.isDocumentUri(this, uri);
  }

  private void removeItems(List<Library.Item> items) {
    if (resolvingTrash || !pendingBatch.isEmpty()) return;
    var uris = items.stream().map(Library.Item::uri).collect(java.util.stream.Collectors.toList());
    if (inTrash()) {
      trashRequest(uris, uris, uris.size(), BATCH_DELETE);
    } else if (items.stream().allMatch(item -> Library.isPhotoOrVideoUri(item.uri()))
        && Build.VERSION.SDK_INT >= 30) {
      trashRequest(uris, uris, uris.size(), MOVE_TO_TRASH);
    } else if (items.stream().noneMatch(this::canMoveToTrash)) {
      confirmPermanentDelete(uris);
    } else {
      resolvingTrash = true;
      indexer.execute(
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
    if (Library.isPhotoOrVideoUri(uri)) return uri;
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

  private void trashRequest(List<Uri> uris, List<Uri> affected, int count, int action) {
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
      pendingBatch.clear();
      pendingTrashTargets.clear();
      pendingDirectDeletes.clear();
      pendingActionCount = 0;
      toast(
          switch (action) {
            case MOVE_TO_TRASH -> "Android couldn’t move the files to Trash.";
            case RESTORE_TRASH -> "Android couldn’t restore the files.";
            default -> "Android couldn’t delete the files.";
          });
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

  private static List<Library.Stack> filterStacks(
      List<Library.Stack> source, Set<Uri> removed) {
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
    var active = activePage();
    active.render();
    updateCount(active);
    updateTrashActions();
    settings.refreshTrashSummary();
    updateSelectionBar();
    scrollHandle.attach(active.timeline);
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
    reload();
  }

  private void deleteDirect(Uri uri, boolean canRequest) {
    indexer.execute(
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

  private void deleted(List<Uri> uris, int count) {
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
    removeFromCurrentPage(uris);
    int n = count > 0 ? count : uris.size();
    snackbar(n == 1 ? "File deleted" : n + " files deleted", null, null);
  }

  private void snackbar(String message, String actionLabel, Runnable action) {
    if (isDestroyed() || root == null) return;
    if (activeSnackbar != null) activeSnackbar.dismiss();
    var bar =
        Snackbar.make(root, message, action != null ? Snackbar.LENGTH_LONG : Snackbar.LENGTH_SHORT);
    if (nav != null && nav.getVisibility() == View.VISIBLE) bar.setAnchorView(nav);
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
    if (viewer != null) closeViewer();
    search.finishEditing();
    library.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    if (tile == null) library.setVisibility(View.INVISIBLE);
    viewer = new Viewer(this, s, index, tile != null);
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
          () -> {
            if (viewer == opened) {
              library.setVisibility(View.INVISIBLE);
              opened.finishOpening();
              viewerChrome(true);
            }
          },
          () -> {
            if (viewer == opened) closeViewer();
          });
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
    returnToLibrary(0f);
  }

  void returnToLibrary(float velocity) {
    if (viewer == null) return;
    library.setVisibility(View.VISIBLE);
    Viewer opened = viewer;
    Timeline timeline = activePage().timeline;
    opened.closeTo(
        timeline == null ? null : timeline.visibleTile(opened.item()),
        velocity,
        () -> {
          if (viewer == opened) closeViewer();
        });
  }

  void closeViewer() {
    if (viewer == null) return;
    Viewer old = viewer;
    viewer = null;
    old.close();
    root.removeView(old.view);
    getWindow().setColorMode(android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT);
    library.setVisibility(View.VISIBLE);
    library.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    bars(false);
    if (refreshFavorites) {
      refreshFavorites = false;
      var page = pages.get(Destination.FAVORITES);
      page.render();
      if (tab == Destination.FAVORITES) updateCount(page);
    }
  }

  private void back() {
    if (viewer != null) returnToLibrary();
    else if (selecting()) clearSelection();
    else if (!tab.isHome()) selectTab(homeTab);
    else if (!query.isEmpty()) {
      search.clear();
      applySearch();
    } else if (tab == Destination.ALBUMS && folder != null) {
      folder = null;
      updateHeader();
      animateAlbum(false);
    } else if (tab != Destination.PHOTOS) nav.setSelectedItemId(R.id.photos);
    else finish();
  }

  @Override
  protected void onResume() {
    super.onResume();
    reload();
    if (viewer != null) viewer.resume();
  }

  @Override
  protected void onPause() {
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
    out.putInt("actionCount", pendingActionCount);
    out.putStringArrayList("autoDeleteDeferred", new ArrayList<>(autoDeleteDeferred));
    out.putParcelableArrayList("deleteQueue", new ArrayList<>(remainingDeletes));
    out.putInt("tab", tab.id);
    out.putInt("homeTab", homeTab.id);
    out.putInt("filter", filter);
    out.putString("search", query);
    out.putString("folder", folder);
    if (viewer != null) out.putString("viewer", viewer.item().uri().toString());
    out.putString("export", pendingExport);
    if (pendingDelete != null) out.putString("delete", pendingDelete.toString());
  }

  @Override
  protected void onDestroy() {
    getContentResolver().unregisterContentObserver(observer);
    main.removeCallbacksAndMessages(null);
    if (viewer != null) viewer.close();
    cancelAlbumPreDraw();
    if (albumMotion != null) {
      albumMotion.removeAllListeners();
      albumMotion.cancel();
      albumMotion = null;
    }
    setAlbumHardwareLayer(false);
    if (selectionBar != null) {
      selectionBar.animate().cancel();
      setSelectionBarHardwareLayer(false);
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
    images.close();
    super.onDestroy();
  }
}
