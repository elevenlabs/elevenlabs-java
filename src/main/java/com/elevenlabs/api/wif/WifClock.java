package com.elevenlabs.api.wif;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.function.LongSupplier;

/**
 * Seconds on the WIF clock, or the test clock file when ELEVENLABS_TEST_CLOCK_PATH is set. Time since a baseline is
 * the larger of the monotonic and wall-clock times since it: the monotonic clock stops while the host is suspended,
 * and the wall clock can be set back, so either alone could make a token look younger. Measuring from a baseline,
 * not from the last reading, keeps the wall clock's millisecond rounding from adding up on frequent reads.
 */
final class WifClock {

  static final String TEST_CLOCK_ENV = "ELEVENLABS_TEST_CLOCK_PATH";

  // Tests replace these.
  static volatile LongSupplier nanoTime = System::nanoTime;
  static volatile LongSupplier wallMillis = System::currentTimeMillis;

  /** The clocks may disagree by this much before the baseline moves: a suspend, or the wall clock was set. */
  static final double RESYNC_SECONDS = 1.0;

  private static boolean started;
  private static double baseMonotonic;
  private static double baseWall;
  private static double baseValue;
  private static double lastValue;

  private WifClock() {}

  static boolean testClockActive() {
    return Env.get(TEST_CLOCK_ENV) != null;
  }

  static double now() {
    String path = Env.get(TEST_CLOCK_ENV);
    if (path == null) {
      return suspendAwareNow();
    }
    String text;
    try {
      text = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8).trim();
    } catch (IOException | RuntimeException e) {
      throw WorkloadIdentityException.configInvalid("test clock " + path + " is unreadable (" + Files2.reason(e) + ")");
    }
    try {
      double value = Double.parseDouble(text);
      if (Double.isNaN(value) || Double.isInfinite(value)) {
        throw new NumberFormatException();
      }
      return value;
    } catch (NumberFormatException e) {
      throw WorkloadIdentityException.configInvalid("test clock " + path + " is not a number");
    }
  }

  static synchronized double suspendAwareNow() {
    double monotonic = nanoTime.getAsLong() / 1e9;
    double wall = wallMillis.getAsLong() / 1e3;
    if (!started) {
      started = true;
      baseMonotonic = monotonic;
      baseWall = wall;
      baseValue = monotonic;
      lastValue = monotonic;
      return monotonic;
    }
    double sinceMonotonic = monotonic - baseMonotonic;
    double sinceWall = wall - baseWall;
    double value = Math.max(baseValue + Math.max(Math.max(sinceMonotonic, sinceWall), 0), lastValue);
    if (Math.abs(sinceWall - sinceMonotonic) > RESYNC_SECONDS) {
      baseMonotonic = monotonic;
      baseWall = wall;
      baseValue = value;
    }
    lastValue = value;
    return value;
  }

  /** Forgets the last reading; tests only. */
  static synchronized void reset() {
    started = false;
  }
}
