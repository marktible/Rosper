package dev.rosper.gallery;

import static org.junit.Assert.*;

import androidx.exifinterface.media.ExifInterface;
import org.junit.Test;

public class ExifFormatTest {
  @Test
  public void combineCameraHandlesEmptyAndDuplicateMakes() {
    assertEquals("", ExifFormat.combineCamera("", ""));
    assertEquals("Canon", ExifFormat.combineCamera("Canon", ""));
    assertEquals("Pixel 9 Pro", ExifFormat.combineCamera("", "Pixel 9 Pro"));
    assertEquals("Google Pixel 9 Pro", ExifFormat.combineCamera("Google", "Google Pixel 9 Pro"));
    assertEquals("nikon Z 8", ExifFormat.combineCamera("NIKON", "nikon Z 8"));
    assertEquals("Canon EOS R5", ExifFormat.combineCamera("Canon", "EOS R5"));
  }

  @Test
  public void formatFocalFormatsWholeAndDecimalMillimeters() {
    assertEquals("", ExifFormat.formatFocal(-1));
    assertEquals("", ExifFormat.formatFocal(0));
    assertEquals("", ExifFormat.formatFocal(Double.NaN));
    assertEquals("24 mm", ExifFormat.formatFocal(24.0));
    assertEquals("24 mm", ExifFormat.formatFocal(24.04));
    assertEquals("50 mm", ExifFormat.formatFocal(49.96));
    assertEquals("4.3 mm", ExifFormat.formatFocal(4.25));
    assertEquals("6.8 mm", ExifFormat.formatFocal(6.8));
  }

  @Test
  public void formatApertureFormatsWholeAndDecimalStops() {
    assertEquals("", ExifFormat.formatAperture(-1));
    assertEquals("", ExifFormat.formatAperture(0));
    assertEquals("", ExifFormat.formatAperture(Double.NaN));
    assertEquals("f/2", ExifFormat.formatAperture(2.0));
    assertEquals("f/4", ExifFormat.formatAperture(4.03));
    assertEquals("f/8", ExifFormat.formatAperture(7.97));
    assertEquals("f/1.8", ExifFormat.formatAperture(1.8));
    assertEquals("f/2.8", ExifFormat.formatAperture(2.8));
  }

  @Test
  public void formatExposureFormatsFractionsAndSeconds() {
    assertEquals("", ExifFormat.formatExposure(-1));
    assertEquals("", ExifFormat.formatExposure(0));
    assertEquals("", ExifFormat.formatExposure(Double.NaN));
    assertEquals("1/1000 s", ExifFormat.formatExposure(0.001));
    assertEquals("1/4 s", ExifFormat.formatExposure(0.25));
    assertEquals("1/2 s", ExifFormat.formatExposure(0.45));
    assertEquals("0.5 s", ExifFormat.formatExposure(0.5));
    assertEquals("1 s", ExifFormat.formatExposure(0.98));
    assertEquals("1.3 s", ExifFormat.formatExposure(1.3));
    assertEquals("2 s", ExifFormat.formatExposure(2.0));
  }

  @Test
  public void formatIsoTrimsAndTakesFirstToken() {
    assertEquals("", ExifFormat.formatIso(null));
    assertEquals("", ExifFormat.formatIso(""));
    assertEquals("", ExifFormat.formatIso("   "));
    assertEquals("400", ExifFormat.formatIso("400"));
    assertEquals("800", ExifFormat.formatIso("  800  "));
    assertEquals("1600", ExifFormat.formatIso("1600 3200"));
  }

  @Test
  public void formatDateReplacesExifColonsWithDashes() {
    assertEquals("2026-12-07 11:28:55", ExifFormat.formatDate("2026:12:07 11:28:55"));
    assertEquals("2026-12-07 11:28:55.123", ExifFormat.formatDate("2026:12:07 11:28:55.123"));
    assertEquals("2026-12-07", ExifFormat.formatDate("2026-12-07"));
    assertEquals("", ExifFormat.formatDate(""));
  }

  @Test
  public void formatColorSpaceMapsKnownConstants() {
    assertEquals("sRGB", ExifFormat.formatColorSpace(ExifInterface.COLOR_SPACE_S_RGB));
    assertEquals(
        "Uncalibrated / Wide gamut",
        ExifFormat.formatColorSpace(ExifInterface.COLOR_SPACE_UNCALIBRATED));
    assertEquals("", ExifFormat.formatColorSpace(-1));
    assertEquals("", ExifFormat.formatColorSpace(0));
  }

  @Test
  public void formatExposureBiasFlashAndWhiteBalance() {
    assertEquals("", ExifFormat.formatExposureBias(Double.NaN));
    assertEquals("", ExifFormat.formatExposureBias(0.0));
    assertEquals("", ExifFormat.formatExposureBias(0.04));
    assertEquals("+1.0 EV", ExifFormat.formatExposureBias(1.0));
    assertEquals("-0.7 EV", ExifFormat.formatExposureBias(-0.7));

    assertEquals("Did not fire", ExifFormat.formatFlash(0));
    assertEquals("Did not fire", ExifFormat.formatFlash(16));
    assertEquals("Fired", ExifFormat.formatFlash(1));
    assertEquals("Fired", ExifFormat.formatFlash(25));

    assertEquals("Auto", ExifFormat.formatWhiteBalance(0));
    assertEquals("Manual", ExifFormat.formatWhiteBalance(1));
    assertEquals("", ExifFormat.formatWhiteBalance(-1));
    assertEquals("", ExifFormat.formatWhiteBalance(2));
  }

  @Test
  public void parseIso6709ParsesVideoLocationsAndRejectsInvalidValues() {
    double[] mv = ExifFormat.parseIso6709("+37.4220-122.0841/");
    assertNotNull(mv);
    assertEquals(37.4220, mv[0], 1e-4);
    assertEquals(-122.0841, mv[1], 1e-4);

    double[] withAlt = ExifFormat.parseIso6709("-33.8688+151.2093+042.5/");
    assertNotNull(withAlt);
    assertEquals(-33.8688, withAlt[0], 1e-4);
    assertEquals(151.2093, withAlt[1], 1e-4);

    assertNull(ExifFormat.parseIso6709(null));
    assertNull(ExifFormat.parseIso6709(""));
    assertNull(ExifFormat.parseIso6709("+0.0+0.0/"));
    assertNull(ExifFormat.parseIso6709("+95.0-10.0/"));
    assertNull(ExifFormat.parseIso6709("+37.0+190.0/"));
    assertNull(ExifFormat.parseIso6709("invalid"));
  }
}
