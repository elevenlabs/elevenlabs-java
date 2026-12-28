package com.elevenlabs.api.wif;

import java.util.function.Function;

/** Environment lookups for WIF; tests replace {@link #lookup}, since a JVM cannot change its own environment. */
final class Env {

  static volatile Function<String, String> lookup = System::getenv;

  private Env() {}

  /** The variable's value, or null when it is unset or empty. */
  static String get(String name) {
    String value = lookup.apply(name);
    return value == null || value.isEmpty() ? null : value;
  }

  /** The variable's value as set, empty included; null when unset. */
  static String raw(String name) {
    return lookup.apply(name);
  }

  static String getOr(String name, String fallback) {
    String value = get(name);
    return value != null ? value : fallback;
  }
}
