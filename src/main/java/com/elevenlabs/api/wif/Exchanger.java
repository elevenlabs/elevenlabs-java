package com.elevenlabs.api.wif;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** POSTs to /v1/oidc/token with the spec's retries. Safe for concurrent use. */
final class Exchanger {

  static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:token-exchange";
  static final String SUBJECT_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:jwt";
  static final long EXCHANGE_TIMEOUT_MS = 10_000;
  static final long MAX_RETRY_AFTER_MS = 10_000;
  static final double JITTER = 0.2;
  static final int MAX_EXCHANGE_BODY = 1 << 20;
  static final long[] TRANSIENT_WAITS_MS = { 500, 1_000 };
  static final long[] RATE_LIMIT_WAITS_MS = { 1_000, 2_000, 4_000 };

  /** Runs custom sources, so one that never returns costs a thread, not the refresh. */
  private static final ExecutorService SOURCES = Executors.newCachedThreadPool(runnable -> {
    Thread thread = new Thread(runnable, "elevenlabs-wif-source");
    thread.setDaemon(true);
    return thread;
  });

  interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }

  static final class Result {

    final String accessToken;
    final double expiresIn;
    final String scope;
    /**
     * The WIF clock when the successful request was sent, after the source fetch and earlier attempts;
     * expires_in counts from no earlier than that.
     */
    double sentAt;

    Result(String accessToken, double expiresIn, String scope) {
      this.accessToken = accessToken;
      this.expiresIn = expiresIn;
      this.scope = scope;
    }
  }

  private final HttpUrl url;
  private final String pool;
  private final String resource;
  private final String scope;
  private final TokenSource source;
  private final OkHttpClient client;
  volatile Sleeper sleeper = Thread::sleep;
  /** How long a custom source may take; tests shorten it. */
  volatile long sourceTimeoutMs = TimeUnit.SECONDS.toMillis(TokenSource.FETCH_TIMEOUT_SECONDS);

  /**
   * Sends through {@code transport}, the client API requests use without the WIF interceptor: reaching the API
   * may need its TLS roots, mTLS, proxy or dialer.
   */
  Exchanger(HttpUrl baseUrl, WorkloadIdentityCredentials credentials, OkHttpClient transport) {
    this.url = baseUrl.newBuilder().addPathSegments("v1/oidc/token").query(null).fragment(null).build();
    this.pool = credentials.pool();
    this.resource = credentials.resource();
    this.scope = credentials.scope().orElse(null);
    this.source = credentials.tokenSource();
    this.client = transport
      .newBuilder()
      .followRedirects(false)
      .followSslRedirects(false)
      .callTimeout(EXCHANGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      .build();
  }

  private static final class Transient extends Exception {

    final WorkloadIdentityException error;

    Transient(WorkloadIdentityException error) {
      super(null, null, false, false);
      this.error = error;
    }
  }

  private static final class RateLimited extends Exception {

    final Long retryAfterMs;

    RateLimited(Long retryAfterMs) {
      super(null, null, false, false);
      this.retryAfterMs = retryAfterMs;
    }
  }

  Result exchange() {
    int transientRetries = 0;
    int rateLimitRetries = 0;
    while (true) {
      long wait;
      try {
        return attempt();
      } catch (RateLimited e) {
        if (rateLimitRetries >= RATE_LIMIT_WAITS_MS.length) {
          throw WorkloadIdentityException.exchangeUnavailable("rate limited (HTTP 429)");
        }
        wait = e.retryAfterMs != null ? e.retryAfterMs : withJitter(RATE_LIMIT_WAITS_MS[rateLimitRetries]);
        rateLimitRetries++;
      } catch (Transient e) {
        if (transientRetries >= TRANSIENT_WAITS_MS.length) {
          throw e.error;
        }
        wait = withJitter(TRANSIENT_WAITS_MS[transientRetries]);
        transientRetries++;
      }
      try {
        sleeper.sleep(wait);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw WorkloadIdentityException.exchangeUnavailable("interrupted");
      }
    }
  }

  private Result attempt() throws Transient, RateLimited {
    String subjectToken;
    try {
      subjectToken = fetchSourceToken();
    } catch (WorkloadIdentityException e) {
      if (e.isPermanent()) {
        throw e;
      }
      throw new Transient(e);
    }

    FormBody.Builder form = new FormBody.Builder()
      .add("grant_type", GRANT_TYPE)
      .add("subject_token", subjectToken)
      .add("subject_token_type", SUBJECT_TOKEN_TYPE)
      .add("audience", pool)
      .add("resource", resource);
    if (scope != null) {
      form.add("scope", scope);
    }
    Request request = new Request.Builder().url(url).post(form.build()).build();
    double sentAt = WifClock.now();
    int status;
    byte[] body;
    Long retryAfter;
    try (Response response = client.newCall(request).execute()) {
      status = response.code();
      retryAfter = retryAfterMs(response.header("Retry-After"));
      ResponseBody responseBody = response.body();
      body = responseBody == null ? new byte[0] : Files2.readAtMost(responseBody.byteStream(), MAX_EXCHANGE_BODY);
    } catch (IOException e) {
      throw new Transient(WorkloadIdentityException.exchangeUnavailable(transportFailure(e)));
    }

    if (status == 200) {
      Result result = parseSuccess(body);
      result.sentAt = sentAt;
      return result;
    }
    if (status == 400) {
      throw rejected(body, subjectToken);
    }
    if (status == 429) {
      throw new RateLimited(retryAfter);
    }
    if (status >= 500) {
      throw new Transient(WorkloadIdentityException.exchangeUnavailable("HTTP " + status));
    }
    throw WorkloadIdentityException.exchangeUnavailable("HTTP " + status);
  }

  /** One checked source token, or a {@link WorkloadIdentityException}. */
  String fetchSourceToken() {
    if (source instanceof BuiltInSource) {
      BuiltInSource builtIn = (BuiltInSource) source;
      return SourceHttp.checkJws(builtIn.describe(), builtIn.fetch());
    }
    String where = "callback source";
    Future<String> future = SOURCES.submit(source::token);
    String token;
    try {
      token = future.get(sourceTimeoutMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true); // interrupts the callback
      throw WorkloadIdentityException.sourceUnavailable(
        where + " did not answer within " + formatSeconds(sourceTimeoutMs) + " s"
      );
    } catch (ExecutionException e) {
      if (e.getCause() instanceof WorkloadIdentityException) {
        throw (WorkloadIdentityException) e.getCause();
      }
      throw WorkloadIdentityException.sourceUnavailable(where + " returned an error");
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw WorkloadIdentityException.sourceUnavailable(where + " was interrupted");
    }
    if (token == null) {
      throw WorkloadIdentityException.sourceUnavailable(where + " returned null");
    }
    return SourceHttp.checkJws(where, token);
  }

  private static String formatSeconds(long millis) {
    return millis % 1000 == 0 ? Long.toString(millis / 1000) : Double.toString(millis / 1000.0);
  }

  /** Names the kind of failure only: transport errors carry URLs, which must not reach messages. */
  private static String transportFailure(IOException e) {
    return e instanceof InterruptedIOException ? "timed out" : "request failed";
  }

  static long withJitter(long millis) {
    return (long) (millis * (1 - JITTER + 2 * JITTER * ThreadLocalRandom.current().nextDouble()));
  }

  static Long retryAfterMs(String header) {
    if (header == null) {
      return null;
    }
    double seconds;
    try {
      seconds = Double.parseDouble(header.trim());
    } catch (NumberFormatException e) {
      return null;
    }
    if (Double.isNaN(seconds)) {
      return null;
    }
    return (long) Math.min(Math.max(seconds * 1000, 0), MAX_RETRY_AFTER_MS);
  }

  static Result parseSuccess(byte[] body) {
    WorkloadIdentityException malformed = WorkloadIdentityException.exchangeUnavailable("malformed 200 response");
    JsonNode fields;
    try {
      fields = SourceHttp.JSON.readTree(body);
    } catch (IOException | RuntimeException e) {
      throw malformed;
    }
    if (fields == null || !fields.isObject()) {
      throw malformed;
    }
    JsonNode token = fields.get("access_token");
    JsonNode expiresIn = fields.get("expires_in");
    if (
      token == null ||
      !token.isTextual() ||
      token.asText().isEmpty() ||
      expiresIn == null ||
      !expiresIn.isNumber() ||
      !(expiresIn.asDouble() > 0) ||
      Double.isInfinite(expiresIn.asDouble())
    ) {
      throw malformed;
    }
    for (String required : new String[] { "issued_token_type", "token_type" }) {
      JsonNode value = fields.get(required);
      if (value == null || !value.isTextual() || value.asText().isEmpty()) {
        throw malformed;
      }
    }
    // Optional in RFC 8693 when it matches the request, and only logged.
    JsonNode scopeNode = fields.get("scope");
    String scope = "";
    if (scopeNode != null && !scopeNode.isNull()) {
      scope = scopeNode.isTextual() ? scopeNode.asText() : scopeNode.toString();
    }
    return new Result(token.asText(), expiresIn.asDouble(), scope);
  }

  static WorkloadIdentityException rejected(byte[] body, String subjectToken) {
    JsonNode fields = null;
    try {
      fields = SourceHttp.JSON.readTree(body); // A non-JSON 400 is still a rejection.
    } catch (IOException | RuntimeException e) {
      // no fields
    }
    // A server that echoes the submitted token must not turn it into an error field or a logged message.
    String error = redacted(fields, "error", subjectToken);
    String description = redacted(fields, "error_description", subjectToken);
    StringBuilder message = new StringBuilder("ElevenLabs WIF token exchange rejected (")
      .append(error != null ? error : "None")
      .append("): ")
      .append(description != null ? description : "None");
    JsonNode claims = unverifiedClaims(subjectToken);
    if (claims != null) {
      message
        .append(" Source token: iss=")
        .append(claim(claims, "iss"))
        .append(" aud=")
        .append(claim(claims, "aud"))
        .append(" sub=")
        .append(claim(claims, "sub"));
    }
    return new WorkloadIdentityException(
      WorkloadIdentityException.Category.EXCHANGE_REJECTED,
      message.toString(),
      error,
      description,
      false
    );
  }

  private static String redacted(JsonNode fields, String key, String subjectToken) {
    JsonNode value = fields != null && fields.isObject() ? fields.get(key) : null;
    if (value == null || !value.isTextual()) {
      return null;
    }
    return value.asText().replace(subjectToken, "[redacted]");
  }

  private static String claim(JsonNode claims, String key) {
    JsonNode value = claims.get(key);
    if (value == null) {
      return "None";
    }
    return value.isTextual() ? value.asText() : value.toString();
  }

  /** The source token's payload, decoded without verification, for error messages only. */
  private static JsonNode unverifiedClaims(String token) {
    String[] parts = token.split("\\.", -1);
    if (parts.length < 2) {
      return null;
    }
    try {
      String payload = parts[1];
      while (payload.endsWith("=")) {
        payload = payload.substring(0, payload.length() - 1);
      }
      JsonNode claims = SourceHttp.JSON.readTree(
        new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8)
      );
      return claims != null && claims.isObject() ? claims : null;
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }
}
