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
}
