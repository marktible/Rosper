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
}
