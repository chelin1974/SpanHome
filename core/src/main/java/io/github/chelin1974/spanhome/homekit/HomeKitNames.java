package io.github.chelin1974.spanhome.homekit;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Accessory names and firmware strings HomeKit will accept.
 *
 * <p>Recent iOS versions reject accessory names that do not start and end with a letter or
 * number, or that contain characters outside letters, numbers, spaces, apostrophes, periods,
 * commas and hyphens. The device's own app lets you name things freely, so names are
 * cleaned here.
 */
public final class HomeKitNames {

  private HomeKitNames() {}

  public static String clean(final String raw, final String fallback) {
    // Curly quotes are common in names typed on a phone ("Maya’s Room"); HomeKit only takes '.
    String cleaned = raw == null ? "" : raw.replaceAll("[\u2018\u2019\u02BC]", "'");
    cleaned = cleaned.replaceAll("[^\\p{L}\\p{N} '.,\\-]", " ");
    cleaned = cleaned.replaceAll("\\s+", " ");
    cleaned = cleaned.replaceAll("^[^\\p{L}\\p{N}]+", "").replaceAll("[^\\p{L}\\p{N}]+$", "");
    if (cleaned.length() > 64) {
      cleaned = cleaned.substring(0, 64).replaceAll("[^\\p{L}\\p{N}]+$", "");
    }
    return cleaned.isEmpty() ? fallback : cleaned;
  }

  /** Makes {@code name} unique among {@code taken} by appending " 2", " 3", ... */
  public static String unique(final String name, final Collection<String> taken) {
    final var lower = new HashSet<String>();
    taken.forEach(t -> lower.add(t.toLowerCase(Locale.ROOT)));
    if (!lower.contains(name.toLowerCase(Locale.ROOT))) {
      return name;
    }
    for (var n = 2; ; n++) {
      final var candidate = name + " " + n;
      if (!lower.contains(candidate.toLowerCase(Locale.ROOT))) {
        return candidate;
      }
    }
  }

  /**
   * HomeKit wants a firmware revision of the form {@code x.y.z}, and devices rarely oblige.
   *
   * <p>This keeps the first three runs of digits in whatever the device reports, padding with
   * zeros when there are fewer than three: {@code v2.4.17-b3} becomes {@code 2.4.17}, and
   * {@code spanos3/r202633/04} becomes {@code 3.202633.4}. Each part is read as a number, so
   * leading zeros are dropped - {@code 04} becomes {@code 4}. A null string, or one with no
   * digits in it at all, falls back to {@code 1.0.0}.
   */
  public static String firmware(final String raw) {
    if (raw == null) {
      return "1.0.0";
    }
    final var digits = raw.replaceAll("[^0-9]+", " ").trim().split(" ");
    if (digits.length == 0 || digits[0].isEmpty()) {
      return "1.0.0";
    }
    final var version = new StringBuilder();
    for (var i = 0; i < 3; i++) {
      if (i > 0) {
        version.append('.');
      }
      version.append(i < digits.length ? Long.parseLong(digits[i]) : 0);
    }
    return version.toString();
  }
}
