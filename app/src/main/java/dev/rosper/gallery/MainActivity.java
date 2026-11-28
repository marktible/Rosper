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
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.*;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends AppCompatActivity {
  private static final int PERMISSION = 41,
      OPEN_FILES = 42,
      EXPORT_JPEG = 43,
      OPEN_FOLDER = 44,
      SYSTEM_DELETE = 45,
      AUTHORIZE_DELETE = 46;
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
  private HomeTab tab = HomeTab.PHOTOS, headerTab;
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
  private LinearLayout selectionBar;
  private TextView selectionCount;
  private com.google.android.material.appbar.AppBarLayout header;
  private final ArrayList<Uri> pendingBatch = new ArrayList<>();
  private final ArrayDeque<Uri> remainingDeletes = new ArrayDeque<>();
  private static final int BATCH_DELETE = 47;
  private final EnumMap<HomeTab, LibraryPage> pages = new EnumMap<>(HomeTab.class);
  private ViewPager2 pager;
  private List<HomeTab> homeTabs = List.of();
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
  private float albumProgress;
  private List<Library.Stack> stacks = List.of();
  private Set<String> favorites;
  private String pendingExport;
  private Uri pendingDelete;

  int color(int id) {
    return getColor(id);
  }

  int dp(float n) {
    return Ui.dp(this, n);
  }

  @Override
  public void onCreate(Bundle state) {
    settings = new GallerySettings(this);
    getDelegate().setLocalNightMode(settings.nightMode());
    super.onCreate(state);
    if (state != null) {
      var savedSelection = state.getStringArrayList("selection");
      if (savedSelection != null) restoreSelection.addAll(savedSelection);
      var batch = state.<Uri>getParcelableArrayList("batch");
      if (batch != null) pendingBatch.addAll(batch);
      var queue = state.<Uri>getParcelableArrayList("deleteQueue");
      if (queue != null) remainingDeletes.addAll(queue);
      tab = HomeTab.fromId(state.getInt("tab", R.id.photos));
      filter = state.getInt("filter");
      query = state.getString("search", "");
      appliedQuery = normalizeQuery(query);
      folder = state.getString("folder");
      restoreUri = state.getString("viewer");
      pendingExport = state.getString("export");
      if (state.getString("delete") != null) pendingDelete = Uri.parse(state.getString("delete"));
    }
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
    library = Ui.column(this);
    library.setFocusableInTouchMode(true);
    library.setBackgroundColor(color(R.color.surface));
    root.addView(library, -1, -1);
    selectionBar = Ui.row(this);
    selectionBar.addView(
        Ui.icon(
            this, R.drawable.ic_back, "Clear selection", color(R.color.ink), this::clearSelection),
        dp(48),
        dp(48));
    selectionCount = Ui.label(this, "", 17, color(R.color.ink));
    selectionBar.addView(selectionCount, Ui.weight());
    selectionBar.addView(
        Ui.icon(
            this,
            R.drawable.ic_heart_outline,
            "Favorite selected items",
            color(R.color.ink),
            this::favoriteSelection),
        dp(48),
        dp(48));
    selectionBar.addView(
        Ui.icon(
            this,
            R.drawable.ic_share,
            "Share",
            color(R.color.ink),
            () -> shareItems(List.copyOf(selection.values()))),
        dp(48),
        dp(48));
    selectionBar.addView(
        Ui.icon(this, R.drawable.ic_delete, "Delete", color(R.color.ink), this::deleteSelection),
        dp(48),
        dp(48));
    library.addView(selectionBar, -1, dp(48));
    var coordinator = new androidx.coordinatorlayout.widget.CoordinatorLayout(this);
    library.addView(coordinator, new LinearLayout.LayoutParams(-1, 0, 1));
    header = new com.google.android.material.appbar.AppBarLayout(this);
    header.setBackgroundColor(color(R.color.surface));
    coordinator.addView(header, -1, -2);
    LinearLayout headerColumn = Ui.column(this);
    var headerParams = new com.google.android.material.appbar.AppBarLayout.LayoutParams(-1, -2);
    headerParams.setScrollFlags(
        com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL
            | com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS
            | com.google.android.material.appbar.AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP);
    header.addView(headerColumn, headerParams);
    LinearLayout bar = Ui.row(this);
    Ui.pad(bar, 12, 0, 4, 0);
    headerColumn.addView(bar, -1, dp(48));
    libraryBack =
        Ui.icon(this, R.drawable.ic_back, "Back to albums", color(R.color.ink), this::back);
    bar.addView(libraryBack, dp(48), dp(48));
    title = Ui.label(this, "Photos", 22, color(R.color.ink));
    title.setSingleLine();
    title.setEllipsize(android.text.TextUtils.TruncateAt.END);
    bar.addView(title, Ui.weight());
    count = Ui.label(this, "", 12, color(R.color.muted));
    Ui.pad(count, 4, 0, 6, 0);
    bar.addView(count);
    openButton = Ui.icon(this, R.drawable.ic_add, "Open files", color(R.color.ink), this::pick);
    optionsButton =
        Ui.icon(this, R.drawable.ic_more, "Library options", color(R.color.ink), this::options);
    bar.addView(openButton, dp(48), dp(48));
    bar.addView(optionsButton, dp(48), dp(48));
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
    for (HomeTab destination : HomeTab.values())
      pages.put(destination, new LibraryPage(destination));
    albumFolder = new LibraryPage(HomeTab.ALBUMS, true);
    var albums = pages.get(HomeTab.ALBUMS);
    albumFolder.view.setBackgroundColor(color(R.color.surface));
    albums.view.addView(albumFolder.view, -1, -1);
    finishAlbum(folder != null);
    scrollHandle = new ScrollHandle(this, header, pager);
    var handleParams =
        new androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(dp(48), -1);
    handleParams.gravity = Gravity.RIGHT;
    coordinator.addView(scrollHandle, handleParams);
    nav = new BottomNavigationView(this);
    nav.setItemHorizontalTranslationEnabled(false);
    nav.setLabelVisibilityMode(BottomNavigationView.LABEL_VISIBILITY_LABELED);
    nav.setOnItemSelectedListener(
        item -> {
          if (syncingTabs) return true;
          int position = homeTabs.indexOf(HomeTab.fromId(item.getItemId()));
          if (position >= 0) pager.setCurrentItem(position, settings.duration(1) > 0);
          return true;
        });
    pager.registerOnPageChangeCallback(
        new ViewPager2.OnPageChangeCallback() {
          @Override
          public void onPageSelected(int position) {
            if (!syncingTabs && position < homeTabs.size()) selectTab(homeTabs.get(position));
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
    homeTabs = order;
    if (!homeTabs.contains(tab)) tab = HomeTab.PHOTOS;
    syncingTabs = true;
    pager.setAdapter(
        new RecyclerView.Adapter<PageHolder>() {
          @Override
          public int getItemCount() {
            return order.size();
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
        });
    nav.getMenu().clear();
    for (int i = 0; i < homeTabs.size(); i++) {
      var destination = homeTabs.get(i);
      nav.getMenu().add(0, destination.id, i, destination.title).setIcon(destination.icon);
    }
    pager.setCurrentItem(homeTabs.indexOf(tab), false);
    nav.setSelectedItemId(tab.id);
    syncingTabs = false;
    updateHeader();
  }

  private static final class PageHolder extends RecyclerView.ViewHolder {
    PageHolder(Context context) {
      super(new FrameLayout(context));
      itemView.setLayoutParams(new RecyclerView.LayoutParams(-1, -1));
    }
  }

  private void selectTab(HomeTab destination) {
    if (tab != destination) {
      Timeline previous = activePage().timeline;
      if (selecting()) {
        selection.clear();
        if (previous != null) previous.notifyDataSetChanged();
      }
      if (previous != null) previous.view.stopScroll();
      search.finishEditing();
      tab = destination;
      syncingTabs = true;
      nav.setSelectedItemId(tab.id);
      syncingTabs = false;
    }
    if (pager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) updateHeader();
  }

  private void updateHeader() {
    headerTab = tab;
    var page = activePage();
    boolean preferences = tab == HomeTab.SETTINGS;
    header.setExpanded(true, false);
    scrollHandle.attach(page.timeline);
    openButton.setVisibility(preferences ? View.GONE : View.VISIBLE);
    optionsButton.setVisibility(preferences ? View.GONE : View.VISIBLE);
    libraryBack.setVisibility(tab == HomeTab.ALBUMS && folder != null ? View.VISIBLE : View.GONE);
    title.setText(
        tab == HomeTab.ALBUMS && folder != null
            ? folder.replaceAll("/+$", "").replaceAll("^.*/", "")
            : tab.title);
    search.view.setVisibility(preferences ? View.GONE : View.VISIBLE);
    updateCount(page);
    updateSelectionBar();
    prefetchTiles(page.timeline);
  }

  void prefetchTiles(Timeline grid) {
    if (grid == null || grid != activePage().timeline || isDestroyed()) return;
    images.prefetchJxl(grid.upcomingJxl(), grid.tileEdge());
  }

  private void updateCount(LibraryPage page) {
    int total = page.total;
    count.setText(
        page.timeline == null
            ? ""
            : !loaded
                ? "Reading library…"
                : total
                    + (page.albums()
                        ? (total == 1 ? " album" : " albums")
                        : (total == 1 ? " item" : " items")));
  }

  private LibraryPage activePage() {
    return tab == HomeTab.ALBUMS && folder != null ? albumFolder : pages.get(tab);
  }

  void openAlbum(String group) {
    albumFolder.timeline.view.stopScroll();
    folder = group;
    albumFolder.render();
    albumFolder.timeline.view.scrollToPosition(0);
    updateHeader();
    animateAlbum(true);
  }

  private void animateAlbum(boolean entering) {
    if (albumMotion != null) {
      albumMotion.removeAllListeners();
      albumMotion.cancel();
    }
    var albums = pages.get(HomeTab.ALBUMS);
    albums.timeline.view.stopScroll();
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
    albumMotion = android.animation.ValueAnimator.ofFloat(albumProgress, target);
    albumMotion.setDuration(duration);
    albumMotion.setInterpolator(new android.view.animation.PathInterpolator(.22f, 0f, .20f, 1f));
    albumMotion.addUpdateListener(frame -> setAlbumProgress((float) frame.getAnimatedValue()));
    albumMotion.addListener(
        new android.animation.AnimatorListenerAdapter() {
          @Override
          public void onAnimationEnd(android.animation.Animator animation) {
            finishAlbum(entering);
          }
        });
    albumMotion.start();
  }

  private void finishAlbum(boolean inside) {
    setAlbumProgress(inside ? 1f : 0f);
    pages.get(HomeTab.ALBUMS).content.setVisibility(inside ? View.INVISIBLE : View.VISIBLE);
    albumFolder.view.setVisibility(inside ? View.VISIBLE : View.INVISIBLE);
    albumMotion = null;
  }

  private void setAlbumProgress(float progress) {
    albumProgress = progress;
    float direction = root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? -1f : 1f;
    var index = pages.get(HomeTab.ALBUMS).content;
    index.setTranslationX(-direction * dp(16) * progress);
    albumFolder.view.setAlpha(progress);
    albumFolder.view.setTranslationX(direction * dp(28) * (1 - progress));
  }

  void refreshLibrary() {
    for (var page : pages.values()) page.render();
    if (folder != null) albumFolder.render();
    var active = activePage();
    updateCount(active);
    scrollHandle.attach(active.timeline);
    updateSelectionBar();
    prefetchTiles(active.timeline);
  }

  private final class LibraryPage {
    final HomeTab destination;
    final FrameLayout view = new FrameLayout(MainActivity.this);
    final FrameLayout content = new FrameLayout(MainActivity.this);
    final boolean albumContents;
    final Timeline timeline;
    final LinearLayout empty;
    final Map<Uri, Integer> positions = new HashMap<>();
    List<Library.Stack> visible = List.of();
    int total;

    LibraryPage(HomeTab destination) {
      this(destination, false);
    }

    LibraryPage(HomeTab destination, boolean albumContents) {
      this.destination = destination;
      this.albumContents = albumContents;
      view.addView(content, -1, -1);
      if (destination == HomeTab.SETTINGS) {
        timeline = null;
        empty = null;
        content.addView(settings.create(), -1, -1);
        return;
      }
      timeline = new Timeline(MainActivity.this, images);
      content.addView(timeline.view, -1, -1);
      empty = Ui.column(MainActivity.this);
      empty.setGravity(Gravity.CENTER);
      Ui.pad(empty, 32, 0, 32, 0);
      content.addView(empty, -1, -1);
    }

    boolean albums() {
      return destination == HomeTab.ALBUMS && !albumContents;
    }

    void render() {
      if (timeline == null) return;
      boolean albums = albums();
      List<Library.Stack> shown = new ArrayList<>();
      positions.clear();
      for (var stack : stacks) {
        if (albumContents && !Objects.equals(folder, stack.cover().folder())) continue;
        if (destination == HomeTab.FAVORITES) {
          List<Library.Item> members = new ArrayList<>();
          for (var i : stack.members()) if (isFavorite(i)) members.add(i);
          if (members.isEmpty()) continue;
          stack = new Library.Stack(members, stack.motion());
        }
        if (!matches(stack)) continue;
        for (var member : stack.members()) positions.putIfAbsent(member.uri(), shown.size());
        shown.add(stack);
      }
      visible = shown;
      total = timeline.show(shown, albums);
      empty.setVisibility(total == 0 ? View.VISIBLE : View.GONE);
      empty.removeAllViews();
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
    if (appliedQuery.isEmpty() || cover.folder().toLowerCase(Locale.ROOT).contains(appliedQuery))
      return true;
    for (var member : stack.members()) {
      if (member.name().toLowerCase(Locale.ROOT).contains(appliedQuery)) return true;
    }
    return false;
  }

  private void fillEmpty(LinearLayout empty, HomeTab destination) {
    boolean needAccess = !hasAccess() && stacks.isEmpty();
    ImageView icon = new ImageView(this);
    icon.setImageResource(destination.icon);
    icon.setImageTintList(android.content.res.ColorStateList.valueOf(color(R.color.primary)));
    icon.setBackground(Ui.shape(color(R.color.selected), dp(22)));
    Ui.pad(icon, 18, 18, 18, 18);
    empty.addView(icon, dp(66), dp(66));
    boolean favoritesPage = destination == HomeTab.FAVORITES;
    boolean filtered = filter != 0 || !appliedQuery.isEmpty();
    String headingEmpty =
        loadError != null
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
        loadError != null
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
    new MaterialAlertDialogBuilder(this)
        .setTitle("Library")
        .setItems(
            new String[] {"Open files", "Add folder", "Manage photo access", "Refresh library"},
            (d, w) -> {
              if (w == 0) pick();
              else if (w == 1)
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), OPEN_FOLDER);
              else if (w == 2) permissions();
              else reload();
            })
        .show();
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
    if (code == BATCH_DELETE) {
      if (result == RESULT_OK) deleted(List.copyOf(pendingBatch));
      pendingBatch.clear();
      return;
    }
    if (code == SYSTEM_DELETE || code == AUTHORIZE_DELETE) {
      Uri uri = pendingDelete;
      pendingDelete = null;
      if (result == RESULT_OK && uri != null) {
        if (code == SYSTEM_DELETE) {
          deleted(List.of(uri));
          nextDelete();
        } else deleteDirect(uri, false);
      } else remainingDeletes.clear();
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
            main.post(
                () -> {
                  if (isDestroyed() || token != generation) return;
                  loaded = true;
                  loadError = null;
                  stacks = result;
                  Set<Uri> present = new HashSet<>();
                  for (var group : result)
                    for (var item : group.members()) {
                      present.add(item.uri());
                      if (restoreSelection.contains(item.uri().toString()))
                        selection.put(item.uri(), item);
                    }
                  selection.keySet().retainAll(present);
                  restoreSelection.clear();
                  refreshLibrary();
                  if (restoreUri != null) {
                    String saved = restoreUri;
                    restoreUri = null;
                    for (var stack : result)
                      for (var item : stack.members())
                        if (item.uri().toString().equals(saved)) {
                          showViewer(stack, stack.members().indexOf(item));
                          return;
                        }
                    openExternal(Uri.parse(saved));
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
    if (viewer == null) pages.get(HomeTab.FAVORITES).render();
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
    return (grid == null ? pages.get(HomeTab.PHOTOS).timeline : grid).tileEdge();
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
    activePage().timeline.notifyDataSetChanged();
  }

  private void updateSelectionBar() {
    selectionBar.setVisibility(selecting() ? View.VISIBLE : View.GONE);
    header.setVisibility(selecting() ? View.GONE : View.VISIBLE);
    selectionCount.setText(selection.size() + " selected");
    pager.setUserInputEnabled(!selecting());
  }

  private void clearSelection() {
    selection.clear();
    header.setExpanded(true, false);
    refreshLibrary();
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
    if (selection.size() == 1) {
      delete(selection.values().iterator().next());
      return;
    }
    var uris = new ArrayList<>(selection.keySet());
    if (Build.VERSION.SDK_INT >= 30
        && uris.size() <= 2000
        && uris.stream().allMatch(u -> MediaStore.AUTHORITY.equals(u.getAuthority()))) {
      try {
        var request = MediaStore.createDeleteRequest(getContentResolver(), uris);
        pendingBatch.clear();
        pendingBatch.addAll(uris);
        startIntentSenderForResult(request.getIntentSender(), BATCH_DELETE, null, 0, 0, 0);
      } catch (Exception e) {
        pendingBatch.clear();
        toast("Unable to request deletion.");
      }
    } else {
      new MaterialAlertDialogBuilder(this)
          .setTitle("Delete " + uris.size() + " files?")
          .setMessage("Delete the selected files from storage?")
          .setNegativeButton("Cancel", null)
          .setPositiveButton(
              "Delete",
              (d, w) -> {
                remainingDeletes.clear();
                remainingDeletes.addAll(uris);
                nextDelete();
              })
          .show();
    }
  }

  private void nextDelete() {
    var uri = remainingDeletes.pollFirst();
    if (uri == null) return;
    if (Build.VERSION.SDK_INT >= 30 && MediaStore.AUTHORITY.equals(uri.getAuthority())) {
      try {
        launchDeleteRequest(
            uri,
            MediaStore.createDeleteRequest(getContentResolver(), List.of(uri)).getIntentSender(),
            SYSTEM_DELETE);
      } catch (RuntimeException ex) {
        remainingDeletes.clear();
        toast("Unable to request deletion.");
      }
    } else deleteDirect(uri, true);
  }

  void delete(Library.Item item) {
    Uri uri = item.uri();
    if (Build.VERSION.SDK_INT >= 30 && MediaStore.AUTHORITY.equals(uri.getAuthority())) {
      try {
        var request = MediaStore.createDeleteRequest(getContentResolver(), List.of(uri));
        launchDeleteRequest(uri, request.getIntentSender(), SYSTEM_DELETE);
      } catch (RuntimeException e) {
        toast("Android could not request deletion of this file.");
      }
      return;
    }
    new MaterialAlertDialogBuilder(this)
        .setTitle("Delete file?")
        .setMessage(item.name() + " will be deleted from its storage location.")
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Delete", (d, w) -> deleteDirect(uri, true))
        .show();
  }

  private void launchDeleteRequest(Uri uri, IntentSender sender, int code) {
    pendingDelete = uri;
    try {
      startIntentSenderForResult(sender, code, null, 0, 0, 0);
    } catch (IntentSender.SendIntentException e) {
      pendingDelete = null;
      remainingDeletes.clear();
      toast("The delete request could not be opened.");
    }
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
                    if (removed) deleted(List.of(uri));
                    else toast("The file was not deleted.");
                    nextDelete();
                  }
                });
          } catch (RecoverableSecurityException e) {
            main.post(
                () -> {
                  if (isDestroyed()) return;
                  if (canRequest)
                    launchDeleteRequest(
                        uri,
                        e.getUserAction().getActionIntent().getIntentSender(),
                        AUTHORIZE_DELETE);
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

  private void deleted(List<Uri> uris) {
    var prefs = getSharedPreferences("library", 0);
    var imports = new HashSet<>(prefs.getStringSet("imports", Set.of()));
    for (Uri uri : uris) {
      imports.remove(uri.toString());
      favorites.remove(uri.toString());
      selection.remove(uri);
      if (uri.toString().equals(restoreUri)) restoreUri = null;
    }
    prefs
        .edit()
        .putStringSet("imports", imports)
        .putStringSet("favorites", new HashSet<>(favorites))
        .apply();
    if (viewer != null && uris.contains(viewer.item().uri())) closeViewer();
    updateSelectionBar();
    reload();
    toast(uris.size() == 1 ? "File deleted" : uris.size() + " files deleted");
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
      var page = pages.get(HomeTab.FAVORITES);
      page.render();
      if (tab == HomeTab.FAVORITES) updateCount(page);
    }
  }

  private void back() {
    if (viewer != null) returnToLibrary();
    else if (selecting()) clearSelection();
    else if (tab != HomeTab.SETTINGS && !query.isEmpty()) {
      search.clear();
      applySearch();
    } else if (tab == HomeTab.ALBUMS && folder != null) {
      folder = null;
      updateHeader();
      animateAlbum(false);
    } else if (tab != HomeTab.PHOTOS) nav.setSelectedItemId(R.id.photos);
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
    out.putParcelableArrayList("deleteQueue", new ArrayList<>(remainingDeletes));
    out.putInt("tab", tab.id);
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
    if (albumMotion != null) albumMotion.cancel();
    indexer.shutdownNow();
    images.close();
    super.onDestroy();
  }
}
