package com.elevenlabs.api.wif;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Sends the WIF token, never xi-api-key, and retries once with a fresh token on a 401 invalid_wif_token.
 *
 * <p>An application interceptor: OkHttp follows redirects below it and drops Authorization on a hop to another
 * scheme, host or port, so the token never follows a redirect off the API's origin.
 */
final class WorkloadIdentityInterceptor implements Interceptor {

  private static final String INVALID_WIF_TOKEN = "invalid_wif_token";
  private static final long MAX_UNAUTHORIZED_PEEK = 64 * 1024;

  /** A base URL whose origin gets the token, and that base URL's own token cache. */
  static final class Binding {

    final HttpUrl baseUrl;
    final TokenManager manager;

    Binding(HttpUrl baseUrl, TokenManager manager) {
      this.baseUrl = baseUrl;
      this.manager = manager;
    }
  }

  /**
   * Every base URL the client was bound to, the current one first. Earlier ones stay: the generated WebSocket
   * clients keep the URL the client was built with, so its origin still needs its token after setBaseUrl.
   */
  private volatile List<Binding> bindings;

  WorkloadIdentityInterceptor(HttpUrl baseUrl, TokenManager manager) {
    this.bindings = Collections.singletonList(new Binding(baseUrl, manager));
  }

  /** The binding for {@code baseUrl}, if the client was ever bound to it. */
  Binding find(HttpUrl baseUrl) {
    for (Binding binding : bindings) {
      if (binding.baseUrl.equals(baseUrl)) {
        return binding;
      }
    }
    return null;
  }

  /** Makes {@code binding} the current one; called with the owner's lock held. */
  void rebind(Binding binding) {
    List<Binding> next = new ArrayList<>();
    next.add(binding);
    for (Binding earlier : bindings) {
      if (!earlier.baseUrl.equals(binding.baseUrl)) {
        next.add(earlier);
      }
    }
    this.bindings = Collections.unmodifiableList(next);
  }

  TokenManager manager() {
    return bindings.get(0).manager;
  }

  /** The token cache for requests to {@code url}'s origin; the current base URL wins when several match. */
  TokenManager managerFor(HttpUrl url) {
    for (Binding binding : bindings) {
      if (Urls.sameOrigin(url, binding.baseUrl)) {
        return binding.manager;
      }
    }
    return null;
  }

  @Override
  public Response intercept(Chain chain) throws IOException {
    Request request = chain.request();
    // Only the API's own origins get the token: the same client may reach other hosts. One cache per request, even
    // if the base URL changes meanwhile.
    TokenManager manager = managerFor(request.url());
    if (manager == null) {
      return chain.proceed(request);
    }
    try {
      return send(chain, request, manager);
    } catch (WorkloadIdentityException e) {
      throw new WifIOException(e);
    }
  }

  private Response send(Chain chain, Request request, TokenManager manager) throws IOException {
    // Checked on every request, not only the base URL: the token must never go out in cleartext.
    if (!Urls.isHttpsOrLoopback(request.url())) {
      throw WorkloadIdentityException.configInvalid("the request URL must be https (plain http only on loopback)");
    }
    String token = manager.get(() -> chain.call().isCanceled());
    Response response = chain.proceed(withToken(request, token));
    if (!isInvalidWifToken(response)) {
      return response;
    }
    response.close();
    manager.invalidate(token);

    RequestBody body = request.body();
    if (body != null && body.isOneShot()) {
      throw WorkloadIdentityException.tokenRejected("the token expired and the request body cannot be replayed");
    }
    token = manager.get(() -> chain.call().isCanceled());
    response = chain.proceed(withToken(request, token));
    if (isInvalidWifToken(response)) {
      response.close();
      manager.invalidate(token); // so the next request exchanges again instead of sending it
      throw WorkloadIdentityException.tokenRejected("the API rejected a fresh token");
    }
    return response;
  }

  private static Request withToken(Request request, String token) {
    return request.newBuilder().removeHeader("xi-api-key").header("Authorization", "Bearer " + token).build();
  }

  /** Reads a bounded prefix of a 401's body only, leaving it readable: reading others would break streams. */
  private static boolean isInvalidWifToken(Response response) throws IOException {
    if (response.code() != 401) {
      return false;
    }
    try {
      JsonNode body = SourceHttp.JSON.readTree(response.peekBody(MAX_UNAUTHORIZED_PEEK).bytes());
      JsonNode detail = body == null ? null : body.get("detail");
      JsonNode status = detail == null ? null : detail.get("status");
      return status != null && status.isTextual() && INVALID_WIF_TOKEN.equals(status.asText());
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** Carries a WIF failure through OkHttp, which lets interceptors throw IOException only. */
  static final class WifIOException extends IOException {

    private static final long serialVersionUID = 1L;

    WifIOException(WorkloadIdentityException cause) {
      super(cause.getMessage(), cause);
    }
  }
}
