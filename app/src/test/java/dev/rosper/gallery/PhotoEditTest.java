package dev.rosper.gallery;

import static org.junit.Assert.*;

import org.junit.Test;

public class PhotoEditTest {
  @Test
  public void hasEditsAndResetTrackAllParameters() {
    PhotoEdit edit = new PhotoEdit();
    assertFalse(edit.hasEdits());

    edit.brightness = 0.25f;
    assertTrue(edit.hasColorEdits());
    assertTrue(edit.hasEdits());
    edit.reset();
    assertFalse(edit.hasEdits());

    edit.cropLeft = 0.1f;
    assertTrue(edit.hasCropOrOrientationEdits());
    assertTrue(edit.hasEdits());
    edit.reset();
    assertFalse(edit.hasEdits());

    edit.filter = PhotoEdit.Filter.VIVID;
    assertTrue(edit.hasEdits());
    edit.reset();
    assertFalse(edit.hasEdits());
  }

  @Test
  public void rotate90AndFlipTransformNormalizedCropRectAccurately() {
    PhotoEdit edit = new PhotoEdit();
    edit.cropLeft = 0f;
    edit.cropTop = 0f;
    edit.cropRight = 1f;
    edit.cropBottom = 0.5f; // top half

    edit.rotate90();
    assertEquals(90, edit.rotationDegrees);
    assertEquals(0.5f, edit.cropLeft, 0.001f);
    assertEquals(0f, edit.cropTop, 0.001f);
    assertEquals(1f, edit.cropRight, 0.001f);
    assertEquals(1f, edit.cropBottom, 0.001f);

    edit.toggleFlipHorizontal();
    assertTrue(edit.flipHorizontal);
    assertEquals(0f, edit.cropLeft, 0.001f);
    assertEquals(0f, edit.cropTop, 0.001f);
    assertEquals(0.5f, edit.cropRight, 0.001f);
    assertEquals(1f, edit.cropBottom, 0.001f);
  }

  @Test
  public void clampCropRectEnforcesBoundsAndMinimumSpan() {
    float[] rect = PhotoEdit.clampCropRect(-0.2f, 0.96f, 0.01f, 1.4f, 0.08f);
    assertTrue(rect[0] >= 0f);
    assertTrue(rect[1] >= 0f);
    assertTrue(rect[2] <= 1f);
    assertTrue(rect[3] <= 1f);
    assertTrue(rect[2] - rect[0] >= 0.08f - 0.0001f);
    assertTrue(rect[3] - rect[1] >= 0.08f - 0.0001f);
  }

  @Test
  public void fitAspectCropCentersTargetAspectInsideOrientedPhoto() {
    // 4:3 photo cropped to 1:1 -> normalized width 0.75 centered in [0.125, 0.875]
    float[] square = PhotoEdit.fitAspectCrop(4f / 3f, 1f);
    assertEquals(0.125f, square[0], 0.001f);
    assertEquals(0f, square[1], 0.001f);
    assertEquals(0.875f, square[2], 0.001f);
    assertEquals(1f, square[3], 0.001f);

    // 4:3 photo cropped to 16:9 -> full width [0, 1], height (4/3)/(16/9) = 0.75 centered
    float[] wide = PhotoEdit.fitAspectCrop(4f / 3f, 16f / 9f);
    assertEquals(0f, wide[0], 0.001f);
    assertEquals(0.125f, wide[1], 0.001f);
    assertEquals(1f, wide[2], 0.001f);
    assertEquals(0.875f, wide[3], 0.001f);
  }

  @Test
  public void buildColorMatrixProducesIdentityForDefaultAndGrayscaleForBw() {
    PhotoEdit clean = new PhotoEdit();
    float[] id = clean.buildColorMatrixValues();
    assertEquals(20, id.length);
    for (int r = 0; r < 4; r++) {
      for (int c = 0; c < 5; c++) {
        assertEquals(r == c ? 1f : 0f, id[r * 5 + c], 0.0001f);
      }
    }

    PhotoEdit bw = new PhotoEdit();
    bw.filter = PhotoEdit.Filter.BW;
    float[] m = bw.buildColorMatrixValues();
    // Equal RGB coefficients per column ensure pure gray output regardless of hue.
    assertEquals(m[0], m[5], 0.001f);
    assertEquals(m[5], m[10], 0.001f);
    assertEquals(m[1], m[6], 0.001f);
    assertEquals(m[6], m[11], 0.001f);
  }

  @Test
  public void editedFileNameStripsExtensionAndSanitizes() {
    assertEquals("IMG_001_edited_1700000000.jpg", PhotoEdit.editedFileName("IMG_001.heic", 1700000000L));
    assertEquals("vacation_edited_42.jpg", PhotoEdit.editedFileName("path/to/vacation_edited.jpg", 42L));
    assertEquals("photo_edited_7.jpg", PhotoEdit.editedFileName("///", 7L));
  }
}
