package dev.rosper.gallery;

import androidx.exifinterface.media.ExifInterface;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Formats raw EXIF metadata into human-readable camera summaries and detail rows. */
final class ExifFormat {
  record Details(String cameraSummary, Map<String, String> fields, double[] latLong) {}

  private ExifFormat() {}

  static Details read(ExifInterface ex) {
    return read(ex, 0, 0);
  }

  static Details read(ExifInterface ex, int fallbackWidth, int fallbackHeight) {
    Map<String, String> fields = new LinkedHashMap<>();
    int width = ex.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0);
    int height = ex.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0);
    boolean usedFallback = false;
    if (width <= 0 || height <= 0) {
      width = ex.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0);
      height = ex.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0);
    }
    if (width <= 0 || height <= 0) {
      width = fallbackWidth;
      height = fallbackHeight;
      usedFallback = true;
    }
    int orientation = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0);
    if (!usedFallback
        && (orientation == ExifInterface.ORIENTATION_ROTATE_90
            || orientation == ExifInterface.ORIENTATION_ROTATE_270
            || orientation == ExifInterface.ORIENTATION_TRANSPOSE
            || orientation == ExifInterface.ORIENTATION_TRANSVERSE)) {
      int tmp = width;
      width = height;
      height = tmp;
    }
    String mp = "";
    if (width > 0 && height > 0) {
      double megapixels = (width * (double) height) / 1_000_000.0;
      mp =
          megapixels >= 1.0
              ? String.format(Locale.US, "%.1f MP", megapixels)
              : String.format(Locale.US, "%.2f MP", megapixels);
      fields.put("Dimensions", width + " × " + height + " (" + mp + ")");
    }

    String make = trim(ex.getAttribute(ExifInterface.TAG_MAKE));
    String model = trim(ex.getAttribute(ExifInterface.TAG_MODEL));
    String camera = combineCamera(make, model);
    String lens = trim(ex.getAttribute(ExifInterface.TAG_LENS_MODEL));
    double focalMm = ex.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1);
    String focal = formatFocal(focalMm);
    int focal35 = ex.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0);
    String aperture = formatAperture(ex.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1));
    String shutter = formatExposure(ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1));
    String iso = formatIso(ex.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY));
    String captured = formatDate(trim(ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)));
    String colorSpace = formatColorSpace(ex.getAttributeInt(ExifInterface.TAG_COLOR_SPACE, -1));
    String description = trim(ex.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION));
    String copyright = trim(ex.getAttribute(ExifInterface.TAG_COPYRIGHT));

    if (!camera.isEmpty()) fields.put("Camera", camera);
    if (!lens.isEmpty()) fields.put("Lens", lens);
    if (!captured.isEmpty()) fields.put("Captured", captured);
    if (!focal.isEmpty()) fields.put("Focal length", withEquivalent(focal, focal35, focalMm));
    if (!aperture.isEmpty()) fields.put("Aperture", aperture);
    if (!shutter.isEmpty()) fields.put("Shutter speed", shutter);
    if (!iso.isEmpty()) fields.put("ISO", iso);
    String bias =
        formatExposureBias(ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, 0));
    if (!bias.isEmpty()) fields.put("Exposure bias", bias);
    if (ex.hasAttribute(ExifInterface.TAG_FLASH)) {
      fields.put("Flash", formatFlash(ex.getAttributeInt(ExifInterface.TAG_FLASH, 0)));
    }
    if (ex.hasAttribute(ExifInterface.TAG_WHITE_BALANCE)) {
      String wb = formatWhiteBalance(ex.getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1));
      if (!wb.isEmpty()) fields.put("White balance", wb);
    }
    if (!colorSpace.isEmpty()) fields.put("Color space", colorSpace);
    if (!description.isEmpty()) fields.put("Description", description);
    if (!copyright.isEmpty()) fields.put("Copyright", copyright);

    double[] latLong = ex.getLatLong();
    if (latLong != null) {
      fields.put("Location", String.format(Locale.US, "%.5f, %.5f", latLong[0], latLong[1]));
    }

    StringBuilder summary = new StringBuilder();
    appendPart(summary, !camera.isEmpty() ? camera : lens);
    appendPart(summary, focal);
    appendPart(summary, aperture);
    appendPart(summary, shutter);
    if (!iso.isEmpty()) appendPart(summary, "ISO " + iso);
    appendPart(summary, mp);
    return new Details(summary.toString(), fields, latLong);
  }

  private static void appendPart(StringBuilder sb, String part) {
    if (part == null || part.isEmpty()) return;
    if (sb.length() > 0) sb.append(" · ");
    sb.append(part);
  }

  private static String trim(String value) {
    return value == null ? "" : value.trim();
  }

  static String combineCamera(String make, String model) {
    if (model.isEmpty()) return make;
    if (make.isEmpty()) return model;
    if (model.toLowerCase(Locale.ROOT).startsWith(make.toLowerCase(Locale.ROOT))) return model;
    return make + " " + model;
  }

  static String formatFocal(double mm) {
    if (mm <= 0 || Double.isNaN(mm)) return "";
    long rounded = Math.round(mm);
    if (Math.abs(mm - rounded) < 0.05) return rounded + " mm";
    return String.format(Locale.US, "%.1f mm", mm);
  }

  private static String withEquivalent(String focal, int focal35, double focalMm) {
    if (focal35 <= 0 || Math.round(focalMm) == focal35) return focal;
    return focal + " (" + focal35 + " mm eq.)";
  }

  static String formatExposureBias(double ev) {
    if (Double.isNaN(ev) || Math.abs(ev) < 0.05) return "";
    return String.format(Locale.US, "%+.1f EV", ev);
  }

  static String formatFlash(int value) {
    return (value & 1) != 0 ? "Fired" : "Did not fire";
  }

  static String formatWhiteBalance(int value) {
    if (value == 0) return "Auto";
    if (value == 1) return "Manual";
    return "";
  }

  static String formatAperture(double fNumber) {
    if (fNumber <= 0 || Double.isNaN(fNumber)) return "";
    long rounded = Math.round(fNumber);
    if (Math.abs(fNumber - rounded) < 0.04) return "f/" + rounded;
    return String.format(Locale.US, "f/%.1f", fNumber);
  }

  static String formatExposure(double seconds) {
    if (seconds <= 0 || Double.isNaN(seconds)) return "";
    if (seconds >= 0.5) {
      long whole = Math.round(seconds);
      if (Math.abs(seconds - whole) < 0.05) return whole + " s";
      return String.format(Locale.US, "%.1f s", seconds);
    }
    long denom = Math.max(2, Math.round(1.0 / seconds));
    return "1/" + denom + " s";
  }

  static String formatIso(String raw) {
    String clean = trim(raw);
    if (clean.isEmpty()) return "";
    int space = clean.indexOf(' ');
    return space > 0 ? clean.substring(0, space) : clean;
  }

  static String formatDate(String raw) {
    if (raw.length() >= 19 && raw.charAt(4) == ':' && raw.charAt(7) == ':') {
      return raw.substring(0, 4)
          + "-"
          + raw.substring(5, 7)
          + "-"
          + raw.substring(8, 10)
          + " "
          + raw.substring(11);
    }
    return raw;
  }

  static String formatColorSpace(int value) {
    if (value == ExifInterface.COLOR_SPACE_S_RGB) return "sRGB";
    if (value == ExifInterface.COLOR_SPACE_UNCALIBRATED) return "Uncalibrated / Wide gamut";
    return "";
  }

  /** Parses ISO-6709 video location strings like "+37.4220-122.0841/" or "+37.42-122.08+15.0/". */
  static double[] parseIso6709(String raw) {
    if (raw == null) return null;
    String s = raw.trim();
    if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
    if (s.length() < 4) return null;
    char first = s.charAt(0);
    if (first != '+' && first != '-') return null;
    int split = -1;
    for (int i = 1; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '+' || c == '-') {
        split = i;
        break;
      }
    }
    if (split <= 1 || split >= s.length() - 1) return null;
    int altSplit = s.length();
    for (int i = split + 1; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '+' || c == '-') {
        altSplit = i;
        break;
      }
    }
    try {
      double lat = Double.parseDouble(s.substring(0, split));
      double lon = Double.parseDouble(s.substring(split, altSplit));
      if (!Double.isFinite(lat)
          || !Double.isFinite(lon)
          || Math.abs(lat) > 90.0
          || Math.abs(lon) > 180.0
          || (lat == 0.0 && lon == 0.0)) {
        return null;
      }
      return new double[] {lat, lon};
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
