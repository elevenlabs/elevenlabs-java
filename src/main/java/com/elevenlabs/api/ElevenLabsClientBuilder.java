package com.elevenlabs.api;

import com.elevenlabs.api.core.ClientOptions;
import com.elevenlabs.api.core.Environment;
import com.elevenlabs.api.core.LogConfig;
import com.elevenlabs.api.core.Logger;
import com.elevenlabs.api.wif.WorkloadIdentityAuth;
import com.elevenlabs.api.wif.WorkloadIdentityCredentials;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;

/**
 * Builder for {@link ElevenLabsClient}. Takes the same options as {@link ElevenlabsApiClientBuilder};
 * the setters are overridden so that a chain ending in {@link #build()} keeps the
 * {@link ElevenLabsClient} type, and so that {@link #workloadIdentity} can see them.
 *
 * <p>Hand-written (see {@code .fernignore}).
 */
public class ElevenLabsClientBuilder extends ElevenlabsApiClientBuilder {

  // The generated builder's fields are private, so the values WIF needs are recorded here too.
  private boolean apiKeyPassed;
  private WorkloadIdentityCredentials workloadIdentity;
  private Environment environment = Environment.DEFAULT;
  private String url;
  private Optional<Integer> timeout = Optional.empty();
  private OkHttpClient httpClient;
  private Optional<LogConfig> logging = Optional.empty();
  /** Set by build() in WIF mode: the client WIF sends through, and whether the SDK must close it. */
  private WorkloadIdentityAuth wif;
  private OkHttpClient ownedTransport;

  @Override
  public ElevenLabsClientBuilder apiKey(String apiKey) {
    super.apiKey(apiKey);
    this.apiKeyPassed = apiKey != null && !apiKey.isEmpty();
    return this;
  }

  /**
   * Authenticates with workload identity federation instead of an API key: the client exchanges a token from the
   * credentials' source for a short-lived ElevenLabs token and refreshes it before it expires. Can't be combined
   * with {@link #apiKey}. Without either, the client uses ELEVENLABS_API_KEY, then the config file
   * ELEVENLABS_WIF_CONFIG names.
   */
  public ElevenLabsClientBuilder workloadIdentity(WorkloadIdentityCredentials credentials) {
    this.workloadIdentity = credentials;
    return this;
  }

  @Override
  public ElevenLabsClientBuilder environment(Environment environment) {
    super.environment(environment);
    this.environment = environment;
    this.url = null;
    return this;
  }

  @Override
  public ElevenLabsClientBuilder url(String url) {
    super.url(url);
    this.url = url;
    return this;
  }

  @Override
  public ElevenLabsClientBuilder timeout(int timeout) {
    super.timeout(timeout);
    this.timeout = Optional.of(timeout);
    return this;
  }

  @Override
  public ElevenLabsClientBuilder maxRetries(int maxRetries) {
    super.maxRetries(maxRetries);
    return this;
  }

  @Override
  public ElevenLabsClientBuilder initialRetryDelayMillis(long initialRetryDelayMillis) {
    super.initialRetryDelayMillis(initialRetryDelayMillis);
    return this;
  }

  @Override
  public ElevenLabsClientBuilder maxRetryDelayMillis(long maxRetryDelayMillis) {
    super.maxRetryDelayMillis(maxRetryDelayMillis);
    return this;
  }

  @Override
  public ElevenLabsClientBuilder retryJitterFactor(double retryJitterFactor) {
    super.retryJitterFactor(retryJitterFactor);
    return this;
  }

  @Override
  public ElevenLabsClientBuilder httpClient(OkHttpClient httpClient) {
    super.httpClient(httpClient);
    this.httpClient = httpClient;
    return this;
  }

  @Override
  public ElevenLabsClientBuilder logging(LogConfig logging) {
    super.logging(logging);
    this.logging = Optional.ofNullable(logging);
    return this;
  }

  @Override
  public ElevenLabsClientBuilder addHeader(String name, String value) {
    super.addHeader(name, value);
    return this;
  }

  /**
   * Builds the client. Throws {@link com.elevenlabs.api.wif.WorkloadIdentityException} (config_invalid) when both an
   * API key and WIF credentials are passed, the WIF config is invalid, or the base URL isn't https in WIF mode.
   */
  @Override
  public ElevenLabsClient build() {
    validateConfiguration();
    Logger logger = Logger.from(logging);
    Optional<WorkloadIdentityCredentials> credentials = WorkloadIdentityAuth.resolve(
      apiKeyPassed,
      workloadIdentity,
      logger
    );
    if (!credentials.isPresent() && !apiKeyPassed) {
      // Send the key the precedence check saw: one lookup decides both which credential and which key.
      String key = WorkloadIdentityAuth.environmentApiKey();
      if (key != null) {
        super.apiKey(key);
      }
    }
    wif = null;
    ownedTransport = null;
    if (credentials.isPresent()) {
      OkHttpClient transport = httpClient;
      if (transport == null) {
        // The same defaults ClientOptions uses when it builds the client itself.
        int seconds = timeout.orElse(240);
        transport = new OkHttpClient.Builder()
          .callTimeout(seconds, TimeUnit.SECONDS)
          .connectTimeout(seconds, TimeUnit.SECONDS)
          .readTimeout(seconds, TimeUnit.SECONDS)
          .writeTimeout(seconds, TimeUnit.SECONDS)
          .build();
        ownedTransport = transport;
      }
      String baseUrl = url != null ? url : environment.getUrl();
      wif = WorkloadIdentityAuth.bind(credentials.get(), baseUrl, transport, logger);
    }
    OkHttpClient owned = ownedTransport;
    return new ElevenLabsClient(buildClientOptions(), wif, owned == null ? null : () -> shutdown(owned));
  }

  /** In WIF mode, sends no API key: the interceptor adds the token. */
  @Override
  protected void setCustomHeaders(ClientOptions.Builder builder) {
    if (wif == null) {
      super.setCustomHeaders(builder);
    }
  }

  @Override
  protected void setAdditional(ClientOptions.Builder builder) {
    super.setAdditional(builder);
    if (wif != null) {
      builder.httpClient(wif.httpClient());
      builder.webSocketFactory(wif.webSocketFactory());
    }
  }

  private static void shutdown(OkHttpClient client) {
    client.dispatcher().executorService().shutdown();
    client.connectionPool().evictAll();
  }
}
