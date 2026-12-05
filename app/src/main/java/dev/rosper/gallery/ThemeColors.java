package dev.rosper.gallery;

import android.content.Context;
import android.content.res.Configuration;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;

/**
 * Resolves Rosper's palette with optional Material You dynamic color and AMOLED black dark mode.
 */
final class ThemeColors {
  private ThemeColors() {}

  static boolean isNight(Context c) {
    return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
        == Configuration.UI_MODE_NIGHT_YES;
  }

  static void applyIfEnabled(MainActivity activity, boolean dynamicColor) {
    if (dynamicColor && DynamicColors.isDynamicColorAvailable()) {
      DynamicColors.applyToActivityIfAvailable(activity);
    }
  }

  static int resolve(Context c, int colorRes, boolean dynamicColor, boolean amoledBlack) {
    boolean night = isNight(c);
    if (amoledBlack && night) {
      if (colorRes == R.color.surface) return 0xFF000000;
      if (colorRes == R.color.tile) return 0xFF141414;
    }
    if (dynamicColor && DynamicColors.isDynamicColorAvailable()) {
      int fallback = c.getColor(colorRes);
      if (colorRes == R.color.surface) {
        return MaterialColors.getColor(
            c, com.google.android.material.R.attr.colorSurface, fallback);
      }
      if (colorRes == R.color.ink) {
        return MaterialColors.getColor(
            c, com.google.android.material.R.attr.colorOnSurface, fallback);
      }
      if (colorRes == R.color.primary) {
        return MaterialColors.getColor(c, androidx.appcompat.R.attr.colorPrimary, fallback);
      }
      if (colorRes == R.color.on_primary) {
        return MaterialColors.getColor(
            c, com.google.android.material.R.attr.colorOnPrimary, fallback);
      }
      if (colorRes == R.color.selected) {
        return MaterialColors.getColor(
            c, com.google.android.material.R.attr.colorSecondaryContainer, fallback);
      }
      if (colorRes == R.color.tile) {
        return MaterialColors.getColor(
            c, com.google.android.material.R.attr.colorSurfaceContainerHigh, fallback);
      }
      if (colorRes == R.color.muted) {
        return MaterialColors.getColor(
            c, com.google.android.material.R.attr.colorOnSurfaceVariant, fallback);
      }
    }
    return c.getColor(colorRes);
  }
}
