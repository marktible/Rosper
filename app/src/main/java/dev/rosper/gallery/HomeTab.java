package dev.rosper.gallery;

enum HomeTab {
  PHOTOS(R.id.photos, "Photos", R.drawable.ic_photos, false),
  ALBUMS(R.id.albums, "Albums", R.drawable.ic_albums, true),
  FAVORITES(R.id.favorites, "Favorites", R.drawable.ic_heart_outline, true),
  SETTINGS(R.id.settings, "Settings", R.drawable.ic_settings, false);
  final int id, icon;
  final String title;
  final boolean optional;

  HomeTab(int id, String title, int icon, boolean optional) {
    this.id = id;
    this.title = title;
    this.icon = icon;
    this.optional = optional;
  }

  static HomeTab fromId(int id) {
    for (HomeTab tab : values()) if (tab.id == id) return tab;
    return PHOTOS;
  }
}
