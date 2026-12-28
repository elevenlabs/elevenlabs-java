package com.elevenlabs.api.wif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The rules the conformance scenarios don't cover, test for test with the Go SDK's wif_internal_test.go. */
class WorkloadIdentityInternalTest extends WifTestSupport {

  static final String SOURCE_JWS = "eyJhbGciOiJub25lIn0.eyJpc3MiOiJpc3N1ZXIiLCJzdWIiOiJ3b3JrbG9hZCJ9.c2ln";

  private MockWebServer server;
  private final AtomicInteger exchanges = new AtomicInteger();
  private final List<RecordedRequest> requests = Collections.synchronizedList(new ArrayList<>());
  private volatile IntFunction<MockResponse> exchangeBody = n ->
    json(
      200,
      "{\"access_token\":\"at-" +
      n +
      "\",\"expires_in\":3600,\"issued_token_type\":\"urn:ietf:params:oauth:token-type:access_token\"," +
      "\"token_type\":\"Bearer\",\"scope\":\"s\"}"
    );
  private volatile Dispatcher sources;
  private final List<Long> sleeps = Collections.synchronizedList(new ArrayList<>());

  @BeforeEach
  void startServer() throws IOException {
    server = new MockWebServer();
    server.setDispatcher(
      new Dispatcher() {
        @Override
        public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
          requests.add(request);
          if ("/v1/oidc/token".equals(request.getRequestUrl().encodedPath())) {
            return exchangeBody.apply(exchanges.incrementAndGet());
          }
          return sources != null ? sources.dispatch(request) : new MockResponse().setResponseCode(404);
        }
      }
    );
    server.start();
  }

  @AfterEach
  void stopServer() throws IOException {
    server.shutdown();
  }

  private Exchanger exchanger(TokenSource source) {
    Exchanger x = new Exchanger(server.url("/"), credentials(source), new OkHttpClient());
    x.sleeper = sleeps::add;
    return x;
  }

  private Exchanger shortTimeoutExchanger(TokenSource source) {
    Exchanger x = exchanger(source);
    x.sourceTimeoutMs = 50;
    return x;
  }

  private static String fetch(TokenSource source) {
    BuiltInSource builtIn = (BuiltInSource) source;
    return SourceHttp.checkJws(builtIn.describe(), builtIn.fetch());
  }

  private String hostPort() {
    return server.getHostName() + ":" + server.getPort();
  }

  // --- a source that never answers

  @Test
  void aHungSourceFailsTheAttemptAtItsDeadline() {
    CountDownLatch release = new CountDownLatch(1);
    long start = System.nanoTime();
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () ->
      shortTimeoutExchanger(() -> {
        release.await();
        return SOURCE_JWS;
      }).fetchSourceToken()
    );
    release.countDown();
    assertTrue(e.getMessage().contains("callback source did not answer within 0.05 s"), e.getMessage());
    assertTrue(System.nanoTime() - start < 1_000_000_000L);
  }

  @Test
  void theExchangeRetriesPastAHungSource() {
    AtomicInteger calls = new AtomicInteger();
    shortTimeoutExchanger(() -> {
      if (calls.incrementAndGet() == 1) {
        Thread.sleep(10_000);
      }
      return SOURCE_JWS;
    }).exchange();
    assertEquals(2, calls.get());
    assertEquals(1, exchanges.get());
  }

  @Test
  void aSourceThatAlwaysHangsDoesNotWedgeLaterExchanges() throws IOException {
    AtomicBoolean hang = new AtomicBoolean(true);
    TokenManager manager = new TokenManager(
      shortTimeoutExchanger(() -> {
        while (hang.get()) {
          try {
            Thread.sleep(10);
          } catch (InterruptedException ignored) {
            // Ignores the interrupt entirely.
          }
        }
        return SOURCE_JWS;
      }),
      logger()
    );
    expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () -> manager.get(() -> false));
    hang.set(false);
    assertEquals("at-1", manager.get(() -> false));
  }

  @Test
  void aCallbackIsInterruptedAtTheDeadline() throws InterruptedException {
    CountDownLatch interrupted = new CountDownLatch(1);
    expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () ->
      shortTimeoutExchanger(() -> {
        try {
          Thread.sleep(10_000);
        } catch (InterruptedException e) {
          interrupted.countDown();
          throw e;
        }
        return SOURCE_JWS;
      }).fetchSourceToken()
    );
    assertTrue(interrupted.await(1, java.util.concurrent.TimeUnit.SECONDS), "the callback was not interrupted");
  }

  @Test
  void aCallerThatGivesUpDoesNotCancelTheSharedRefresh() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    TokenManager manager = new TokenManager(
      exchanger(() -> {
        release.await();
        return SOURCE_JWS;
      }),
      logger()
    );
    AtomicBoolean cancelled = new AtomicBoolean();
    Thread first = new Thread(() -> {
      try {
        manager.get(cancelled::get);
      } catch (IOException expected) {
        // cancelled
      }
    });
    first.start();
    Thread.sleep(100);
    cancelled.set(true);
    first.join(2_000);
    assertFalse(first.isAlive());
    release.countDown();
    assertEquals("at-1", manager.get(() -> false));
    assertEquals(1, exchanges.get());
  }

  // --- source failures no retry can fix

  @Test
  void aSourceNoRetryCanFixIsCalledOnce() {
    AtomicInteger calls = new AtomicInteger();
    expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () ->
      exchanger(() -> {
        calls.incrementAndGet();
        throw WorkloadIdentityException.sourceMisconfigured("X is unset or empty");
      }).exchange()
    );
    assertEquals(1, calls.get());
    assertEquals(Collections.emptyList(), sleeps);
    assertEquals(0, exchanges.get());
  }

  @Test
  void aSourceFailureThatMayPassIsStillRetried() {
    Map<String, TokenSource> cases = new LinkedHashMap<>();
    cases.put("missing file", TokenSource.file(dir.resolve("missing")));
    cases.put("non-JWS", () -> "not-a-jws");
    cases.put("error", () -> {
      throw new IllegalStateException("boom");
    });
    for (Map.Entry<String, TokenSource> c : cases.entrySet()) {
      sleeps.clear();
      expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () -> exchanger(c.getValue()).exchange());
      assertEquals(2, sleeps.size(), c.getKey());
    }
  }

  @Test
  void anUnsetEnvVarDoesNotWaitOutTheRetries() {
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () ->
      exchanger(TokenSource.env("WIF_TEST_UNSET")).exchange()
    );
    assertEquals(Collections.emptyList(), sleeps);
    assertTrue(e.getMessage().contains("WIF_TEST_UNSET is unset or empty"), e.getMessage());
  }

  // --- the exchange's retries

  @Test
  void transientFailuresAreRetriedTwiceWithJitter() {
    exchangeBody = n -> n < 3 ? new MockResponse().setResponseCode(503) : exchangeBody(n);
    assertEquals("at-3", exchanger(() -> SOURCE_JWS).exchange().accessToken);
    assertEquals(2, sleeps.size());
    assertTrue(sleeps.get(0) >= 400 && sleeps.get(0) <= 600, sleeps.toString());
    assertTrue(sleeps.get(1) >= 800 && sleeps.get(1) <= 1200, sleeps.toString());
  }

  @Test
  void aThirdTransientFailureIsExchangeUnavailable() {
    exchangeBody = n -> new MockResponse().setResponseCode(502);
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.EXCHANGE_UNAVAILABLE, () ->
      exchanger(() -> SOURCE_JWS).exchange()
    );
    assertEquals("ElevenLabs WIF exchange_unavailable: HTTP 502", e.getMessage());
    assertEquals(3, exchanges.get());
  }

  @Test
  void rateLimitsHonorRetryAfterUpToTenSeconds() {
    exchangeBody = n -> {
      if (n == 1) {
        return new MockResponse().setResponseCode(429).setHeader("Retry-After", "3");
      }
      if (n == 2) {
        return new MockResponse().setResponseCode(429).setHeader("Retry-After", "60");
      }
      return n == 3 ? new MockResponse().setResponseCode(429) : exchangeBody(n);
    };
    exchanger(() -> SOURCE_JWS).exchange();
    assertEquals(3, sleeps.size());
    assertEquals(3_000L, sleeps.get(0));
    assertEquals(10_000L, sleeps.get(1));
    assertTrue(sleeps.get(2) >= 3_200 && sleeps.get(2) <= 4_800, sleeps.toString());
  }

  @Test
  void aFourthRateLimitIsExchangeUnavailable() {
    exchangeBody = n -> new MockResponse().setResponseCode(429).setHeader("Retry-After", "0");
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.EXCHANGE_UNAVAILABLE, () ->
      exchanger(() -> SOURCE_JWS).exchange()
    );
    assertEquals("ElevenLabs WIF exchange_unavailable: rate limited (HTTP 429)", e.getMessage());
    assertEquals(4, exchanges.get());
  }

  private static MockResponse exchangeBody(int n) {
    return json(
      200,
      "{\"access_token\":\"at-" + n + "\",\"expires_in\":3600,\"issued_token_type\":\"x\",\"token_type\":\"Bearer\"}"
    );
  }

  // --- the exchange response

  @Test
  void a200WithoutScopeIsAccepted() {
    exchangeBody = n -> json(200, "{\"access_token\":\"at\",\"expires_in\":60,\"issued_token_type\":\"x\",\"token_type\":\"Bearer\"}");
    Exchanger.Result result = exchanger(() -> SOURCE_JWS).exchange();
    assertEquals("at", result.accessToken);
    assertEquals("", result.scope);
  }

  @Test
  void a200WithAMissingOrNonStringRequiredFieldIsMalformed() {
    for (String body : Arrays.asList(
      "{\"access_token\":\"at\",\"expires_in\":60,\"token_type\":\"Bearer\"}",
      "{\"access_token\":\"at\",\"expires_in\":60,\"issued_token_type\":\"x\",\"token_type\":null}",
      "{\"access_token\":\"at\",\"expires_in\":60,\"issued_token_type\":{},\"token_type\":\"Bearer\"}",
      "{\"access_token\":\"at\",\"expires_in\":60,\"issued_token_type\":\"\",\"token_type\":\"Bearer\"}",
      "{\"access_token\":\"at\",\"expires_in\":60,\"issued_token_type\":\"x\",\"token_type\":1}"
    )) {
      exchangeBody = n -> json(200, body);
      expectWif(WorkloadIdentityException.Category.EXCHANGE_UNAVAILABLE, () -> exchanger(() -> SOURCE_JWS).exchange());
    }
  }

  @Test
  void aSourceTokenTheExchangeEchoesBackIsRedacted() {
    exchangeBody = n ->
      json(400, "{\"error\":\"invalid_grant\",\"error_description\":\"bad token " + SOURCE_JWS + "\"}");
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.EXCHANGE_REJECTED, () ->
      exchanger(() -> SOURCE_JWS).exchange()
    );
    assertFalse(e.getMessage().contains(SOURCE_JWS));
    assertFalse(e.oauthErrorDescription().orElse("").contains(SOURCE_JWS));
    assertEquals(
      "ElevenLabs WIF token exchange rejected (invalid_grant): bad token [redacted] Source token: iss=issuer aud=None sub=workload",
      e.getMessage()
    );
    assertEquals("invalid_grant", e.oauthError().orElse(null));
  }

  // --- URLs and hosts from the environment

  @Test
  void environmentUrlsAreValidatedBeforeAnyRequest() {
    String port = ":" + server.getPort();
    Map<String, Object[]> cases = new LinkedHashMap<>();
    cases.put(
      "plain http github request URL",
      new Object[] {
        map("ACTIONS_ID_TOKEN_REQUEST_URL", "http://example.com" + port, "ACTIONS_ID_TOKEN_REQUEST_TOKEN", "t"),
        TokenSource.githubActions("a"),
      }
    );
    cases.put(
      "gce metadata host with a path",
      new Object[] { map("GCE_METADATA_HOST", "127.0.0.1" + port + "/x"), TokenSource.gcp("a") }
    );
    cases.put(
      "gce metadata host with user info",
      new Object[] { map("GCE_METADATA_HOST", "evil@127.0.0.1" + port), TokenSource.gcp("a") }
    );
    cases.put("gce metadata host with a space", new Object[] { map("GCE_METADATA_HOST", "a b"), TokenSource.gcp("a") });
    cases.put(
      "azure override that is not a URL",
      new Object[] { map("AZURE_POD_IDENTITY_AUTHORITY_HOST", "127.0.0.1" + port), TokenSource.azure("a", null) }
    );
    cases.put(
      "plain http sts endpoint",
      new Object[] {
        map(
          "AWS_REGION",
          "us-east-1",
          "AWS_ACCESS_KEY_ID",
          "k",
          "AWS_SECRET_ACCESS_KEY",
          "s",
          "AWS_ENDPOINT_URL_STS",
          "http://sts.example.com" + port
        ),
        TokenSource.aws("a"),
      }
    );
    cases.put(
      "sts endpoint with a query",
      new Object[] {
        map(
          "AWS_REGION",
          "us-east-1",
          "AWS_ACCESS_KEY_ID",
          "k",
          "AWS_SECRET_ACCESS_KEY",
          "s",
          "AWS_ENDPOINT_URL_STS",
          server.url("/").toString() + "?x=1"
        ),
        TokenSource.aws("a"),
      }
    );
    for (Map.Entry<String, Object[]> c : cases.entrySet()) {
      env.clear();
      @SuppressWarnings("unchecked")
      Map<String, String> vars = (Map<String, String>) c.getValue()[0];
      env.putAll(vars);
      WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () ->
        fetch((TokenSource) c.getValue()[1])
      );
      assertTrue(e.isPermanent(), c.getKey());
    }
    assertEquals(0, server.getRequestCount());
  }

  private static Map<String, String> map(String... kv) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  @Test
  void aGceMetadataHostWithAPortIsUsed() {
    sources = new Dispatcher() {
      @Override
      public MockResponse dispatch(RecordedRequest r) {
        HttpUrl url = r.getRequestUrl();
        if (
          !"Google".equals(r.getHeader("Metadata-Flavor")) ||
          !"aud".equals(url.queryParameter("audience")) ||
          !"full".equals(url.queryParameter("format"))
        ) {
          return new MockResponse().setResponseCode(400);
        }
        return new MockResponse().setBody(SOURCE_JWS);
      }
    };
    env.put("GCE_METADATA_HOST", hostPort());
    assertEquals(SOURCE_JWS, fetch(TokenSource.gcp("aud")));
  }

  // --- platforms the cloud sources do not cover

  @Test
  void anIrsaPodFailsAtOnceInsteadOfSigningAsTheNodeRole() {
    env.put("AWS_EC2_METADATA_SERVICE_ENDPOINT", server.url("/").toString());
    env.put("AWS_WEB_IDENTITY_TOKEN_FILE", "/var/run/secrets/eks.amazonaws.com/serviceaccount/token");
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () ->
      fetch(TokenSource.aws("a"))
    );
    assertTrue(e.isPermanent());
    assertTrue(e.getMessage().contains("use a file source"), e.getMessage());
    assertEquals(0, server.getRequestCount());
  }

  @Test
  void explicitCredentialsStillWinNextToAnIrsaTokenFile() {
    env.put("AWS_WEB_IDENTITY_TOKEN_FILE", "/token");
    env.put("AWS_ACCESS_KEY_ID", "k");
    env.put("AWS_SECRET_ACCESS_KEY", "s");
    AwsSource.rejectIrsa();
  }

  @Test
  void appServiceFailsAtOnce() {
    env.put("IDENTITY_ENDPOINT", "http://127.0.0.1:41741/msi/token");
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.SOURCE_TOKEN_UNAVAILABLE, () ->
      fetch(TokenSource.azure("a", null))
    );
    assertTrue(e.isPermanent());
    assertTrue(e.getMessage().contains("use a callback source"), e.getMessage());
  }

  @Test
  void anExplicitImdsHostIsStillCalled() {
    sources = new Dispatcher() {
      @Override
      public MockResponse dispatch(RecordedRequest r) {
        return new MockResponse().setBody("{\"access_token\":\"" + SOURCE_JWS + "\"}");
      }
    };
    env.put("IDENTITY_ENDPOINT", "http://127.0.0.1:41741/msi/token");
    env.put("AZURE_POD_IDENTITY_AUTHORITY_HOST", server.url("/").toString());
    assertEquals(SOURCE_JWS, fetch(TokenSource.azure("a", null)));
  }

  // --- AWS container credentials

  @Test
  void aRelativeUriIsAPathOnTheEcsAgent() {
    assertEquals(
      "http://169.254.170.2/v2/credentials/abc",
      AwsSource.containerRelativeUrl("/v2/credentials/abc").toString()
    );
  }

  @Test
  void aRelativeUriThatCouldMoveTheHostIsRejected() {
    for (String relative : Arrays.asList(
      "",
      "creds",
      "@evil.example/creds",
      ":8080/creds",
      ".evil.example/creds",
      "evil.example/creds"
    )) {
      assertThrows(WorkloadIdentityException.class, () -> AwsSource.containerRelativeUrl(relative), relative);
    }
  }

  @Test
  void aFullUriMayBeHttpsLoopbackOrAContainerAddress() {
    for (String uri : Arrays.asList(
      "https://creds.example/x",
      "http://127.0.0.1:9000/x",
      "http://localhost/x",
      "http://[::1]/x",
      "http://169.254.170.2/x",
      "http://169.254.170.23/v1/credentials",
      "http://[fd00:ec2::23]/v1/credentials"
    )) {
      AwsSource.requireContainerUri(uri);
    }
  }

  @Test
  void anyOtherFullUriIsRejected() {
    for (String uri : Arrays.asList(
      "http://creds.example/x",
      "http://169.254.169.254/x",
      "ftp://127.0.0.1/x",
      "/relative",
      "http://127.0.0.1.evil.example/x"
    )) {
      assertThrows(WorkloadIdentityException.class, () -> AwsSource.requireContainerUri(uri), uri);
    }
  }

  @Test
  void theAuthorizationTokenFileWinsOverTheEnv() throws IOException {
    Path path = dir.resolve("token");
    Files.write(path, "from-file\n".getBytes(StandardCharsets.UTF_8));
    env.put("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", path.toString());
    env.put("AWS_CONTAINER_AUTHORIZATION_TOKEN", "from-env");
    assertEquals("from-file", AwsSource.containerAuthorization());
  }

  @Test
  void anUnusableAuthorizationTokenFileIsRejected() throws IOException {
    Path empty = dir.resolve("empty");
    Path large = dir.resolve("large");
    Files.write(empty, " \n".getBytes(StandardCharsets.UTF_8));
    byte[] big = new byte[SourceHttp.MAX_SOURCE_TOKEN_BYTES + 1];
    Arrays.fill(big, (byte) 'a');
    Files.write(large, big);
    for (Path path : Arrays.asList(empty, large, dir.resolve("missing"))) {
      env.clear();
      env.put("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", path.toString());
      assertThrows(WorkloadIdentityException.class, AwsSource::containerAuthorization, path.getFileName().toString());
    }
  }

  // --- the WIF clock

  private void fakeClocks(double[]... readings) {
    AtomicInteger mono = new AtomicInteger();
    AtomicInteger wall = new AtomicInteger();
    WifClock.nanoTime = () -> (long) (readings[mono.getAndIncrement()][0] * 1e9);
    WifClock.wallMillis = () -> (long) (readings[wall.getAndIncrement()][1] * 1e3);
    WifClock.reset();
  }

  @Test
  void takesTheLargerStepOfTheTwoClocksAndNeverGoesBack() {
    fakeClocks(
      new double[] { 100, 5000 },
      new double[] { 101, 5600 }, // Suspended: the monotonic clock stood still while the wall clock moved.
      new double[] { 102, 4000 }, // The wall clock was set back.
      new double[] { 102, 4000 }
    );
    double[] got = new double[4];
    for (int i = 0; i < 4; i++) {
      got[i] = WifClock.suspendAwareNow();
    }
    assertEquals(Arrays.toString(new double[] { 100, 700, 701, 701 }), Arrays.toString(got));
  }

  @Test
  void subMillisecondPollingDoesNotSpeedTheClockUp() {
    // Both clocks run at real speed; the wall clock only ticks in whole milliseconds. Read every 100 µs for 1 s.
    long[] nanos = { 5_000_000_000L };
    WifClock.nanoTime = () -> nanos[0];
    WifClock.wallMillis = () -> 1_700_000_000_000L + (nanos[0] - 5_000_000_000L) / 1_000_000L;
    WifClock.reset();
    double start = WifClock.suspendAwareNow();
    double end = start;
    for (int i = 0; i < 10_000; i++) {
      nanos[0] += 100_000;
      end = WifClock.suspendAwareNow();
    }
    assertEquals(1.0, end - start, 0.002);
  }

  @Test
  void aSuspendAfterASetBackIsStillSeen() {
    fakeClocks(
      new double[] { 100, 5000 },
      new double[] { 101, 3000 }, // The wall clock was set back by 2001 s.
      new double[] { 102, 3601 } // Then the host slept for 10 minutes.
    );
    WifClock.suspendAwareNow();
    assertEquals(101, WifClock.suspendAwareNow());
    assertEquals(702, WifClock.suspendAwareNow());
  }

  @Test
  void aTokenIsRefreshedAfterTheHostWasSuspendedPastItsExpiry() throws IOException {
    double[][] readings = new double[20][];
    readings[0] = new double[] { 0, 1000 };
    readings[1] = new double[] { 0, 1000 };
    for (int i = 2; i < readings.length; i++) {
      readings[i] = new double[] { 1, 4700 };
    }
    fakeClocks(readings);
    TokenManager manager = new TokenManager(exchanger(() -> SOURCE_JWS), logger());
    String first = manager.get(() -> false);
    String second = manager.get(() -> false);
    assertNotEquals(first, second);
    assertEquals(2, exchanges.get());
  }

  @Test
  void aSlowSourceDoesNotEatIntoTheNewTokensLifetime() throws IOException {
    clock(1000);
    exchangeBody = n ->
      json(200, "{\"access_token\":\"at-" + n + "\",\"expires_in\":60,\"issued_token_type\":\"x\",\"token_type\":\"Bearer\"}");
    AtomicInteger calls = new AtomicInteger();
    TokenManager manager = new TokenManager(
      exchanger(() -> {
        if (calls.incrementAndGet() == 1) {
          clock(1100); // The fetch took longer than the token will live.
        }
        return SOURCE_JWS;
      }),
      logger()
    );
    assertEquals("at-1", manager.get(() -> false));
    assertEquals(1, exchanges.get());
    // Sent at 1100 with expires_in 60: at 1129 it has 31 s left, past the 30 s margin. Counted from the start of
    // the refresh it would have expired at 1060.
    clock(1129);
    assertEquals("at-1", manager.get(() -> false));
    assertEquals(1, exchanges.get());
  }

  @Test
  void theTestClockWarningGoesThroughTheClientLogger() throws IOException {
    clock(1000);
    TokenManager manager = new TokenManager(exchanger(() -> SOURCE_JWS), logger());
    manager.get(() -> false);
    manager.get(() -> false);
    long warnings = logs.stream().filter(l -> l.startsWith("warn ElevenLabs WIF test clock active")).count();
    assertEquals(1, warnings, logs.toString());
  }

  // --- token lifetime

  @Test
  void aTokenIsReusedUntilTheMarginThenRefreshed() throws IOException {
    clock(1000);
    TokenManager manager = new TokenManager(exchanger(() -> SOURCE_JWS), logger());
    assertEquals("at-1", manager.get(() -> false));
    clock(1000 + 3299);
    assertEquals("at-1", manager.get(() -> false));
    clock(1000 + 3301);
    assertEquals("at-2", manager.get(() -> false));
  }

  @Test
  void aShortTokenRefreshesAtHalfItsLifetime() throws IOException {
    clock(1000);
    exchangeBody = n ->
      json(200, "{\"access_token\":\"at-" + n + "\",\"expires_in\":100,\"issued_token_type\":\"x\",\"token_type\":\"Bearer\"}");
    TokenManager manager = new TokenManager(exchanger(() -> SOURCE_JWS), logger());
    manager.get(() -> false);
    clock(1049);
    assertEquals("at-1", manager.get(() -> false));
    clock(1051);
    assertEquals("at-2", manager.get(() -> false));
  }

  @Test
  void aFailedRefreshKeepsATokenAboveTheFloorAndFailsBelowIt() throws IOException {
    clock(1000);
    TokenManager manager = new TokenManager(exchanger(() -> SOURCE_JWS), logger());
    manager.get(() -> false);
    exchangeBody = n -> json(400, "{\"error\":\"invalid_grant\"}");
    clock(1000 + 3600 - 11);
    assertEquals("at-1", manager.get(() -> false));
    assertTrue(logs.contains("warn ElevenLabs WIF token refresh failed (exchange_rejected); using the current token"), logs.toString());
    clock(1000 + 3600 - 9);
    expectWif(WorkloadIdentityException.Category.EXCHANGE_REJECTED, () -> manager.get(() -> false));
  }

  @Test
  void parallelCallersShareOneRefresh() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    TokenManager manager = new TokenManager(
      exchanger(() -> {
        release.await();
        return SOURCE_JWS;
      }),
      logger()
    );
    List<Thread> threads = new ArrayList<>();
    List<String> tokens = Collections.synchronizedList(new ArrayList<>());
    for (int i = 0; i < 8; i++) {
      Thread t = new Thread(() -> {
        try {
          tokens.add(manager.get(() -> false));
        } catch (IOException e) {
          tokens.add(e.toString());
        }
      });
      t.start();
      threads.add(t);
    }
    Thread.sleep(100);
    release.countDown();
    for (Thread t : threads) {
      t.join(5_000);
    }
    assertEquals(Collections.nCopies(8, "at-1"), tokens);
    assertEquals(1, exchanges.get());
  }

  @Test
  void invalidateDropsOnlyTheRejectedToken() throws IOException {
    TokenManager manager = new TokenManager(exchanger(() -> SOURCE_JWS), logger());
    String first = manager.get(() -> false);
    manager.invalidate("some-older-token");
    assertEquals(first, manager.get(() -> false));
    manager.invalidate(first);
    assertEquals("at-2", manager.get(() -> false));
  }

  // --- configuration

  @Test
  void configRulesMatchTheOtherSdks() {
    String base =
      "\"type\":\"elevenlabs_workload_identity_federation\",\"pool\":\"urn:elevenlabs-xi:workload_identity_federation:p\",\"resource\":\"urn:elevenlabs-xi:api_key:k\"";
    Map<String, String> cases = new LinkedHashMap<>();
    cases.put("{" + base + ",\"version\":1,\"token_source\":{\"type\":\"env\",\"name\":\"X\"},\"extra\":1}", "unknown field config.extra");
    cases.put("{" + base + ",\"version\":2,\"token_source\":{\"type\":\"env\",\"name\":\"X\"}}", "version must be 1");
    cases.put(
      "{" + base + ",\"version\":1,\"token_source\":{\"type\":\"env\",\"name\":\"X\",\"path\":\"p\"}}",
      "unknown field token_source.path"
    );
    cases.put(
      "{" + base + ",\"version\":1,\"token_source\":{\"type\":\"k8s\"}}",
      "token_source.type must be one of aws, azure, env, file, gcp, github_actions"
    );
    cases.put(
      "{" + base + ",\"version\":1,\"token_source\":{\"type\":\"file\",\"path\":\"t\",\"format\":\"json\"}}",
      "token_source.json_field is required"
    );
    cases.put(
      "{" + base + ",\"version\":1,\"scope\":\"\",\"token_source\":{\"type\":\"env\",\"name\":\"X\"}}",
      "scope must be a non-empty string"
    );
    cases.put("[]", "the config must be a JSON object");
    for (Map.Entry<String, String> c : cases.entrySet()) {
      WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.CONFIG_INVALID, () ->
        WorkloadIdentityCredentials.fromConfig(c.getKey(), null)
      );
      assertEquals("ElevenLabs WIF config_invalid: " + c.getValue(), e.getMessage());
    }
  }

  @Test
  void aRelativeFilePathIsRelativeToTheConfigFile() throws IOException {
    String config =
      "{\"type\":\"elevenlabs_workload_identity_federation\",\"version\":1," +
      "\"pool\":\"urn:elevenlabs-xi:workload_identity_federation:p\",\"resource\":\"urn:elevenlabs-xi:api_key:k\"," +
      "\"token_source\":{\"type\":\"file\",\"path\":\"token\"}}";
    Path path = dir.resolve("wif.json");
    Files.write(path, config.getBytes(StandardCharsets.UTF_8));
    FileSource source = (FileSource) WorkloadIdentityCredentials.fromFile(path).tokenSource();
    assertEquals(dir.toAbsolutePath().resolve("token"), source.path);
  }

  @Test
  void aBuiltInSourceWithoutAnAudienceUsesThePool() {
    TokenSource source = TokenSource.gcp();
    WorkloadIdentityCredentials credentials = credentials(source);
    assertEquals(POOL, ((GcpSource) credentials.tokenSource()).audience);
    assertEquals(null, ((GcpSource) source).audience);
  }

  // --- proxies

  @Test
  void metadataRequestsSkipTheProxyAndInternetOnesKeepIt() {
    assertSame(Proxy.NO_PROXY, SourceHttp.METADATA.proxy());
    assertEquals(null, SourceHttp.INTERNET.proxy()); // the JVM's ProxySelector decides
    assertFalse(SourceHttp.INTERNET.followRedirects());
  }

  @Test
  void everyCloudSourceFetchesFromItsEndpoints() {
    sources = new Dispatcher() {
      @Override
      public MockResponse dispatch(RecordedRequest r) {
        String path = r.getRequestUrl().encodedPath();
        switch (path) {
          case "/latest/api/token":
            return new MockResponse().setBody("imds-token");
          case "/latest/meta-data/placement/region":
            return new MockResponse().setBody("us-east-1");
          case "/latest/meta-data/iam/security-credentials/":
            return new MockResponse().setBody("role");
          case "/latest/meta-data/iam/security-credentials/role":
          case "/ecs/credentials":
            return new MockResponse().setBody("{\"AccessKeyId\":\"k\",\"SecretAccessKey\":\"s\",\"Token\":\"t\"}");
          case "/sts":
            return new MockResponse()
              .setBody(
                "<GetWebIdentityTokenResponse><GetWebIdentityTokenResult><WebIdentityToken>" +
                SOURCE_JWS +
                "</WebIdentityToken></GetWebIdentityTokenResult></GetWebIdentityTokenResponse>"
              );
          case "/metadata/identity/oauth2/token":
            return new MockResponse().setBody("{\"access_token\":\"" + SOURCE_JWS + "\"}");
          case "/github":
            return new MockResponse().setBody("{\"value\":\"" + SOURCE_JWS + "\"}");
          default:
            return new MockResponse().setBody(SOURCE_JWS);
        }
      }
    };
    env.put("GCE_METADATA_HOST", hostPort());
    env.put("AZURE_POD_IDENTITY_AUTHORITY_HOST", server.url("/").toString());
    env.put("ACTIONS_ID_TOKEN_REQUEST_URL", server.url("/github").toString());
    env.put("ACTIONS_ID_TOKEN_REQUEST_TOKEN", "request-token");
    env.put("AWS_EC2_METADATA_SERVICE_ENDPOINT", server.url("/").toString());
    env.put("AWS_ENDPOINT_URL_STS", server.url("/sts").toString());
    for (TokenSource source : Arrays.asList(
      TokenSource.gcp("a"),
      TokenSource.azure("a", null),
      TokenSource.githubActions("a"),
      TokenSource.aws("a")
    )) {
      assertEquals(SOURCE_JWS, fetch(source));
    }
    env.put("AWS_CONTAINER_CREDENTIALS_FULL_URI", server.url("/ecs/credentials").toString());
    env.put("AWS_REGION", "us-east-1");
    assertEquals(SOURCE_JWS, fetch(TokenSource.aws("a")));

    List<String> got = new ArrayList<>();
    for (RecordedRequest r : requests) {
      got.add(r.getMethod() + " " + r.getRequestUrl().encodedPath());
    }
    assertEquals(
      Arrays.asList(
        "GET /computeMetadata/v1/instance/service-accounts/default/identity",
        "GET /metadata/identity/oauth2/token",
        "GET /github",
        "PUT /latest/api/token",
        "GET /latest/meta-data/placement/region",
        "GET /latest/meta-data/iam/security-credentials/",
        "GET /latest/meta-data/iam/security-credentials/role",
        "POST /sts",
        "GET /ecs/credentials",
        "POST /sts"
      ),
      got
    );
    RecordedRequest sts = requests.get(7);
    assertTrue(sts.getHeader("Authorization").startsWith("AWS4-HMAC-SHA256 Credential=k/"), sts.getHeader("Authorization"));
    assertEquals("t", sts.getHeader("X-Amz-Security-Token"));
  }

  // --- auth_error over WebSocket

  @Test
  void theWatcherFindsAuthError() {
    assertTrue(AuthErrorWatcher.isAuthError("{\"message_type\": \"auth_error\", \"error\": \"You must be authenticated.\"}"));
  }

  @Test
  void theWatcherIgnoresWhatIsNotAnAuthError() {
    StringBuilder pad = new StringBuilder();
    for (int i = 0; i < 8 * 1024; i++) {
      pad.append('x');
    }
    for (String text : Arrays.asList(
      "{\"message_type\":\"partial_transcript\",\"text\":\"auth_error\"}",
      "{\"message_type\":\"auth_error\",\"pad\":\"" + pad + "\"}",
      "not json auth_error",
      "{\"message_type\":[\"auth_error\"]}"
    )) {
      assertFalse(AuthErrorWatcher.isAuthError(text), text.length() > 80 ? "oversized" : text);
    }
  }
}
