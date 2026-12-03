package dev.rosper.gallery;

import java.util.List;

enum Destination {
  PHOTOS(R.id.photos, "Photos", R.drawable.ic_photos, false),
  ALBUMS(R.id.albums, "Albums", R.drawable.ic_albums, true),
  FAVORITES(R.id.favorites, "Favorites", R.drawable.ic_heart_outline, true),
  SETTINGS(R.id.settings, "Settings", R.drawable.ic_settings, false),
  TRASH(R.id.trash, "Trash", R.drawable.ic_delete, false);

  static final List<Destination> HOME = List.of(PHOTOS, ALBUMS, FAVORITES);
  final int id, icon;
  final String title;
  final boolean optional;

  Destination(int id, String title, int icon, boolean optional) {
    this.id = id;
    this.title = title;
    this.icon = icon;
    this.optional = optional;
  }

  boolean isHome() {
    return this == PHOTOS || this == ALBUMS || this == FAVORITES;
  }

  static Destination fromId(int id) {
    for (Destination tab : values()) if (tab.id == id) return tab;
    return PHOTOS;
  }
}
