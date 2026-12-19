package dev.rosper.gallery;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class LibraryTest {
  private static final long DAY_MILLIS = 24L * 60 * 60 * 1000L;
  private static final long SYSTEM_TRASH_WINDOW_MS = 30L * DAY_MILLIS;

  private static Library.Item item(
      String name,
      String mime,
      String folder,
      long time,
      long size,
      long modified,
      boolean video,
      long expires) {
    return new Library.Item(null, name, mime, folder, time, size, modified, video, expires);
  }

  private static Library.Item photo(String name, String folder, long time) {
    return item(name, "image/jpeg", folder, time, 1024L, time / 1000L, false, 0L);
  }

  private static Library.Item video(String name, String folder, long time) {
    return item(name, "video/quicktime", folder, time, 4096L, time / 1000L, true, 0L);
  }

  @Test
  public void groupStacksEmptyInputReturnsEmptyList() {
    assertTrue(Library.groupStacks(List.of()).isEmpty());
  }

  @Test
  public void groupStacksPairsBurstsWithCoverFirstAndPreservesOrder() {
    String folder = "external_primary/DCIM/Camera/";
    Library.Item b1 = photo("IMG_100_BURST001.jpg", folder, 3000L);
    Library.Item b2Cover = photo("IMG_100_burst002_COVER.JPG", folder, 2000L);
    Library.Item b3 = photo("IMG_100_Burst003.jpg", folder, 1000L);
    Library.Item p1 = photo("PXL_200_BURST-001.jpg", folder, 900L);
    Library.Item p2Cover = photo("PXL_200_BURST-002_cover.jpg", folder, 800L);
    Library.Item notBurstPrefixAtZero = photo("BURST001.jpg", folder, 700L);
    Library.Item notBurstNonDigits = photo("IMG_300_BURST_abc.jpg", folder, 600L);

    List<Library.Stack> stacks =
        Library.groupStacks(
            List.of(b1, b2Cover, b3, p1, p2Cover, notBurstPrefixAtZero, notBurstNonDigits));

    assertEquals(4, stacks.size());

    Library.Stack imgBurst = stacks.get(0);
    assertNull(imgBurst.motion());
    assertEquals(b2Cover, imgBurst.cover());
    assertEquals(List.of(b2Cover, b1, b3), imgBurst.members());

    Library.Stack pxlBurst = stacks.get(1);
    assertNull(pxlBurst.motion());
    assertEquals(p2Cover, pxlBurst.cover());
    assertEquals(List.of(p2Cover, p1), pxlBurst.members());

    assertEquals(List.of(notBurstPrefixAtZero), stacks.get(2).members());
    assertEquals(List.of(notBurstNonDigits), stacks.get(3).members());
  }

  @Test
  public void groupStacksPairsLivePhotosCaseInsensitively() {
    String folder = "external_primary/DCIM/Camera/";
    Library.Item jpgStill = photo("IMG_001.JPG", folder, 5000L);
    Library.Item jpgMov = video("img_001.mov", folder, 5000L);
    Library.Item heicStill = photo("IMG_002.heic", folder, 4000L);
    Library.Item heicMov = video("IMG_002.MOV", folder, 4000L);
    Library.Item heifStill = photo("IMG_003.HeIf", folder, 3500L);
    Library.Item heifMov = video("IMG_003.Mov", folder, 3500L);
    Library.Item jpegStill = photo("IMG_004.jpeg", folder, 3000L);
    Library.Item jpegMov = video("IMG_004.mov", folder, 3000L);
    Library.Item pngStill = photo("IMG_005.png", folder, 2000L);
    Library.Item pngMov = video("IMG_005.mov", folder, 2000L);
    Library.Item mp4Still = photo("IMG_006.jpg", folder, 1000L);
    Library.Item mp4Vid =
        item("IMG_006.mp4", "video/mp4", folder, 1000L, 4096L, 1L, true, 0L);

    List<Library.Stack> stacks =
        Library.groupStacks(
            List.of(
                jpgStill, jpgMov, heicStill, heicMov, heifStill, heifMov, jpegStill, jpegMov,
                pngStill, pngMov, mp4Still, mp4Vid));

    assertEquals(8, stacks.size());

    assertEquals(jpgStill, stacks.get(0).cover());
    assertEquals(jpgMov, stacks.get(0).motion());
    assertEquals(heicStill, stacks.get(1).cover());
    assertEquals(heicMov, stacks.get(1).motion());
    assertEquals(heifStill, stacks.get(2).cover());
    assertEquals(heifMov, stacks.get(2).motion());
    assertEquals(jpegStill, stacks.get(3).cover());
    assertEquals(jpegMov, stacks.get(3).motion());

    // .png does not pair as a Live Photo, nor does .mp4
    assertEquals(pngStill, stacks.get(4).cover());
    assertNull(stacks.get(4).motion());
    assertEquals(pngMov, stacks.get(5).cover());
    assertNull(stacks.get(5).motion());
    assertEquals(mp4Still, stacks.get(6).cover());
    assertNull(stacks.get(6).motion());
    assertEquals(mp4Vid, stacks.get(7).cover());
    assertNull(stacks.get(7).motion());
  }

  @Test
  public void groupStacksIsolatesFoldersForBurstsAndLivePhotos() {
    String folderA = "external_primary/DCIM/TripA/";
    String folderB = "external_primary/DCIM/TripB/";
    Library.Item burstA = photo("IMG_01_BURST001.jpg", folderA, 4000L);
    Library.Item burstB = photo("IMG_01_BURST002.jpg", folderB, 3000L);
    Library.Item stillA = photo("LIVE_99.heic", folderA, 2000L);
    Library.Item movB = video("LIVE_99.mov", folderB, 2000L);

    List<Library.Stack> stacks = Library.groupStacks(List.of(burstA, burstB, stillA, movB));

    assertEquals(4, stacks.size());
    for (Library.Stack stack : stacks) {
      assertEquals(1, stack.members().size());
      assertNull(stack.motion());
    }
  }

  @Test
  public void albumNameExtractsLeafFolder() {
    assertEquals("Camera", Library.albumName("external_primary/DCIM/Camera/"));
    assertEquals("Screenshots", Library.albumName("external_primary/Pictures/Screenshots"));
    assertEquals("DCIM", Library.albumName("external_primary/DCIM///"));
    assertEquals("Downloads", Library.albumName("Downloads"));
    assertEquals("", Library.albumName("/"));
    assertEquals("", Library.albumName(""));
  }

  @Test
  public void formatDurationFormatsSubMinuteMinutesAndHours() {
    assertEquals("", Library.formatDuration(-500L));
    assertEquals("", Library.formatDuration(0L));
    assertEquals("0:01", Library.formatDuration(1L));
    assertEquals("0:01", Library.formatDuration(499L));
    assertEquals("0:01", Library.formatDuration(500L));
    assertEquals("0:01", Library.formatDuration(1499L));
    assertEquals("0:02", Library.formatDuration(1500L));
    assertEquals("0:59", Library.formatDuration(59_499L));
    assertEquals("1:00", Library.formatDuration(59_500L));
    assertEquals("1:05", Library.formatDuration(65_000L));
    assertEquals("1:00:00", Library.formatDuration(3_600_000L));
    assertEquals("1:01:01", Library.formatDuration(3_661_000L));
  }

  @Test
  public void containsIgnoreCaseMatchesSubstringsAndEdgeCases() {
    assertTrue(Library.containsIgnoreCase("", ""));
    assertTrue(Library.containsIgnoreCase("Sunset.jpg", ""));
    assertFalse(Library.containsIgnoreCase("abc", "abcd"));
    assertTrue(Library.containsIgnoreCase("IMG_Sunset_Beach.HEIC", "img_"));
    assertTrue(Library.containsIgnoreCase("IMG_Sunset_Beach.HEIC", "sunset"));
    assertTrue(Library.containsIgnoreCase("IMG_Sunset_Beach.HEIC", "heic"));
    assertFalse(Library.containsIgnoreCase("IMG_Sunset_Beach.HEIC", "mountain"));
  }

  @Test
  public void matchesAppliesFiltersAndSearchesFolderAndAllMembers() {
    String folder = "external_primary/DCIM/Vacation/";
    Library.Item jpgCover = photo("IMG_100_BURST001_COVER.jpg", folder, 3000L);
    Library.Item jpgSecond = photo("IMG_100_BURST002_special.jpg", folder, 2000L);
    Library.Item clip = video("CLIP_001.mp4", folder, 2500L);
    Library.Item jxl =
        item("HDR_001.jxl", "image/jxl", folder, 1000L, 2048L, 1L, false, 0L);

    Library.Stack burstStack = new Library.Stack(List.of(jpgCover, jpgSecond), null);
    Library.Stack videoStack = new Library.Stack(List.of(clip), null);
    Library.Stack jxlStack = new Library.Stack(List.of(jxl), null);

    // Filter 0: all, 1: photos, 2: videos, 3: bursts, 4: jxl
    assertTrue(Library.matches(burstStack, 0, ""));
    assertTrue(Library.matches(burstStack, 1, ""));
    assertFalse(Library.matches(burstStack, 2, ""));
    assertTrue(Library.matches(burstStack, 3, ""));
    assertFalse(Library.matches(burstStack, 4, ""));

    assertTrue(Library.matches(videoStack, 2, ""));
    assertFalse(Library.matches(videoStack, 1, ""));
    assertFalse(Library.matches(videoStack, 3, ""));

    assertTrue(Library.matches(jxlStack, 1, ""));
    assertTrue(Library.matches(jxlStack, 4, ""));

    // Query matching folder name and non-cover burst member name
    assertTrue(Library.matches(jxlStack, 0, "vacation"));
    assertTrue(Library.matches(burstStack, 0, "special"));
    assertFalse(Library.matches(burstStack, 0, "nonexistent"));
  }

  @Test
  public void itemCameraRawSupportsAllRawExtensionsIncludingCr3() {
    String[] rawExts = {
      "dng", "cr2", "nef", "nrw", "arw", "orf", "pef", "srw", "raf", "rw2", "cr3", "CR3", "DNG"
    };
    for (String ext : rawExts) {
      Library.Item raw = photo("sample." + ext, "DCIM/", 1000L);
      assertTrue("Expected raw for ." + ext, raw.cameraRaw());
    }

    String[] nonRawNames = {"photo.jpg", "photo.jpeg", "photo.jxl", "photo.raw", "dng", "bad.a\u0130b"};
    for (String name : nonRawNames) {
      assertFalse("Expected non-raw for " + name, photo(name, "DCIM/", 1000L).cameraRaw());
    }
  }

  @Test
  public void itemJxlMatchesMimeAndExtensions() {
    assertTrue(
        item("no_ext", "image/jxl", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());
    assertTrue(
        item("photo.jxl", "application/octet-stream", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());
    assertTrue(item("PHOTO.JXL", "", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());
    assertTrue(item("photo.jpxl", "", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());
    assertTrue(item("PHOTO.JPXL", "", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());

    assertFalse(item("photo.jpg", "image/jpeg", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());
    assertFalse(item("jxl", "", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());
    assertFalse(item("photo.jxl2", "", "DCIM/", 1L, 1L, 1L, false, 0L).jxl());
  }

  @Test
  public void inferredTrashedAtMillisInfersFromSystemWindowAndClamps() {
    long now = 40L * DAY_MILLIS;

    Library.Item noExpiry = item("a.jpg", "image/jpeg", "DCIM/", 1L, 1L, 1L, false, 0L);
    assertEquals(now, Library.inferredTrashedAtMillis(noExpiry, now));

    long pastTrashedAt = 35L * DAY_MILLIS;
    Library.Item normal =
        item(
            "b.jpg",
            "image/jpeg",
            "DCIM/",
            1L,
            1L,
            1L,
            false,
            pastTrashedAt + SYSTEM_TRASH_WINDOW_MS);
    assertEquals(pastTrashedAt, Library.inferredTrashedAtMillis(normal, now));

    // Expiry > now + 30d clamps down to now
    Library.Item future =
        item("c.jpg", "image/jpeg", "DCIM/", 1L, 1L, 1L, false, now + SYSTEM_TRASH_WINDOW_MS + 5000L);
    assertEquals(now, Library.inferredTrashedAtMillis(future, now));

    // Expiry < 30d clamps up to 0
    Library.Item tinyExpiry = item("d.jpg", "image/jpeg", "DCIM/", 1L, 1L, 1L, false, 1000L);
    assertEquals(0L, Library.inferredTrashedAtMillis(tinyExpiry, now));
  }

  @Test
  public void effectiveExpiryMillisReturnsEarliestActiveExpiry() {
    long seenAt = 10L * DAY_MILLIS;
    Library.Item noSys = item("a.jpg", "image/jpeg", "DCIM/", 1L, 1L, 1L, false, 0L);
    assertEquals(0L, Library.effectiveExpiryMillis(noSys, seenAt, 0));
    assertEquals(0L, Library.effectiveExpiryMillis(noSys, 0L, 7));
    assertEquals(seenAt + 7L * DAY_MILLIS, Library.effectiveExpiryMillis(noSys, seenAt, 7));

    long sysExpiry = 20L * DAY_MILLIS;
    Library.Item withSys = item("b.jpg", "image/jpeg", "DCIM/", 1L, 1L, 1L, false, sysExpiry);
    assertEquals(sysExpiry, Library.effectiveExpiryMillis(withSys, seenAt, 0));
    assertEquals(sysExpiry, Library.effectiveExpiryMillis(withSys, 0L, 7));
    // Retention earlier than system expiry: 10d + 7d = 17d < 20d
    assertEquals(seenAt + 7L * DAY_MILLIS, Library.effectiveExpiryMillis(withSys, seenAt, 7));
    // System expiry earlier than retention: 20d < 10d + 14d = 24d
    assertEquals(sysExpiry, Library.effectiveExpiryMillis(withSys, seenAt, 14));
  }

  @Test
  public void trashOrderSortsNewestTrashedFirstWithTieBreakers() {
    // trashSortTimestamp: expires - 30d (if expires > 0), else modified * 1000 (if modified > 0), else time
    Library.Item latestByExpiry =
        item("e.jpg", "image/jpeg", "DCIM/", 100L, 10L, 1L, false, SYSTEM_TRASH_WINDOW_MS + 9000L);
    Library.Item tieExpiryWins =
        item("z.jpg", "image/jpeg", "DCIM/", 100L, 10L, 5L, false, SYSTEM_TRASH_WINDOW_MS + 5000L);
    Library.Item tieModified =
        item("m.jpg", "image/jpeg", "DCIM/", 200L, 10L, 5L, false, 0L);
    Library.Item fallbackTimeA =
        item("a.jpg", "image/jpeg", "DCIM/", 3000L, 10L, 0L, false, 0L);
    Library.Item fallbackTimeB =
        item("b.jpg", "image/jpeg", "DCIM/", 3000L, 10L, 0L, false, 0L);

    List<Library.Item> items =
        new ArrayList<>(
            List.of(fallbackTimeB, tieModified, latestByExpiry, fallbackTimeA, tieExpiryWins));
    items.sort(Library.TRASH_ORDER);

    assertEquals(
        List.of(latestByExpiry, tieExpiryWins, tieModified, fallbackTimeA, fallbackTimeB), items);
  }

  @Test
  public void stackComparatorSortsByNewestOldestNameAndSize() {
    Library.Stack alphaSmallOld =
        new Library.Stack(
            List.of(item("alpha.jpg", "image/jpeg", "DCIM/", 1000L, 100L, 1L, false, 0L)), null);
    Library.Stack bravoLargeMid =
        new Library.Stack(
            List.of(item("Bravo.jpg", "image/jpeg", "DCIM/", 2000L, 500L, 2L, false, 0L)), null);
    Library.Stack charlieMidOld =
        new Library.Stack(
            List.of(item("charlie.jpg", "image/jpeg", "DCIM/", 1000L, 300L, 1L, false, 0L)), null);

    List<Library.Stack> newest = new ArrayList<>(List.of(charlieMidOld, alphaSmallOld, bravoLargeMid));
    newest.sort(Library.stackComparator(GallerySettings.SORT_NEWEST));
    assertEquals(List.of(bravoLargeMid, alphaSmallOld, charlieMidOld), newest);

    List<Library.Stack> oldest = new ArrayList<>(List.of(bravoLargeMid, charlieMidOld, alphaSmallOld));
    oldest.sort(Library.stackComparator(GallerySettings.SORT_OLDEST));
    assertEquals(List.of(alphaSmallOld, charlieMidOld, bravoLargeMid), oldest);

    List<Library.Stack> byName = new ArrayList<>(List.of(charlieMidOld, bravoLargeMid, alphaSmallOld));
    byName.sort(Library.stackComparator(GallerySettings.SORT_NAME));
    assertEquals(List.of(alphaSmallOld, bravoLargeMid, charlieMidOld), byName);

    List<Library.Stack> bySize = new ArrayList<>(List.of(alphaSmallOld, charlieMidOld, bravoLargeMid));
    bySize.sort(Library.stackComparator(GallerySettings.SORT_SIZE));
    assertEquals(List.of(bravoLargeMid, charlieMidOld, alphaSmallOld), bySize);
  }

  @Test
  public void groupStacksRequiresSeparatorBeforeBurstAndResortsPromotedCover() {
    String folder = "external_primary/DCIM/Camera/";
    Library.Item sunburst1 = photo("sunburst001.jpg", folder, 5000L);
    Library.Item sunburst2 = photo("sunburst002.jpg", folder, 4000L);
    Library.Item frame1 = photo("IMG_9_BURST001.jpg", folder, 3000L);
    Library.Item middle = photo("IMG_other.jpg", folder, 2500L);
    Library.Item cover = photo("IMG_9_BURST002_COVER.jpg", folder, 2000L);

    List<Library.Stack> stacks =
        Library.groupStacks(List.of(sunburst1, sunburst2, frame1, middle, cover));

    // sunburst001 and sunburst002 must stay separate; promoted older cover must sort after middle
    assertEquals(4, stacks.size());
    assertEquals(sunburst1, stacks.get(0).cover());
    assertEquals(sunburst2, stacks.get(1).cover());
    assertEquals(middle, stacks.get(2).cover());
    assertEquals(cover, stacks.get(3).cover());
    assertEquals(List.of(cover, frame1), stacks.get(3).members());
  }

  @Test
  public void shouldSkipTreeDirFiltersCacheAndTrashDirectoriesOnly() {
    assertTrue(Library.shouldSkipTreeDir(".thumbnails"));
    assertTrue(Library.shouldSkipTreeDir(".Thumbnails"));
    assertTrue(Library.shouldSkipTreeDir(".Trash"));
    assertTrue(Library.shouldSkipTreeDir(".Trash-1000"));
    assertTrue(Library.shouldSkipTreeDir(".trashed-123"));
    assertFalse(Library.shouldSkipTreeDir("Camera"));
    assertFalse(Library.shouldSkipTreeDir(".hidden-photos"));
    assertFalse(Library.shouldSkipTreeDir(""));
    assertFalse(Library.shouldSkipTreeDir(null));
  }

  @Test
  public void matchesSupportsMultiTokenAndDateQueriesAndIgnoresInternalVolumePrefix() {
    long july2024 =
        java.time.LocalDate.of(2024, 7, 15)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli();
    Library.Item photo =
        item(
            "Sunset_Beach.jxl",
            "image/jxl",
            "external_primary/DCIM/Vacation/",
            july2024,
            4096L,
            july2024 / 1000L,
            false,
            0L);
    Library.Stack stack = new Library.Stack(List.of(photo), null);

    assertTrue(Library.matches(stack, 0, "vacation beach"));
    assertTrue(Library.matches(stack, 0, "2024 vacation"));
    assertTrue(Library.matches(stack, 0, "july 2024"));
    assertTrue(Library.matches(stack, 0, "jul sunset"));
    assertTrue(Library.matches(stack, 0, "2024-07"));
    assertTrue(Library.matches(stack, 0, "2024-07-15"));
    assertFalse(Library.matches(stack, 0, "2023 vacation"));
    assertFalse(Library.matches(stack, 0, "august"));
    assertFalse(Library.matches(stack, 0, "external_primary"));
  }

  @Test
  public void parentFolderNameExtractsDisambiguatingParent() {
    assertEquals("DCIM", Library.parentFolderName("external_primary/DCIM/Camera/"));
    assertEquals("Pictures", Library.parentFolderName("external_primary/Pictures/Camera/"));
    assertEquals("", Library.parentFolderName("external_primary/Camera/"));
    assertEquals("Photos", Library.parentFolderName("sd01/Photos/Camera/"));
    assertEquals("", Library.parentFolderName("Downloads"));
    assertEquals("", Library.parentFolderName(""));
  }

  @Test
  public void resolveMediaStoreDocumentMetadataReadsDateTakenModifiedAndRelativePath() {
    Library.MediaDocumentMetadata full =
        Library.resolveMediaStoreDocumentMetadata(
            "media",
            "external_primary",
            "Pictures/Rosper/",
            1_720_000_000_000L,
            1_720_000_005L,
            999L);
    assertEquals(1_720_000_000_000L, full.time());
    assertEquals(1_720_000_005L, full.modified());
    assertEquals("external_primary/Pictures/Rosper/", full.folder());
    assertEquals("Rosper", Library.albumName(full.folder()));

    // Missing datetaken falls back to date_modified * 1000; missing volume defaults to
    // external_primary; missing trailing slash is normalized.
    Library.MediaDocumentMetadata noTaken =
        Library.resolveMediaStoreDocumentMetadata(
            "media", null, "DCIM/Camera", 0L, 1_720_000_005L, 999L);
    assertEquals(1_720_000_005_000L, noTaken.time());
    assertEquals(1_720_000_005L, noTaken.modified());
    assertEquals("external_primary/DCIM/Camera/", noTaken.folder());

    // Missing relative_path and MediaStore timestamps fall back gracefully.
    Library.MediaDocumentMetadata fallback =
        Library.resolveMediaStoreDocumentMetadata("media", "external_primary", "", 0L, 0L, 12345L);
    assertEquals(12345L, fallback.time());
    assertEquals(12345L, fallback.modified());
    assertEquals("media/Opened files/", fallback.folder());
  }

  @Test
  public void originalContentUriGatesByAuthorityPermissionPickerAndFallsBackOnErrors() {
    assertNull(Library.originalContentUri(null, null));

    int[] invocations = {0};
    String mediaUri = "content://media/external_primary/images/media/42";
    String origUri = mediaUri + "?requireOriginal=1";
    List<String> mediaPath = List.of("external_primary", "images", "media", "42");

    // Granted + MediaStore -> transforms URI.
    assertEquals(
        origUri,
        Library.resolveOriginalUri(
            mediaUri,
            "media",
            mediaPath,
            false,
            true,
            u -> {
              invocations[0]++;
              return origUri;
            }));
    assertEquals(1, invocations[0]);

    // Already wrapped with requireOriginal -> returns as-is without re-wrapping.
    assertEquals(
        origUri,
        Library.resolveOriginalUri(
            origUri,
            "media",
            mediaPath,
            true,
            true,
            u -> {
              invocations[0]++;
              return origUri;
            }));
    assertEquals(1, invocations[0]);

    // Android 13-17 Photo Picker URIs share "media" authority -> skip setRequireOriginal.
    String pickerUri = "content://media/picker/0/com.android.providers.media.photopicker/media/42";
    assertEquals(
        pickerUri,
        Library.resolveOriginalUri(
            pickerUri,
            "media",
            List.of("picker", "0", "com.android.providers.media.photopicker", "media", "42"),
            false,
            true,
            u -> {
              invocations[0]++;
              return origUri;
            }));
    String pickerGetContentUri =
        "content://media/picker_get_content/0/com.android.providers.media.photopicker/media/42";
    assertEquals(
        pickerGetContentUri,
        Library.resolveOriginalUri(
            pickerGetContentUri,
            "media",
            List.of(
                "picker_get_content",
                "0",
                "com.android.providers.media.photopicker",
                "media",
                "42"),
            false,
            true,
            u -> {
              invocations[0]++;
              return origUri;
            }));
    assertEquals(1, invocations[0]);

    // Permission denied -> returns original without calling setRequireOriginal.
    assertEquals(
        mediaUri,
        Library.resolveOriginalUri(
            mediaUri,
            "media",
            mediaPath,
            false,
            false,
            u -> {
              invocations[0]++;
              return origUri;
            }));
    assertEquals(1, invocations[0]);

    // Non-MediaStore authority (SAF) -> returns original without calling setRequireOriginal.
    String safUri = "content://com.android.externalstorage.documents/document/primary:DCIM/a.jpg";
    assertEquals(
        safUri,
        Library.resolveOriginalUri(
            safUri,
            "com.android.externalstorage.documents",
            List.of("document", "primary:DCIM/a.jpg"),
            false,
            true,
            u -> {
              invocations[0]++;
              return origUri;
            }));
    assertEquals(1, invocations[0]);

    // Graceful fallback on SecurityException, UnsupportedOperationException,
    // IllegalArgumentException, or null return.
    assertEquals(
        mediaUri,
        Library.resolveOriginalUri(
            mediaUri,
            "media",
            mediaPath,
            false,
            true,
            u -> {
              throw new SecurityException("denied");
            }));
    assertEquals(
        mediaUri,
        Library.resolveOriginalUri(
            mediaUri,
            "media",
            mediaPath,
            false,
            true,
            u -> {
              throw new UnsupportedOperationException("unsupported");
            }));
    assertEquals(
        mediaUri,
        Library.resolveOriginalUri(
            mediaUri,
            "media",
            mediaPath,
            false,
            true,
            u -> {
              throw new IllegalArgumentException("unsupported media uri");
            }));
    assertEquals(
        mediaUri, Library.resolveOriginalUri(mediaUri, "media", mediaPath, false, true, u -> null));
  }

  @Test
  public void matchesDateTokenEarlyExitsForNonDateTokensAndMatchesValidDates() {
    // Non-date words and malformed numeric tokens must be rejected by fast early-exit.
    String[] nonDateTokens = {
      null,
      "",
      "ma",
      "sunset",
      "vacation",
      "camera",
      "marshmallow",
      "jxl",
      "123",
      "0042",
      "1234",
      "4096",
      "20245",
      "2024-",
      "2024-7",
      "2024-00",
      "2024-13",
      "2024/07",
      "2024-07-",
      "2024-07-00",
      "2024-07-32",
      "2024-07-151",
      "20a4"
    };
    for (String token : nonDateTokens) {
      assertFalse("Expected non-date token: " + token, Library.isPossibleDateToken(token));
    }

    // Plausible year, ISO-date, and month-name prefixes pass the fast prefilter.
    String[] plausibleTokens = {
      "1970", "2024", "2024-07", "2024-07-15", "jan", "january", "may", "jul", "july", "sept",
      "september", "dec", "december"
    };
    for (String token : plausibleTokens) {
      assertTrue("Expected plausible date token: " + token, Library.isPossibleDateToken(token));
    }

    long july2024 =
        java.time.LocalDate.of(2024, 7, 15)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli();
    assertTrue(Library.matchesDateToken(july2024, "2024"));
    assertTrue(Library.matchesDateToken(july2024, "2024-07"));
    assertTrue(Library.matchesDateToken(july2024, "2024-07-15"));
    assertTrue(Library.matchesDateToken(july2024, "jul"));
    assertTrue(Library.matchesDateToken(july2024, "july"));
    assertFalse(Library.matchesDateToken(july2024, "2023"));
    assertFalse(Library.matchesDateToken(july2024, "2024-08"));
    assertFalse(Library.matchesDateToken(july2024, "2024-07-16"));
    assertFalse(Library.matchesDateToken(july2024, "jun"));
    assertFalse(Library.matchesDateToken(july2024, "sunset"));
    assertFalse(Library.matchesDateToken(0L, "2024"));
    assertFalse(Library.matchesDateToken(-100L, "july"));
  }

  @Test
  public void mediaPermissionsIncludeAccessMediaLocationAcrossApiLevels() {
    assertArrayEquals(
        new String[] {
          android.Manifest.permission.READ_EXTERNAL_STORAGE,
          android.Manifest.permission.ACCESS_MEDIA_LOCATION
        },
        MainActivity.mediaPermissions(29));
    assertArrayEquals(
        new String[] {
          android.Manifest.permission.READ_EXTERNAL_STORAGE,
          android.Manifest.permission.ACCESS_MEDIA_LOCATION
        },
        MainActivity.mediaPermissions(32));
    assertArrayEquals(
        new String[] {
          android.Manifest.permission.READ_MEDIA_IMAGES,
          android.Manifest.permission.READ_MEDIA_VIDEO,
          android.Manifest.permission.ACCESS_MEDIA_LOCATION
        },
        MainActivity.mediaPermissions(33));
    assertArrayEquals(
        new String[] {
          android.Manifest.permission.READ_MEDIA_IMAGES,
          android.Manifest.permission.READ_MEDIA_VIDEO,
          android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
          android.Manifest.permission.ACCESS_MEDIA_LOCATION
        },
        MainActivity.mediaPermissions(34));
    assertArrayEquals(
        new String[] {
          android.Manifest.permission.READ_MEDIA_IMAGES,
          android.Manifest.permission.READ_MEDIA_VIDEO,
          android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
          android.Manifest.permission.ACCESS_MEDIA_LOCATION
        },
        MainActivity.mediaPermissions(35));
  }
}
