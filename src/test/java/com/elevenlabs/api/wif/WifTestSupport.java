package com.elevenlabs.api.wif;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.elevenlabs.api.core.ILogger;
import com.elevenlabs.api.core.LogConfig;
import com.elevenlabs.api.core.LogLevel;
import com.elevenlabs.api.core.Logger;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import okhttp3.mockwebserver.MockResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/** Shared fixtures: an injected environment, a test clock, a recording logger and canned exchange answers. */
abstract class WifTestSupport {

  static final String POOL = "urn:elevenlabs-xi:workload_identity_federation:p";
  static final String RESOURCE = "urn:elevenlabs-xi:api_key:k";
  static final String SOURCE_TOKEN = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ3b3JrbG9hZCJ9.c2lnbmF0dXJl";

  @TempDir
  Path dir;

  final Map<String, String> env = new ConcurrentHashMap<>();
  final List<String> logs = Collections.synchronizedList(new ArrayList<>());
  private Path clock;

  @BeforeEach
  void injectEnvironment() {
    Env.lookup = env::get;
    WifClock.reset();
  }

  @AfterEach
  void restoreEnvironment() {
    Env.lookup = System::getenv;
    WifClock.nanoTime = System::nanoTime;
    WifClock.wallMillis = System::currentTimeMillis;
    WifClock.reset();
  }

  /** Starts the test clock at {@code value} seconds. */
  void clock(double value) {
    if (clock == null) {
      clock = dir.resolve("clock");
      env.put(WifClock.TEST_CLOCK_ENV, clock.toString());
    }
    try {
      Path tmp = dir.resolve("clock.tmp");
      Files.write(tmp, Double.toString(value).getBytes(StandardCharsets.UTF_8));
      Files.move(tmp, clock, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  LogConfig logConfig() {
    return LogConfig.builder()
      .level(LogLevel.DEBUG)
      .silent(false)
      .logger(
        new ILogger() {
          @Override
          public void debug(String message) {
            logs.add("debug " + message);
          }

          @Override
          public void info(String message) {
            logs.add("info " + message);
          }

          @Override
          public void warn(String message) {
            logs.add("warn " + message);
          }

          @Override
          public void error(String message) {
            logs.add("error " + message);
          }
        }
      )
      .build();
  }

  Logger logger() {
    return Logger.from(logConfig());
  }

  WorkloadIdentityCredentials credentials(TokenSource source) {
    return WorkloadIdentityCredentials.builder().pool(POOL).resource(RESOURCE).tokenSource(source).build();
  }

  WorkloadIdentityCredentials staticCredentials() {
    return credentials(() -> SOURCE_TOKEN);
  }

  static MockResponse tokenResponse(String accessToken, int expiresIn) {
    return json(
      200,
      "{\"access_token\":\"" +
      accessToken +
      "\",\"expires_in\":" +
      expiresIn +
      ",\"issued_token_type\":\"urn:ietf:params:oauth:token-type:access_token\"," +
      "\"token_type\":\"Bearer\",\"scope\":\"\"}"
    );
  }

  static MockResponse json(int status, String body) {
    return new MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body);
  }

  static MockResponse invalidWifToken() {
    return json(401, "{\"detail\":{\"status\":\"invalid_wif_token\",\"message\":\"expired\"}}");
  }

  static Map<String, String> form(String body) {
    Map<String, String> fields = new HashMap<>();
    for (String pair : body.split("&")) {
      String[] kv = pair.split("=", 2);
      try {
        fields.put(
          java.net.URLDecoder.decode(kv[0], "UTF-8"),
          kv.length > 1 ? java.net.URLDecoder.decode(kv[1], "UTF-8") : ""
        );
      } catch (java.io.UnsupportedEncodingException e) {
        throw new AssertionError(e);
      }
    }
    return fields;
  }

  /** Runs {@code action}, expecting a WIF error of {@code category} somewhere in the cause chain. */
  static WorkloadIdentityException expectWif(WorkloadIdentityException.Category category, ThrowingRunnable action) {
    try {
      action.run();
    } catch (Throwable t) {
      WorkloadIdentityException wif = WorkloadIdentityException.find(t).orElse(null);
      if (wif == null) {
        throw new AssertionError("expected a WIF " + category.value() + " error", t);
      }
      assertEquals(category, wif.category(), wif.getMessage());
      return wif;
    }
    return fail("expected a WIF " + category.value() + " error");
  }

  interface ThrowingRunnable {
    void run() throws Throwable;
  }
}
