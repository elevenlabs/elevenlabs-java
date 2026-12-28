package com.elevenlabs.api.wif;

import com.elevenlabs.api.core.Logger;
import com.elevenlabs.api.core.WebSocketFactory;
import java.util.Optional;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/**
 * Wires workload identity federation into a client; {@code ElevenLabsClientBuilder} uses it. Not meant to be
 * called directly: pass credentials to {@code ElevenLabsClient.builder().workloadIdentity(...)} instead.
 */
public final class WorkloadIdentityAuth {

  static final String API_KEY_ENV = "ELEVENLABS_API_KEY";

  private final WorkloadIdentityCredentials credentials;
  private final OkHttpClient transport;
  private final Logger logger;
  private final OkHttpClient httpClient;
  private final WorkloadIdentityInterceptor interceptor;

  private WorkloadIdentityAuth(
    WorkloadIdentityCredentials credentials,
    OkHttpClient transport,
    Logger logger,
    HttpUrl baseUrl
  ) {
    this.credentials = credentials;
    this.transport = transport;
    this.logger = logger;
    this.interceptor = new WorkloadIdentityInterceptor(baseUrl, newManager(baseUrl));
    this.httpClient = transport.newBuilder().addInterceptor(interceptor).build();
  }

  private TokenManager newManager(HttpUrl baseUrl) {
    return new TokenManager(new Exchanger(baseUrl, credentials, transport), logger);
  }

  /** ELEVENLABS_API_KEY, read the way {@link #resolve} reads it; null when unset or empty. */
  public static String environmentApiKey() {
    return Env.get(API_KEY_ENV);
  }

  /**
   * Applies the credential precedence: an API key or WIF credentials passed to the builder, then
   * ELEVENLABS_API_KEY, then the config file ELEVENLABS_WIF_CONFIG names. Returns the credentials to use, or
   * empty for API key mode.
   */
  public static Optional<WorkloadIdentityCredentials> resolve(
    boolean apiKeyPassed,
    WorkloadIdentityCredentials credentials,
    Logger logger
  ) {
    if (credentials != null) {
      if (apiKeyPassed) {
        throw WorkloadIdentityException.configInvalid(
          "pass either an API key or workload identity credentials, not both"
        );
      }
      return Optional.of(credentials);
    }
    if (apiKeyPassed) {
      logger.debug("ElevenLabs credentials: argument");
      return Optional.empty();
    }
    if (Env.get(API_KEY_ENV) != null) {
      logger.debug("ElevenLabs credentials: env " + API_KEY_ENV);
      if (Env.get(WorkloadIdentityCredentials.CONFIG_ENV) != null) {
        logger.warn(API_KEY_ENV + " is set, so " + WorkloadIdentityCredentials.CONFIG_ENV + " is ignored");
      }
      return Optional.empty();
    }
    return WorkloadIdentityCredentials.fromEnv();
  }

  /**
   * Binds the credentials to a base URL, with its own token cache; requests through {@link #httpClient()} carry
   * the token. {@code transport} is the client to send through (the caller's, or a default one); it is not
   * changed.
   */
  public static WorkloadIdentityAuth bind(
    WorkloadIdentityCredentials credentials,
    String baseUrl,
    OkHttpClient transport,
    Logger logger
  ) {
    Urls.requireHttpsOrLoopback(baseUrl, "the client base URL");
    logger.debug("ElevenLabs credentials: " + credentials.origin() + " (pool " + credentials.pool() + ")");
    return new WorkloadIdentityAuth(credentials, transport, logger, HttpUrl.parse(baseUrl));
  }

  /**
   * Moves WIF to a new base URL: its exchange goes to that host, with its own token cache, so a token from one host
   * never goes to another. Earlier base URLs keep their tokens: the WebSocket clients still use the one the client
   * was built with. Throws config_invalid, changing nothing, unless the URL is https (plain http only on loopback).
   */
  public synchronized void rebind(String baseUrl) {
    Urls.requireHttpsOrLoopback(baseUrl, "the client base URL");
    HttpUrl base = HttpUrl.parse(baseUrl);
    WorkloadIdentityInterceptor.Binding known = interceptor.find(base);
    interceptor.rebind(known != null ? known : new WorkloadIdentityInterceptor.Binding(base, newManager(base)));
  }

  /** The transport with the WIF interceptor added. */
  public OkHttpClient httpClient() {
    return httpClient;
  }

  /** Opens WebSockets through {@link #httpClient()}, dropping the token when the server answers auth_error. */
  public WebSocketFactory webSocketFactory() {
    return (request, listener) -> {
      // ws/wss URLs: OkHttp maps them to http/https, and so does the origin check.
      TokenManager manager = interceptor.managerFor(request.url());
      return httpClient.newWebSocket(request, manager == null ? listener : new AuthErrorWatcher(listener, manager));
    };
  }

  TokenManager manager() {
    return interceptor.manager();
  }
}
