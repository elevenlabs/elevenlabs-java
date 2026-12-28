package com.elevenlabs.api.wif;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** HTTP for the built-in sources, and the checks every source token gets. */
final class SourceHttp {

  static final int MAX_SOURCE_TOKEN_BYTES = 16 * 1024;
  static final int MAX_SOURCE_ANSWER_BYTES = 64 * 1024;
  static final long SOURCE_REQUEST_TIMEOUT_MS = 5_000;

  // Trailing data after the document is an error, as in the other SDKs.
  static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  /**
   * Reaches GitHub and STS, which may sit behind the proxy a locked-down network needs: the JVM's proxy settings
   * apply. Neither client follows redirects: a source answer is the endpoint's own or nothing.
   */
  static final OkHttpClient INTERNET = new OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .callTimeout(SOURCE_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .connectTimeout(SOURCE_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .readTimeout(SOURCE_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .writeTimeout(SOURCE_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    .build();

  /**
   * Reaches link-local metadata and container credential endpoints, which a proxy cannot reach: one in the same
   * cloud would answer with its own instance's identity.
   */
  static final OkHttpClient METADATA = INTERNET.newBuilder().proxy(Proxy.NO_PROXY).build();

  private SourceHttp() {}

  /** The body of a 200, cut off at 64 KB; {@code what} names the endpoint in errors. */
  static byte[] send(OkHttpClient client, Request request, String where, String what) {
    try (Response response = client.newCall(request).execute()) {
      if (response.code() != 200) {
        throw WorkloadIdentityException.sourceUnavailable(what + " answered HTTP " + response.code());
      }
      ResponseBody body = response.body();
      return body == null ? new byte[0] : Files2.readAtMost(body.byteStream(), MAX_SOURCE_ANSWER_BYTES);
    } catch (IOException e) {
      throw requestFailed(where, e);
    }
  }

  /** Names the kind of failure only: transport errors carry URLs, which must not reach messages. */
  static WorkloadIdentityException requestFailed(String where, IOException e) {
    if (e instanceof InterruptedIOException) {
      return WorkloadIdentityException.sourceUnavailable(where + ": timed out");
    }
    return WorkloadIdentityException.sourceUnavailable(where + ": request failed");
  }

  /** The string field of a JSON object, or null. */
  static String jsonString(byte[] body, String field) {
    try {
      JsonNode node = JSON.readTree(body);
      JsonNode value = node == null ? null : node.get(field);
      return value != null && value.isTextual() ? value.asText() : null;
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  static String utf8(byte[] data) {
    return new String(data, StandardCharsets.UTF_8);
  }

  /** Trims and checks the value is one compact JWS under 16 KB, without quoting it on failure. */
  static String checkJws(String where, String value) {
    String token = value.trim();
    if (token.getBytes(StandardCharsets.UTF_8).length > MAX_SOURCE_TOKEN_BYTES) {
      throw WorkloadIdentityException.sourceUnavailable(where + " returned a token over 16 KB");
    }
    String[] parts = token.split("\\.", -1);
    if (parts.length != 3) {
      throw WorkloadIdentityException.sourceUnavailable(where + " did not return a single JWS");
    }
    for (String part : parts) {
      if (!isBase64Url(part)) {
        throw WorkloadIdentityException.sourceUnavailable(where + " did not return a single JWS");
      }
    }
    return token;
  }

  private static boolean isBase64Url(String part) {
    if (part.isEmpty()) {
      return false;
    }
    for (int i = 0; i < part.length(); i++) {
      char c = part.charAt(i);
      boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
      if (!ok) {
        return false;
      }
    }
    try {
      Base64.getUrlDecoder().decode(part);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }
}
