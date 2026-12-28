package com.elevenlabs.api.wif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.elevenlabs.api.ElevenLabsClient;
import com.elevenlabs.api.ElevenLabsClientBuilder;
import com.elevenlabs.api.core.ElevenlabsApiApiException;
import com.elevenlabs.api.core.RequestOptions;
import com.elevenlabs.api.resources.speechtotext.websocket.SpeechToTextWebSocketClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Runs the shared WIF conformance scenarios against the real client.
 *
 * <p>Needs the conformance repo: WIF_CONFORMANCE_DIR (default ~/elevenlabs/wif-conformance or ../wif-conformance)
 * with Go installed, or WIF_CONFORMANCE_URL pointing at an already running fake server plus WIF_CONFORMANCE_DIR for
 * the scenarios. Skipped when neither is there.
 */
class ConformanceTest extends WifTestSupport {

  private static final double CLOCK_START = 1000;
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final OkHttpClient CONTROL = new OkHttpClient();
  private static Process server;

  private final List<String> messages = Collections.synchronizedList(new ArrayList<>());

  @AfterAll
  static void stopServer() {
    if (server != null) {
      server.destroy();
    }
  }

  private static Path conformanceDir() {
    String configured = System.getenv("WIF_CONFORMANCE_DIR");
    if (configured != null && !configured.isEmpty()) {
      return Paths.get(configured);
    }
    for (Path candidate : new Path[] {
      Paths.get("..", "..", "wif-conformance"),
      Paths.get("..", "wif-conformance"),
      Paths.get(System.getProperty("user.home"), "elevenlabs", "wif-conformance"),
    }) {
      if (Files.exists(candidate.resolve("go.mod"))) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    return Paths.get("..", "..", "wif-conformance");
  }

  private static String startServer(Path dir, Path tmp) throws Exception {
    String url = System.getenv("WIF_CONFORMANCE_URL");
    if (url != null && !url.isEmpty()) {
      return url;
    }
    Assumptions.assumeTrue(Files.exists(dir.resolve("go.mod")), "conformance repo not found at " + dir);
    Path binary = tmp.resolve("wif-fake-server");
    Process build;
    try {
      build = new ProcessBuilder("go", "build", "-o", binary.toString(), "./cmd/wif-fake-server")
        .directory(dir.toFile())
        .redirectErrorStream(true)
        .start();
    } catch (IOException e) {
      Assumptions.abort("go is not installed");
      return null;
    }
    String output = read(build);
    assertEquals(0, build.waitFor(), "building the fake server:\n" + output);
    server = new ProcessBuilder(binary.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    BufferedReader stdout = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));
    String line = stdout.readLine();
    JsonNode listening = line == null ? null : JSON.readTree(line).get("listening");
    if (listening == null) {
      fail("fake server printed " + line);
    }
    return listening.asText();
  }

  private static String read(Process process) throws IOException {
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      return reader.lines().collect(Collectors.joining("\n"));
    }
  }

  @TestFactory
  List<DynamicTest> conformance() throws Exception {
    Path root = conformanceDir();
    List<Path> paths = new ArrayList<>();
    if (Files.isDirectory(root.resolve("scenarios"))) {
      try (DirectoryStream<Path> stream = Files.newDirectoryStream(root.resolve("scenarios"), "*.json")) {
        stream.forEach(paths::add);
      }
    }
    Assumptions.assumeFalse(paths.isEmpty(), "no scenarios at " + root);
    Collections.sort(paths);
    String serverUrl = startServer(root, Files.createTempDirectory("wif-conformance"));
    List<DynamicTest> tests = new ArrayList<>();
    for (Path path : paths) {
      JsonNode scenario = JSON.readTree(path.toFile());
      tests.add(DynamicTest.dynamicTest(scenario.get("id").asText(), () -> runScenario(serverUrl, (ObjectNode) scenario)));
    }
    return tests;
  }

  private void runScenario(String serverUrl, ObjectNode scenario) throws Exception {
    Path runDir = Files.createTempDirectory(dir, "run");
    env.clear();
    logs.clear();
    messages.clear();
    JsonNode driver = scenario.path("driver");
    JsonNode setup = reset(serverUrl, scenario);
    setup.path("env").fields().forEachRemaining(e -> env.put(e.getKey(), e.getValue().asText()));
    driver.path("env").fields().forEachRemaining(e -> env.put(e.getKey(), e.getValue().asText()));
    double[] now = { CLOCK_START };
    Path clockFile = runDir.resolve("clock");
    writeClock(clockFile, now[0]);
    env.put(WifClock.TEST_CLOCK_ENV, clockFile.toString());

    Path configPath = runDir.resolve("wif.json");
    Files.write(configPath, JSON.writeValueAsBytes(config(scenario, runDir, setup.path("source_token").asText())));
    if (driver.path("env_config").asBoolean(false)) {
      env.put("ELEVENLABS_WIF_CONFIG", configPath.toString());
    }

    ElevenLabsClientBuilder builder = ElevenLabsClient.builder().url(setup.get("base_url").asText()).logging(logConfig());
    if ("api_key_arg".equals(driver.path("client").asText())) {
      builder.apiKey(driver.path("api_key").asText());
    } else if (!driver.path("env_config").asBoolean(false)) {
      builder.workloadIdentity(WorkloadIdentityCredentials.fromFile(configPath));
    }
    // With env_config and no explicit client, the client must find ELEVENLABS_WIF_CONFIG on its own, so the
    // environment precedence is what runs (as in the JS driver). ELEVENLABS_API_KEY comes from the same lookup.
    try (ElevenLabsClient client = builder.build()) {
      for (JsonNode step : driver.path("steps")) {
        String expected = step.has("expect")
          ? (step.get("expect").isTextual() ? step.get("expect").asText() : step.get("expect").toString())
          : "ok";
        if (step.has("advance_clock")) {
          now[0] += step.get("advance_clock").asDouble();
          writeClock(clockFile, now[0]);
        } else if (step.has("websocket")) {
          assertEquals("/v1/speech-to-text/realtime", step.get("websocket").asText());
          assertEquals(expected, openWebSocket(client), "websocket");
        } else {
          assertEquals("GET /v1/user", step.get("call").asText());
          int n = Math.max(step.path("parallel").asInt(1), 1);
          String[] outcomes = new String[n];
          List<Thread> threads = new ArrayList<>();
          for (int i = 0; i < n; i++) {
            int index = i;
            Thread thread = new Thread(() -> outcomes[index] = callUser(client));
            thread.start();
            threads.add(thread);
          }
          for (Thread thread : threads) {
            thread.join(60_000);
          }
          for (String got : outcomes) {
            assertEquals(expected, got, "outcomes " + String.join(", ", outcomes));
          }
        }
      }
    }
    checkReport(serverUrl);
  }

  private static JsonNode reset(String serverUrl, ObjectNode scenario) throws IOException {
    ObjectNode serverHalf = scenario.deepCopy();
    serverHalf.remove("driver");
    Request request = new Request.Builder()
      .url(serverUrl + "/_control/reset")
      .post(RequestBody.create(JSON.writeValueAsBytes(serverHalf), MediaType.get("application/json")))
      .build();
    try (Response response = CONTROL.newCall(request).execute()) {
      assertEquals(200, response.code(), "reset");
      return JSON.readTree(response.body().bytes());
    }
  }

  private static ObjectNode config(JsonNode scenario, Path runDir, String sourceToken) throws IOException {
    ObjectNode tokenSource = JSON.createObjectNode();
    String kind = scenario.path("source").path("type").asText();
    if ("static".equals(kind)) {
      Files.write(runDir.resolve("source-token"), sourceToken.getBytes(StandardCharsets.UTF_8));
      tokenSource.put("type", "file").put("path", "source-token");
    } else {
      tokenSource.put("type", "github".equals(kind) ? "github_actions" : kind);
      String audience = scenario.path("source").path("audience").asText("");
      if (!audience.isEmpty()) {
        tokenSource.put("audience", audience);
      }
    }
    ObjectNode config = JSON.createObjectNode()
      .put("type", "elevenlabs_workload_identity_federation")
      .put("version", 1)
      .put("pool", scenario.path("pool").asText())
      .put("resource", scenario.path("resource").asText());
    config.set("token_source", tokenSource);
    String scope = scenario.path("scope").asText("");
    if (!scope.isEmpty()) {
      config.put("scope", scope);
    }
    return config;
  }

  private static void writeClock(Path clock, double value) throws IOException {
    Path tmp = clock.resolveSibling("clock.tmp");
    String text = value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
    Files.write(tmp, text.getBytes(StandardCharsets.UTF_8));
    Files.move(tmp, clock, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  /** The generated endpoint; it can't parse the fake API's body, which still means HTTP succeeded. */
  private String callUser(ElevenLabsClient client) {
    try {
      client.user().get(RequestOptions.builder().maxRetries(0).build());
      return "ok";
    } catch (RuntimeException e) {
      return classify(e);
    }
  }

  private String classify(Throwable e) {
    java.util.Optional<WorkloadIdentityException> wif = WorkloadIdentityException.find(e);
    if (wif.isPresent()) {
      messages.add(wif.get().getMessage());
      messages.add(String.valueOf(e.getMessage()));
      return wif.get().category().value();
    }
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof ElevenlabsApiApiException) {
        messages.add(t.getMessage());
        return Integer.toString(((ElevenlabsApiApiException) t).statusCode());
      }
      if (t instanceof com.fasterxml.jackson.core.JacksonException) {
        return "ok";
      }
    }
    messages.add(String.valueOf(e.getMessage()));
    return "error: " + e;
  }

  /** Opens a socket through the SDK's own connect path and closes it right after the handshake. */
  private String openWebSocket(ElevenLabsClient client) {
    SpeechToTextWebSocketClient socket = client.speechToText().speechToTextWebSocket();
    try {
      socket.realtime().get(30, TimeUnit.SECONDS);
      return "ok";
    } catch (ExecutionException e) {
      return classify(e.getCause());
    } catch (Exception e) {
      return classify(e);
    } finally {
      socket.close();
    }
  }

  private void checkReport(String serverUrl) throws IOException {
    JsonNode report;
    try (Response response = CONTROL.newCall(new Request.Builder().url(serverUrl + "/_control/report").build()).execute()) {
      report = JSON.readTree(response.body().bytes());
    }
    if (!report.path("passed").asBoolean()) {
      List<String> failures = new ArrayList<>();
      report.path("failures").forEach(f -> failures.add(f.asText()));
      fail("conformance failures:\n" + String.join("\n", failures));
    }
    String visible;
    synchronized (logs) {
      visible = String.join("\n", logs);
    }
    synchronized (messages) {
      visible += "\n" + String.join("\n", messages);
    }
    int leaked = 0;
    for (Iterator<JsonNode> secrets = report.path("secrets").elements(); secrets.hasNext();) {
      String secret = secrets.next().asText();
      if (!secret.isEmpty() && visible.contains(secret)) {
        leaked++;
      }
    }
    // Report a count only: the failure message must not repeat the leaked values.
    assertTrue(leaked == 0, leaked + " credential(s) leaked into logs or errors");
  }
}
