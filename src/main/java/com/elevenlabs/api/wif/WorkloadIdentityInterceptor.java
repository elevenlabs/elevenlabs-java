package com.elevenlabs.api.wif;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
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

  /** The base URL whose origin gets the token, and that base URL's token cache; replaced together. */
  static final class Binding {

    final HttpUrl baseUrl;
    final TokenManager manager;

    Binding(HttpUrl baseUrl, TokenManager manager) {
      this.baseUrl = baseUrl;
      this.manager = manager;
    }
  }

  private volatile Binding binding;

  WorkloadIdentityInterceptor(HttpUrl baseUrl, TokenManager manager) {
    this.binding = new Binding(baseUrl, manager);
  }

  Binding binding() {
    return binding;
  }

  void rebind(Binding binding) {
    this.binding = binding;
  }

  TokenManager manager() {
    return binding.manager;
  }

  @Override
  public Response intercept(Chain chain) throws IOException {
    Request request = chain.request();
    Binding current = binding; // one binding per request, even if the base URL changes meanwhile
    // Only the API's own origin gets the token: the same client may reach other hosts.
    if (!Urls.sameOrigin(request.url(), current.baseUrl)) {
      return chain.proceed(request);
    }
    try {
      return send(chain, request, current.manager);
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
