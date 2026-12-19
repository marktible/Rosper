package dev.rosper.gallery;

import static org.junit.Assert.*;

import org.junit.Test;

public class TrashRetentionTest {
  private static final long DAY_MILLIS = TrashRetention.DAY_MILLIS;

  @Test
  public void nextExpiryPhraseReturnsEmptyForNonPositiveExpiry() {
    long now = 1_700_000_000_000L;
    assertEquals("", TrashRetention.nextExpiryPhrase(-1000L, now));
    assertEquals("", TrashRetention.nextExpiryPhrase(-1L, now));
    assertEquals("", TrashRetention.nextExpiryPhrase(0L, now));
  }

  @Test
  public void nextExpiryPhraseFormatsTodayWithinTwentyFourHours() {
    long now = 1_700_000_000_000L;
    assertEquals("Next expiry today", TrashRetention.nextExpiryPhrase(now - 5_000L, now));
    assertEquals("Next expiry today", TrashRetention.nextExpiryPhrase(now, now));
    assertEquals("Next expiry today", TrashRetention.nextExpiryPhrase(now + 1L, now));
    assertEquals("Next expiry today", TrashRetention.nextExpiryPhrase(now + DAY_MILLIS - 1L, now));
  }

  @Test
  public void nextExpiryPhraseFormatsSingularAndPluralDays() {
    long now = 1_700_000_000_000L;
    assertEquals("Next expiry in 1 day", TrashRetention.nextExpiryPhrase(now + DAY_MILLIS, now));
    assertEquals(
        "Next expiry in 1 day", TrashRetention.nextExpiryPhrase(now + 2L * DAY_MILLIS - 1L, now));
    assertEquals(
        "Next expiry in 2 days", TrashRetention.nextExpiryPhrase(now + 2L * DAY_MILLIS, now));
    assertEquals(
        "Next expiry in 7 days", TrashRetention.nextExpiryPhrase(now + 7L * DAY_MILLIS, now));
    assertEquals(
        "Next expiry in 30 days", TrashRetention.nextExpiryPhrase(now + 30L * DAY_MILLIS, now));
  }

  @Test
  public void snapshotComputesShortExpiryAndUrgencyWithoutLocking() {
    long now = 100L * DAY_MILLIS;
    var snap = new TrashRetention.Snapshot(java.util.Map.of("", now - 2L * DAY_MILLIS), 7, now);
    var inFiveDays =
        new Library.Item(null, "a.jpg", "image/jpeg", "DCIM/", 0L, 100L, 0L, false, 0L);
    assertEquals("5d", snap.shortExpiry(inFiveDays));
    assertFalse(snap.isUrgent(inFiveDays));

    var urgentItem =
        new Library.Item(
            null, "b.jpg", "image/jpeg", "DCIM/", 0L, 100L, 0L, false, now + 2L * DAY_MILLIS);
    assertEquals("2d", snap.shortExpiry(urgentItem));
    assertTrue(snap.isUrgent(urgentItem));

    var todayItem =
        new Library.Item(
            null, "c.jpg", "image/jpeg", "DCIM/", 0L, 100L, 0L, false, now + 12L * 3600_000L);
    assertEquals("<1d", snap.shortExpiry(todayItem));
    assertTrue(snap.isUrgent(todayItem));

    var expiredItem =
        new Library.Item(null, "d.jpg", "image/jpeg", "DCIM/", 0L, 100L, 0L, false, now - 1000L);
    assertEquals("Expired", snap.shortExpiry(expiredItem));
    assertTrue(snap.isUrgent(expiredItem));
  }

  private static java.util.List<String> pathSegments(java.net.URI uri) {
    String path = uri.getPath();
    if (path == null || path.isEmpty() || "/".equals(path)) return java.util.List.of();
    String trimmed = path.startsWith("/") ? path.substring(1) : path;
    return java.util.Arrays.asList(trimmed.split("/"));
  }

  @Test
  public void isMediaStoreFileUriAndTrashManagedUriClassifyPathsAccurately() {
    assertTrue(
        TrashRetention.isMediaStoreFileUri(
            "media", java.util.List.of("external_primary", "file", "42")));
    assertTrue(
        TrashRetention.isMediaStoreFileUri("media", java.util.List.of("sd01", "file", "99")));
    assertFalse(
        TrashRetention.isMediaStoreFileUri(
            "media", java.util.List.of("external_primary", "images", "media", "42")));
    assertFalse(
        TrashRetention.isMediaStoreFileUri(
            "media", java.util.List.of("external_primary", "video", "media", "43")));
    assertFalse(
        TrashRetention.isMediaStoreFileUri("media", java.util.List.of("external_primary", "file")));
    assertFalse(
        TrashRetention.isMediaStoreFileUri(
            "media", java.util.List.of("external_primary", "file", "")));
    assertFalse(
        TrashRetention.isMediaStoreFileUri("media", java.util.List.of("", "file", "42")));
    assertFalse(
        TrashRetention.isMediaStoreFileUri(
            "com.android.externalstorage.documents",
            java.util.List.of("document", "primary:DCIM/a.jxl")));
    assertFalse(TrashRetention.isMediaStoreFileUri(null, java.util.List.of("external", "file", "1")));
    assertFalse(TrashRetention.isMediaStoreFileUri("media", null));
    assertFalse(TrashRetention.isMediaStoreFileUri(null));

    assertTrue(
        TrashRetention.isTrashManagedUri(
            "media", java.util.List.of("external_primary", "images", "media", "1")));
    assertTrue(
        TrashRetention.isTrashManagedUri(
            "media", java.util.List.of("external_primary", "video", "media", "2")));
    assertTrue(
        TrashRetention.isTrashManagedUri(
            "media", java.util.List.of("external_primary", "file", "3")));
    assertFalse(
        TrashRetention.isTrashManagedUri(
            "media", java.util.List.of("picker", "0", "com.android.providers.media", "media", "4")));
    assertFalse(
        TrashRetention.isTrashManagedUri(
            "com.android.externalstorage.documents",
            java.util.List.of("document", "primary:DCIM/a.jxl")));
    assertFalse(TrashRetention.isTrashManagedUri(null));
  }

  @Test
  public void partitionUrisSeparatesPhotoVideoFromFilesAndSafDeduplicatingAndSkippingNulls() {
    String imgPrimary = "content://media/external_primary/images/media/10";
    String vidPrimary = "content://media/external_primary/video/media/11";
    String imgSd = "content://media/0123-4567/images/media/12";
    String jxlFilePrimary = "content://media/external_primary/file/20";
    String jpxlFileSd = "content://media/0123-4567/file/21";
    String safDoc = "content://com.android.externalstorage.documents/document/primary:DCIM/a.jxl";
    String pickerUri =
        "content://media/picker/0/com.android.providers.media.photopicker/media/30";

    var input =
        new java.util.ArrayList<String>(
            java.util.Arrays.asList(
                null,
                imgPrimary,
                jxlFilePrimary,
                vidPrimary,
                imgPrimary,
                safDoc,
                null,
                jpxlFileSd,
                jxlFilePrimary,
                imgSd,
                pickerUri));

    TrashRetention.UriPartition<String> part =
        TrashRetention.partitionUris(
            input,
            raw -> {
              java.net.URI u = java.net.URI.create(raw);
              return Library.isPhotoOrVideoUri(u.getAuthority(), pathSegments(u));
            });

    assertFalse(part.isEmpty());
    assertEquals(java.util.List.of(imgPrimary, vidPrimary, imgSd), part.mediaUris());
    assertEquals(
        java.util.List.of(jxlFilePrimary, safDoc, jpxlFileSd, pickerUri), part.fileUris());

    TrashRetention.UriPartition<String> empty =
        TrashRetention.partitionUris(null, s -> true);
    assertTrue(empty.isEmpty());
    assertTrue(empty.mediaUris().isEmpty());
    assertTrue(empty.fileUris().isEmpty());

    TrashRetention.UriPartition<String> onlyNulls =
        TrashRetention.partitionUris(java.util.Arrays.asList(null, null), s -> true);
    assertTrue(onlyNulls.isEmpty());

    TrashRetention.UriPartition<String> mediaOnly =
        TrashRetention.partitionUris(
            java.util.List.of(imgPrimary, vidPrimary),
            raw -> {
              java.net.URI u = java.net.URI.create(raw);
              return Library.isPhotoOrVideoUri(u.getAuthority(), pathSegments(u));
            });
    assertEquals(java.util.List.of(imgPrimary, vidPrimary), mediaOnly.mediaUris());
    assertTrue(mediaOnly.fileUris().isEmpty());

    TrashRetention.UriPartition<String> filesOnly =
        TrashRetention.partitionUris(
            java.util.List.of(jxlFilePrimary, jpxlFileSd),
            raw -> {
              java.net.URI u = java.net.URI.create(raw);
              return Library.isPhotoOrVideoUri(u.getAuthority(), pathSegments(u));
            });
    assertTrue(filesOnly.mediaUris().isEmpty());
    assertEquals(java.util.List.of(jxlFilePrimary, jpxlFileSd), filesOnly.fileUris());
  }
}
