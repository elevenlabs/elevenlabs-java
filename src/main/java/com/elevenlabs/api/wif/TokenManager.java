package com.elevenlabs.api.wif;

import com.elevenlabs.api.core.Logger;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Holds one client's access token in memory and refreshes it lazily. Safe for concurrent use. */
final class TokenManager {

  static final double MAX_REFRESH_MARGIN = 300.0;
  static final double HARD_FLOOR = 10.0;
  private static final long CANCEL_POLL_MS = 50;

  /** Runs refreshes, so a caller that gives up never cancels the refresh the others share. */
  private static final Executor REFRESHES = Executors.newCachedThreadPool(runnable -> {
    Thread thread = new Thread(runnable, "elevenlabs-wif-refresh");
    thread.setDaemon(true);
    return thread;
  });

  private final Exchanger exchanger;
  private final Logger logger;
  private final AtomicBoolean testClockWarned = new AtomicBoolean();

  private String token;
  private double expiresAt;
  private double lifetime;
  /** The refresh every caller that needs a token waits on; completes with its error, or null. */
  private CompletableFuture<WorkloadIdentityException> flight;

  TokenManager(Exchanger exchanger, Logger logger) {
    this.exchanger = exchanger;
    this.logger = logger;
  }

  private static final class Current {

    final String token;
    final double remaining;

    Current(String token, double remaining) {
      this.token = token;
      this.remaining = remaining;
    }
  }

  /**
   * A token, refreshed inside the refresh margin. Every caller waits on the one in-flight refresh; {@code
   * cancelled} ends only this caller's wait (the call was cancelled or timed out), never the shared refresh.
   */
  String get(BooleanSupplier cancelled) throws IOException {
    while (true) {
      CompletableFuture<WorkloadIdentityException> f;
      synchronized (this) {
        Current current = current();
        if (current.token != null && current.remaining >= Math.max(margin(), HARD_FLOOR)) {
          return current.token;
        }
        if (flight == null) {
          flight = new CompletableFuture<>();
          CompletableFuture<WorkloadIdentityException> started = flight;
          REFRESHES.execute(() -> refresh(started));
        }
        f = flight;
      }
      WorkloadIdentityException error = await(f, cancelled);
      Current current;
      synchronized (this) {
        current = current();
      }
      if (error == null) {
        // Any unexpired token right after a refresh, even one shorter than the margin or floor; it is gone only
        // if another call dropped it after a 401 meanwhile, and then we go again.
        if (current.token != null && current.remaining > 0) {
          return current.token;
        }
        continue;
      }
      if (current.token != null && current.remaining > HARD_FLOOR) {
        return current.token; // Soft failure: the old token is still good for a while.
      }
      throw error;
    }
  }

  private static WorkloadIdentityException await(
    CompletableFuture<WorkloadIdentityException> f,
    BooleanSupplier cancelled
  ) throws IOException {
    while (true) {
      if (cancelled.getAsBoolean()) {
        throw new IOException("Canceled");
      }
      try {
        return f.get(CANCEL_POLL_MS, TimeUnit.MILLISECONDS);
      } catch (TimeoutException e) {
        // poll the cancellation again
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("interrupted while waiting for a WIF token");
      } catch (ExecutionException e) {
        throw new IllegalStateException(e.getCause()); // refresh() always completes normally
      }
    }
  }

  /** Drops the cached token, but only if it is still the one that was rejected. */
  synchronized void invalidate(String rejected) {
    if (rejected != null && rejected.equals(token)) {
      token = null;
    }
  }

  /** Called with the lock held. */
  private Current current() {
    if (token == null) {
      return new Current(null, 0);
    }
    return new Current(token, expiresAt - now());
  }

  private double now() {
    if (WifClock.testClockActive() && testClockWarned.compareAndSet(false, true)) {
      logger.warn(
        "ElevenLabs WIF test clock active: token expiry follows " + WifClock.TEST_CLOCK_ENV + ", not real time"
      );
    }
    return WifClock.now();
  }

  private double margin() {
    return Math.min(MAX_REFRESH_MARGIN, lifetime / 2);
  }

  private void refresh(CompletableFuture<WorkloadIdentityException> f) {
    WorkloadIdentityException error = null;
    try {
      Exchanger.Result result = exchanger.exchange();
      synchronized (this) {
        token = result.accessToken;
        expiresAt = result.sentAt + result.expiresIn;
        lifetime = result.expiresIn;
      }
      logger.debug(
        "ElevenLabs WIF exchange succeeded: scope=" + result.scope + " expires_in=" + (long) result.expiresIn
      );
    } catch (WorkloadIdentityException e) {
      error = e;
    } catch (RuntimeException e) {
      error = WorkloadIdentityException.exchangeUnavailable("unexpected " + e.getClass().getSimpleName());
    }
    if (error != null) {
      try {
        synchronized (this) {
          Current current = current();
          if (current.token != null && current.remaining > HARD_FLOOR) {
            logger.warn(
              "ElevenLabs WIF token refresh failed (" + error.category().value() + "); using the current token"
            );
          }
        }
      } catch (WorkloadIdentityException clockError) {
        // the caller reads the clock again and reports it
      }
    }
    synchronized (this) {
      flight = null;
    }
    f.complete(error);
  }
}
