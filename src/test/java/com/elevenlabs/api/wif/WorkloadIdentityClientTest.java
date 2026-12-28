package com.elevenlabs.api.wif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elevenlabs.api.ElevenLabsClient;
import com.elevenlabs.api.core.RequestOptions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.elevenlabs.api.resources.speechtotext.websocket.SpeechToTextWebSocketClient;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.BufferedSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The WIF client end to end, against a loopback server playing both the exchange and the API. */
class WorkloadIdentityClientTest extends WifTestSupport {

  private MockWebServer server;
  private final ConcurrentLinkedQueue<MockResponse> exchangeAnswers = new ConcurrentLinkedQueue<>();
  private final ConcurrentLinkedQueue<MockResponse> apiAnswers = new ConcurrentLinkedQueue<>();
  private final List<RecordedRequest> exchanges = Collections.synchronizedList(new ArrayList<>());
  private final List<RecordedRequest> apiCalls = Collections.synchronizedList(new ArrayList<>());

  @BeforeEach
  void startServer() throws IOException {
    server = new MockWebServer();
    server.setDispatcher(
      new Dispatcher() {
        @Override
        public MockResponse dispatch(RecordedRequest request) {
          if ("/v1/oidc/token".equals(request.getRequestUrl().encodedPath())) {
            exchanges.add(request);
            MockResponse answer = exchangeAnswers.poll();
            return answer != null ? answer : tokenResponse("access-" + exchanges.size(), 3600);
          }
          apiCalls.add(request);
          MockResponse answer = apiAnswers.poll();
          return answer != null ? answer : json(200, "{\"ok\":true}");
        }
      }
    );
    server.start();
  }

  @AfterEach
  void stopServer() throws IOException {
    server.shutdown();
  }

  private String baseUrl() {
    return server.url("/").toString();
  }

  private ElevenLabsClient client(WorkloadIdentityCredentials credentials) {
    return ElevenLabsClient.builder().url(baseUrl()).logging(logConfig()).workloadIdentity(credentials).build();
  }

  private WorkloadIdentityAuth bind(OkHttpClient transport) {
    return WorkloadIdentityAuth.bind(staticCredentials(), baseUrl(), transport, logger());
  }

  /** Sends through the generated user endpoint; the fake API's body doesn't parse, which is fine here. */
  private static void callUser(ElevenLabsClient client, RequestOptions options) {
    try {
      client.user().get(options);
    } catch (RuntimeException e) {
      if (WorkloadIdentityException.find(e).isPresent()) {
        throw e;
      }
    }
  }

  @Test
  void requestsCarryTheBearerTokenAndNoApiKey() throws Exception {
    try (ElevenLabsClient client = client(staticCredentials())) {
      callUser(client, RequestOptions.builder().addHeader("xi-api-key", "per-call-key").build());
    }
    assertEquals(1, exchanges.size());
    RecordedRequest call = apiCalls.get(0);
    assertEquals("Bearer access-1", call.getHeader("Authorization"));
    assertNull(call.getHeader("xi-api-key"));

    java.util.Map<String, String> form = form(exchanges.get(0).getBody().readUtf8());
    assertEquals(Exchanger.GRANT_TYPE, form.get("grant_type"));
    assertEquals(SOURCE_TOKEN, form.get("subject_token"));
    assertEquals(Exchanger.SUBJECT_TOKEN_TYPE, form.get("subject_token_type"));
    assertEquals(POOL, form.get("audience"));
    assertEquals(RESOURCE, form.get("resource"));
    assertFalse(form.containsKey("scope"));
    assertNull(exchanges.get(0).getHeader("xi-api-key"));
  }

  @Test
  void anApiKeyAndWorkloadIdentityTogetherAreRefusedWithoutARequest() {
    WorkloadIdentityException e = expectWif(
      WorkloadIdentityException.Category.CONFIG_INVALID,
      () -> ElevenLabsClient.builder().url(baseUrl()).apiKey("key").workloadIdentity(staticCredentials()).build()
    );
    assertEquals(
      "ElevenLabs WIF config_invalid: pass either an API key or workload identity credentials, not both",
      e.getMessage()
    );
    assertEquals(0, server.getRequestCount());
  }

  @Test
  void aPlainHttpBaseUrlOffLoopbackIsRefused() {
    WorkloadIdentityException e = expectWif(
      WorkloadIdentityException.Category.CONFIG_INVALID,
      () -> ElevenLabsClient.builder().url("http://api.example.com/").workloadIdentity(staticCredentials()).build()
    );
    assertEquals(
      "ElevenLabs WIF config_invalid: the client base URL must be https (plain http only on loopback)",
      e.getMessage()
    );
  }

  @Test
  void a401InvalidWifTokenRetriesOnceWithTheSameBody() throws Exception {
    apiAnswers.add(invalidWifToken());
    OkHttpClient http = bind(new OkHttpClient()).httpClient();
    Request request = new Request.Builder()
      .url(server.url("/v1/text"))
      .post(RequestBody.create("{\"text\":\"hi\"}", MediaType.get("application/json")))
      .build();
    try (Response response = http.newCall(request).execute()) {
      assertEquals(200, response.code());
    }
    assertEquals(2, exchanges.size());
    assertEquals(2, apiCalls.size());
    assertEquals("Bearer access-1", apiCalls.get(0).getHeader("Authorization"));
    assertEquals("Bearer access-2", apiCalls.get(1).getHeader("Authorization"));
    assertEquals("{\"text\":\"hi\"}", apiCalls.get(1).getBody().readUtf8());
  }

  @Test
  void aFreshTokenThatIsRejectedAgainIsTokenRejected() {
    apiAnswers.add(invalidWifToken());
    apiAnswers.add(invalidWifToken());
    OkHttpClient http = bind(new OkHttpClient()).httpClient();
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.TOKEN_REJECTED, () ->
      http.newCall(new Request.Builder().url(server.url("/v1/user")).build()).execute().close()
    );
    assertEquals("ElevenLabs WIF token_rejected: the API rejected a fresh token", e.getMessage());
    assertEquals(2, apiCalls.size());
  }

  @Test
  void theNextRequestDoesNotResendARejectedFreshToken() throws Exception {
    apiAnswers.add(invalidWifToken());
    apiAnswers.add(invalidWifToken());
    OkHttpClient http = bind(new OkHttpClient()).httpClient();
    Request request = new Request.Builder().url(server.url("/v1/user")).build();
    expectWif(WorkloadIdentityException.Category.TOKEN_REJECTED, () -> http.newCall(request).execute().close());
    http.newCall(request).execute().close();
    assertEquals(3, exchanges.size());
    assertEquals("Bearer access-3", apiCalls.get(2).getHeader("Authorization"));
  }

  @Test
  void aBodyThatCannotBeReplayedIsTokenRejected() {
    apiAnswers.add(invalidWifToken());
    OkHttpClient http = bind(new OkHttpClient()).httpClient();
    RequestBody oneShot = new RequestBody() {
      @Override
      public MediaType contentType() {
        return MediaType.get("application/octet-stream");
      }

      @Override
      public boolean isOneShot() {
        return true;
      }

      @Override
      public void writeTo(BufferedSink sink) throws IOException {
        sink.writeUtf8("audio");
      }
    };
    expectWif(WorkloadIdentityException.Category.TOKEN_REJECTED, () ->
      http.newCall(new Request.Builder().url(server.url("/v1/upload")).post(oneShot).build()).execute().close()
    );
    assertEquals(1, apiCalls.size());
    assertEquals(1, exchanges.size());
  }

  @Test
  void aBadConfigFileFromTheEnvFailsTheBuildWithoutARequest() throws IOException {
    Path config = dir.resolve("wif.json");
    Files.write(config, "{\"type\":\"nope\"}".getBytes(StandardCharsets.UTF_8));
    env.put("ELEVENLABS_WIF_CONFIG", config.toString());
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.CONFIG_INVALID, () ->
      ElevenLabsClient.builder().url(baseUrl()).build()
    );
    assertEquals("ElevenLabs WIF config_invalid: type must be elevenlabs_workload_identity_federation", e.getMessage());
    assertEquals(0, server.getRequestCount());
  }

  @Test
  void theWifConfigEnvIsUsedWhenNothingElseIs() throws IOException {
    Path token = dir.resolve("token");
    Files.write(token, SOURCE_TOKEN.getBytes(StandardCharsets.UTF_8));
    Path config = dir.resolve("wif.json");
    String json =
      "{\"type\":\"elevenlabs_workload_identity_federation\",\"version\":1,\"pool\":\"" +
      POOL +
      "\",\"resource\":\"" +
      RESOURCE +
      "\",\"token_source\":{\"type\":\"file\",\"path\":\"token\"}}";
    Files.write(config, json.getBytes(StandardCharsets.UTF_8));
    env.put("ELEVENLABS_WIF_CONFIG", config.toString());
    try (ElevenLabsClient client = ElevenLabsClient.builder().url(baseUrl()).logging(logConfig()).build()) {
      callUser(client, null);
    }
    assertEquals("Bearer access-1", apiCalls.get(0).getHeader("Authorization"));
    assertTrue(logs.contains("debug ElevenLabs credentials: WIF config " + config + " (pool " + POOL + ")"), logs.toString());
  }

  @Test
  void theApiKeyEnvWinsOverTheWifConfigEnv() {
    env.put("ELEVENLABS_API_KEY", "env-key");
    env.put("ELEVENLABS_WIF_CONFIG", dir.resolve("missing.json").toString());
    try (ElevenLabsClient client = ElevenLabsClient.builder().url(baseUrl()).logging(logConfig()).build()) {
      assertTrue(logs.contains("warn ELEVENLABS_API_KEY is set, so ELEVENLABS_WIF_CONFIG is ignored"), logs.toString());
      callUser(client, null);
    }
    assertEquals(0, exchanges.size());
    assertNull(apiCalls.get(0).getHeader("Authorization"));
    assertEquals("env-key", apiCalls.get(0).getHeader("xi-api-key"));
  }

  @Test
  void anAuthErrorDropsTheTokenSoTheNextConnectExchangesAnew() throws Exception {
    WorkloadIdentityAuth auth = bind(new OkHttpClient());
    server.setDispatcher(socketDispatcher("{\"message_type\":\"auth_error\",\"error\":\"invalid token\"}"));
    openAndAwaitClose(auth);
    openAndAwaitClose(auth);
    assertEquals(2, exchanges.size());
    assertEquals("Bearer access-1", apiCalls.get(0).getHeader("Authorization"));
    assertEquals("Bearer access-2", apiCalls.get(1).getHeader("Authorization"));
    assertNull(apiCalls.get(0).getHeader("xi-api-key"));
  }

  @Test
  void aSessionThatIsNotRejectedKeepsTheToken() throws Exception {
    WorkloadIdentityAuth auth = bind(new OkHttpClient());
    server.setDispatcher(socketDispatcher("{\"message_type\":\"session_started\"}"));
    openAndAwaitClose(auth);
    openAndAwaitClose(auth);
    assertEquals(1, exchanges.size());
    assertEquals(2, apiCalls.size());
  }

  private Dispatcher socketDispatcher(String firstMessage) {
    return new Dispatcher() {
      @Override
      public MockResponse dispatch(RecordedRequest request) {
        if ("/v1/oidc/token".equals(request.getRequestUrl().encodedPath())) {
          exchanges.add(request);
          return tokenResponse("access-" + exchanges.size(), 3600);
        }
        apiCalls.add(request);
        return new MockResponse().withWebSocketUpgrade(
          new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
              webSocket.send(firstMessage);
              webSocket.close(1000, "done");
            }
          }
        );
      }
    };
  }

  private void openAndAwaitClose(WorkloadIdentityAuth auth) throws InterruptedException {
    CountDownLatch closed = new CountDownLatch(1);
    WebSocket socket = auth
      .webSocketFactory()
      .create(
        new Request.Builder().url(server.url("/v1/speech-to-text/realtime")).build(),
        new WebSocketListener() {
          @Override
          public void onClosing(WebSocket webSocket, int code, String reason) {
            webSocket.close(1000, null);
            closed.countDown();
          }

          @Override
          public void onFailure(WebSocket webSocket, Throwable t, Response response) {
            closed.countDown();
          }
        }
      );
    assertTrue(closed.await(10, TimeUnit.SECONDS));
    socket.cancel();
  }

  @Test
  void aRedirectToAnotherOriginDoesNotGetTheToken() throws Exception {
    MockWebServer other = new MockWebServer();
    other.enqueue(new MockResponse().setBody("elsewhere"));
    other.start();
    try {
      apiAnswers.add(new MockResponse().setResponseCode(302).setHeader("Location", other.url("/landing")));
      OkHttpClient http = bind(new OkHttpClient()).httpClient();
      try (Response response = http.newCall(new Request.Builder().url(server.url("/v1/user")).build()).execute()) {
        assertEquals("elsewhere", response.body().string());
      }
      assertNull(other.takeRequest().getHeader("Authorization"));
    } finally {
      other.shutdown();
    }
  }

  @Test
  void aRedirectWithinTheOriginKeepsTheToken() throws Exception {
    apiAnswers.add(new MockResponse().setResponseCode(302).setHeader("Location", "/v1/landing"));
    OkHttpClient http = bind(new OkHttpClient()).httpClient();
    http.newCall(new Request.Builder().url(server.url("/v1/user")).build()).execute().close();
    assertEquals(2, apiCalls.size());
    assertEquals("/v1/landing", apiCalls.get(1).getPath());
    assertEquals("Bearer access-1", apiCalls.get(1).getHeader("Authorization"));
  }

  @Test
  void aPlainHttpRequestOffLoopbackGetsNoToken() throws Exception {
    List<Request> sent = Collections.synchronizedList(new ArrayList<>());
    WorkloadIdentityAuth auth = WorkloadIdentityAuth.bind(
      staticCredentials(),
      "https://api.example.com/",
      new OkHttpClient(),
      logger()
    );
    // An interceptor added after the WIF one sees what WIF sends, and answers in-process.
    OkHttpClient http = auth
      .httpClient()
      .newBuilder()
      .addInterceptor(chain -> {
        sent.add(chain.request());
        return new Response.Builder()
          .request(chain.request())
          .protocol(Protocol.HTTP_1_1)
          .code(200)
          .message("OK")
          .body(ResponseBody.create("{}", MediaType.get("application/json")))
          .build();
      })
      .build();

    // A different scheme is a different origin: passed through untouched, without a token or an exchange.
    http.newCall(new Request.Builder().url("http://api.example.com/v1/user").build()).execute().close();
    assertEquals(1, sent.size());
    assertNull(sent.get(0).header("Authorization"));
  }

  @Test
  void theExchangeUsesTheCallersTransport() throws Exception {
    OkHttpClient callers = new OkHttpClient.Builder()
      .addInterceptor(chain -> chain.proceed(chain.request().newBuilder().header("X-Caller-Transport", "1").build()))
      .build();
    try (
      ElevenLabsClient client = ElevenLabsClient.builder()
        .url(baseUrl())
        .httpClient(callers)
        .workloadIdentity(staticCredentials())
        .build()
    ) {
      callUser(client, null);
    }
    assertEquals("1", exchanges.get(0).getHeader("X-Caller-Transport"));
    assertNull(exchanges.get(0).getHeader("Authorization"));
    assertEquals("Bearer access-1", apiCalls.get(0).getHeader("Authorization"));
  }

  @Test
  void anExchangeRedirectIsNotFollowed() {
    exchangeAnswers.add(new MockResponse().setResponseCode(302).setHeader("Location", "/elsewhere"));
    OkHttpClient http = bind(new OkHttpClient()).httpClient();
    WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.EXCHANGE_UNAVAILABLE, () ->
      http.newCall(new Request.Builder().url(server.url("/v1/user")).build()).execute().close()
    );
    assertEquals("ElevenLabs WIF exchange_unavailable: HTTP 302", e.getMessage());
    assertEquals(0, apiCalls.size());
  }

  @Test
  void aLarge401ThatIsNotOursReachesTheCallerWhole() throws Exception {
    StringBuilder big = new StringBuilder("{\"detail\":\"");
    for (int i = 0; i < 100_000; i++) {
      big.append('x');
    }
    big.append("\"}");
    apiAnswers.add(json(401, big.toString()));
    OkHttpClient http = bind(new OkHttpClient()).httpClient();
    try (Response response = http.newCall(new Request.Builder().url(server.url("/v1/user")).build()).execute()) {
      assertEquals(401, response.code());
      assertEquals(big.toString(), response.body().string());
    }
    assertEquals(1, exchanges.size());
  }

  @Test
  void anotherOriginIsPassedThroughWithoutAnExchange() throws Exception {
    MockWebServer other = new MockWebServer();
    other.enqueue(new MockResponse().setBody("ok"));
    other.start();
    try {
      OkHttpClient http = bind(new OkHttpClient()).httpClient();
      http.newCall(new Request.Builder().url(other.url("/x")).header("xi-api-key", "kept").build()).execute().close();
      RecordedRequest request = other.takeRequest();
      assertNull(request.getHeader("Authorization"));
      assertEquals("kept", request.getHeader("xi-api-key"));
      assertEquals(0, exchanges.size());
    } finally {
      other.shutdown();
    }
  }

  @Test
  void theRealtimeClientConnectsWithTheToken() throws Exception {
    server.setDispatcher(socketDispatcher("{\"message_type\":\"session_started\"}"));
    try (ElevenLabsClient client = client(staticCredentials())) {
      com.elevenlabs.api.resources.speechtotext.websocket.SpeechToTextWebSocketClient socket = client
        .speechToText()
        .speechToTextWebSocket();
      socket.realtime().get(10, TimeUnit.SECONDS);
      socket.close();
    }
    assertEquals("Bearer access-1", apiCalls.get(0).getHeader("Authorization"));
    assertNull(apiCalls.get(0).getHeader("xi-api-key"));
  }

  @Test
  void aNewBaseUrlMovesTheExchangeAndTheTokenWithIt() throws Exception {
    MockWebServer other = new MockWebServer();
    other.setDispatcher(
      new Dispatcher() {
        @Override
        public MockResponse dispatch(RecordedRequest request) {
          return "/v1/oidc/token".equals(request.getRequestUrl().encodedPath())
            ? tokenResponse("other-access", 3600)
            : json(200, "{}");
        }
      }
    );
    other.start();
    try (ElevenLabsClient client = client(staticCredentials())) {
      callUser(client, null);
      client.setBaseUrl(other.url("/").toString());
      callUser(client, null);
      RecordedRequest exchange = other.takeRequest();
      assertEquals("/v1/oidc/token", exchange.getPath());
      RecordedRequest call = other.takeRequest();
      assertEquals("/v1/user", call.getPath());
      // The first host's token stays with the first host.
      assertEquals("Bearer other-access", call.getHeader("Authorization"));
      assertEquals(1, exchanges.size());
    } finally {
      other.shutdown();
    }
  }

  @Test
  void aPlainHttpBaseUrlSetLaterIsRefusedAndChangesNothing() {
    try (ElevenLabsClient client = client(staticCredentials())) {
      WorkloadIdentityException e = expectWif(WorkloadIdentityException.Category.CONFIG_INVALID, () ->
        client.setEnvironment(com.elevenlabs.api.core.Environment.custom("http://api.example.com/"))
      );
      assertEquals(
        "ElevenLabs WIF config_invalid: the client base URL must be https (plain http only on loopback)",
        e.getMessage()
      );
      callUser(client, null);
    }
    assertEquals("Bearer access-1", apiCalls.get(0).getHeader("Authorization"));
  }

  @Test
  void webSocketsStillGetTheOriginalHostsTokenAfterABaseUrlChange() throws Exception {
    server.setDispatcher(socketDispatcher("{\"message_type\":\"session_started\"}"));
    MockWebServer other = new MockWebServer();
    List<RecordedRequest> otherCalls = Collections.synchronizedList(new ArrayList<>());
    other.setDispatcher(
      new Dispatcher() {
        @Override
        public MockResponse dispatch(RecordedRequest request) {
          otherCalls.add(request);
          return "/v1/oidc/token".equals(request.getRequestUrl().encodedPath())
            ? tokenResponse("other-access", 3600)
            : json(200, "{}");
        }
      }
    );
    other.start();
    try (ElevenLabsClient client = client(staticCredentials())) {
      client.setBaseUrl(other.url("/").toString());
      callUser(client, null);
      // The generated realtime client still connects to the URL the client was built with.
      SpeechToTextWebSocketClient socket = client.speechToText().speechToTextWebSocket();
      socket.realtime().get(10, TimeUnit.SECONDS);
      socket.close();
    } finally {
      other.shutdown();
    }
    assertEquals("Bearer access-1", apiCalls.get(0).getHeader("Authorization"));
    assertEquals("/v1/speech-to-text/realtime", apiCalls.get(0).getRequestUrl().encodedPath());
    assertEquals("Bearer other-access", otherCalls.get(1).getHeader("Authorization"));
    assertEquals(1, exchanges.size());
  }
}
