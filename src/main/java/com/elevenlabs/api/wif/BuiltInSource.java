package com.elevenlabs.api.wif;

/**
 * A source whose requests carry their own timeouts, so it runs without the custom-source cap: AWS chains up to
 * four requests, which a single cap could cut off while still healthy.
 */
abstract class BuiltInSource implements TokenSource {

  /** Names the source in errors. */
  abstract String describe();

  /** The source with the pool as audience when it has none; this one when it needs no audience. */
  BuiltInSource withDefaultAudience(String pool) {
    return this;
  }

  /** Throws a {@link WorkloadIdentityException} on failure. */
  abstract String fetch();

  @Override
  public final String token() {
    return fetch();
  }
}
