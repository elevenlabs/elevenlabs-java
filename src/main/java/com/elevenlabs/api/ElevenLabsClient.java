package com.elevenlabs.api;

import com.elevenlabs.api.agentbuilder.AgentsClientWrapper;
import com.elevenlabs.api.core.ApiConfig;
import com.elevenlabs.api.core.ClientOptions;
import com.elevenlabs.api.core.DefaultHeadersInterceptor;
import com.elevenlabs.api.core.Logger;
import com.elevenlabs.api.core.LoggingInterceptor;
import com.elevenlabs.api.core.RetryInterceptor;
import com.elevenlabs.api.speechengine.SpeechEngineClientWrapper;
import com.elevenlabs.api.wif.WorkloadIdentityAuth;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;

/**
 * The ElevenLabs client, with the hand-written helpers wired in. Everything on the generated
 * {@link ElevenlabsApiClient} works the same; {@link #speechEngine()} additionally returns a
 * {@link SpeechEngineClientWrapper}, whose {@code create}/{@code get}/{@code update}/{@code duplicate}
 * return a {@link com.elevenlabs.api.speechengine.SpeechEngineResource} that can host the engine's
 * WebSocket server, and {@link #agents()} returns an {@link AgentsClientWrapper}, which adds
 * {@code push} and {@code pull} for agents written as code.
 *
 * <pre>{@code
 * ElevenLabsClient client = ElevenLabsClient.builder().build(); // reads ELEVENLABS_API_KEY
 * SpeechEngineResource engine = client.speechEngine().get("seng_123");
 * AgentPushResult pushed = client.agents().push(agent);
 * }</pre>
 *
 * <p>Hand-written (see {@code .fernignore}): the generator emits only {@link ElevenlabsApiClient}.
 * Mirrors {@code ElevenLabsClient} in the TypeScript SDK, which wraps the generated client the same
 * way.
 */
public class ElevenLabsClient extends ElevenlabsApiClient {

  private final ApiConfig speechEngineConfig;
  private final SpeechEngineClientWrapper speechEngineClient;
  private final AgentsClientWrapper agentsClient;
  private final WorkloadIdentityAuth wif;
  private final Runnable onClose;

  /** Constructs the client from client options; most callers use {@link #builder()}. */
  public ElevenLabsClient(ClientOptions clientOptions) {
    this(clientOptions, null, null);
  }

  /** {@code wif} is set in WIF mode; {@code onClose} releases what the builder created (the WIF transport). */
  ElevenLabsClient(ClientOptions clientOptions, WorkloadIdentityAuth wif, Runnable onClose) {
    super(clientOptions);
    this.wif = wif;
    this.onClose = onClose;
    // One config and HTTP client for the hand-written wrappers, built like the generated root's.
    this.speechEngineConfig = clientOptions.toSdkConfig();
    OkHttpClient wrapperHttpClient = sdkHttpClient(speechEngineConfig);
    this.speechEngineClient = new SpeechEngineClientWrapper(
      wrapperHttpClient,
      speechEngineConfig,
      clientOptions,
      clientOptions.headers(null).get("xi-api-key")
    );
    this.agentsClient = new AgentsClientWrapper(wrapperHttpClient, speechEngineConfig, clientOptions);
  }

  /** Returns a builder for {@link ElevenLabsClient}. */
  public static ElevenLabsClientBuilder builder() {
    return new ElevenLabsClientBuilder();
  }

  /** Returns the Speech Engine client, whose create/get/update/duplicate return a resource. */
  @Override
  public SpeechEngineClientWrapper speechEngine() {
    return this.speechEngineClient;
  }

  /**
   * Returns the agents client, which adds {@code push} and {@code pull} for agents written as code
   * ({@link com.elevenlabs.api.agentbuilder.Agent}).
   */
  @Override
  public AgentsClientWrapper agents() {
    return this.agentsClient;
  }

  @Override
  public void close() {
    super.close();
    if (onClose != null) {
      onClose.run();
    }
  }

  /**
   * Also moves workload identity federation to the new URL: the token exchange follows it, and its origin gets the
   * token. Under WIF, throws config_invalid and changes nothing unless the URL is https (plain http only on
   * loopback). {@link #setEnvironment} comes here too.
   */
  @Override
  public void setBaseUrl(String baseUrl) {
    if (wif != null) {
      wif.rebind(baseUrl);
    }
    super.setBaseUrl(baseUrl);
    // The wrappers have their own config (see the constructor), so it must follow the change too.
    this.speechEngineConfig.setBaseUrl(baseUrl);
  }

  /**
   * Builds the OkHttp client the same way the generated root constructor does: the caller's
   * client (if any) is copied, and the SDK's header, retry and logging interceptors are layered on.
   * The generated constructor keeps its client in a local variable, so the wrapper cannot reuse
   * that instance; {@code newBuilder()} still shares the connection pool and dispatcher.
   */
  private static OkHttpClient sdkHttpClient(ApiConfig config) {
    OkHttpClient custom = config.getHttpClient();
    int customCount = custom != null ? custom.interceptors().size() : 0;
    OkHttpClient.Builder builder = (custom != null ? custom.newBuilder() : new OkHttpClient.Builder())
      .addInterceptor(new DefaultHeadersInterceptor(config))
      .addInterceptor(new RetryInterceptor(config.getRetryConfig()))
      .addInterceptor(new LoggingInterceptor(Logger.from(config.getLogConfig())));
    placeCustomInterceptorsAfterSdkHeaders(builder, customCount);
    if (custom == null) {
      builder.readTimeout(config.getTimeout(), TimeUnit.MILLISECONDS);
    }
    return builder.build();
  }

  private static void placeCustomInterceptorsAfterSdkHeaders(OkHttpClient.Builder builder, int customCount) {
    if (customCount == 0) {
      return;
    }
    java.util.List<okhttp3.Interceptor> interceptors = builder.interceptors();
    java.util.List<okhttp3.Interceptor> custom = new java.util.ArrayList<>(interceptors.subList(0, customCount));
    interceptors.subList(0, customCount).clear();
    int insertAt = 0;
    for (int i = 0; i < interceptors.size(); i++) {
      if (interceptors.get(i) instanceof DefaultHeadersInterceptor) {
        insertAt = i + 1;
      }
    }
    interceptors.addAll(insertAt, custom);
  }
}
