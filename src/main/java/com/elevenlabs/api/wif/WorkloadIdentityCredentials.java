package com.elevenlabs.api.wif;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Workload identity federation settings: which pool and API key to exchange for, and where the workload's own ID
 * token comes from. Pass them to {@code ElevenLabsClient.builder().workloadIdentity(...)}; the client then sends
 * a short-lived access token instead of an API key.
 *
 * <pre>{@code
 * WorkloadIdentityCredentials credentials = WorkloadIdentityCredentials.builder()
 *     .pool("urn:elevenlabs-xi:workload_identity_federation:pool_123")
 *     .resource("urn:elevenlabs-xi:api_key:key_123")
 *     .tokenSource(TokenSource.githubActions())
 *     .build();
 * ElevenLabsClient client = ElevenLabsClient.builder().workloadIdentity(credentials).build();
 * }</pre>
 *
 * <p>Invalid settings throw a {@link WorkloadIdentityException} with category {@code config_invalid}.
 */
public final class WorkloadIdentityCredentials {

  static final String CONFIG_ENV = "ELEVENLABS_WIF_CONFIG";
  private static final String CONFIG_TYPE = "elevenlabs_workload_identity_federation";
  private static final String POOL_PREFIX = "urn:elevenlabs-xi:workload_identity_federation:";
  private static final String RESOURCE_PREFIX = "urn:elevenlabs-xi:api_key:";

  private static final Set<String> TOP_LEVEL_FIELDS = fields("type", "version", "pool", "resource", "scope", "token_source");
  private static final Map<String, Set<String>> SOURCE_FIELDS = new HashMap<>();

  static {
    SOURCE_FIELDS.put("file", fields("type", "path", "format", "json_field"));
    SOURCE_FIELDS.put("env", fields("type", "name"));
    SOURCE_FIELDS.put("github_actions", fields("type", "audience"));
    SOURCE_FIELDS.put("gcp", fields("type", "audience"));
    SOURCE_FIELDS.put("azure", fields("type", "audience", "client_id"));
    SOURCE_FIELDS.put("aws", fields("type", "audience"));
  }

  private final String pool;
  private final String resource;
  private final String scope;
  private final TokenSource tokenSource;
  private final String origin;

  private WorkloadIdentityCredentials(String pool, String resource, String scope, TokenSource source, String origin) {
    if (pool == null || !pool.startsWith(POOL_PREFIX) || pool.equals(POOL_PREFIX)) {
      throw WorkloadIdentityException.configInvalid("pool must start with " + POOL_PREFIX);
    }
    if (resource == null || !resource.startsWith(RESOURCE_PREFIX) || resource.equals(RESOURCE_PREFIX)) {
      throw WorkloadIdentityException.configInvalid("resource must start with " + RESOURCE_PREFIX);
    }
    if (source == null) {
      throw WorkloadIdentityException.configInvalid("token_source is required");
    }
    this.pool = pool;
    this.resource = resource;
    this.scope = scope == null || scope.isEmpty() ? null : scope;
    // A built-in source without an audience gets a copy with the pool; the caller's object is left alone.
    this.tokenSource = source instanceof BuiltInSource ? ((BuiltInSource) source).withDefaultAudience(pool) : source;
    this.origin = origin;
  }

  public static Builder builder() {
    return new Builder();
  }

  /** The workload identity pool URN. */
  public String pool() {
    return pool;
  }

  /** The API key URN. */
  public String resource() {
    return resource;
  }

  public Optional<String> scope() {
    return Optional.ofNullable(scope);
  }

  public TokenSource tokenSource() {
    return tokenSource;
  }

  /** Where the credentials came from, for the debug log. */
  String origin() {
    return origin;
  }

  @Override
  public String toString() {
    return "WorkloadIdentityCredentials{pool=" + pool + " resource=" + resource + "}";
  }

  /** Reads a WIF config file; a relative file source path is relative to the config's directory. */
  public static WorkloadIdentityCredentials fromFile(Path path) {
    byte[] data;
    try {
      data = Files.readAllBytes(path);
    } catch (IOException | RuntimeException e) {
      throw WorkloadIdentityException.configInvalid("cannot read " + path + ": " + Files2.reason(e));
    }
    Path dir = path.toAbsolutePath().getParent();
    return fromConfig(data, dir, "WIF config " + path, path + " is not valid JSON");
  }

  public static WorkloadIdentityCredentials fromFile(String path) {
    return fromFile(Paths.get(path));
  }

  /**
   * Parses a WIF config document; {@code baseDir} (may be null) anchors a relative file source path. Platforms
   * loading tenant configs should check pool and resource first.
   */
  public static WorkloadIdentityCredentials fromConfig(String config, Path baseDir) {
    return fromConfig(
      config.getBytes(java.nio.charset.StandardCharsets.UTF_8),
      baseDir,
      "WIF config object",
      "the config is not valid JSON"
    );
  }

  /** Reads the file ELEVENLABS_WIF_CONFIG names; empty when the variable is unset. */
  public static Optional<WorkloadIdentityCredentials> fromEnv() {
    String path = Env.get(CONFIG_ENV);
    return path == null ? Optional.empty() : Optional.of(fromFile(path));
  }

  private static WorkloadIdentityCredentials fromConfig(byte[] data, Path baseDir, String origin, String notJson) {
    JsonNode config;
    try {
      config = SourceHttp.JSON.readTree(data);
    } catch (IOException | RuntimeException e) {
      throw WorkloadIdentityException.configInvalid(notJson);
    }
    if (config == null || config.isMissingNode()) {
      throw WorkloadIdentityException.configInvalid(notJson);
    }
    if (!config.isObject()) {
      throw WorkloadIdentityException.configInvalid("the config must be a JSON object");
    }
    rejectUnknown(config, TOP_LEVEL_FIELDS, "config");
    JsonNode type = config.get("type");
    if (type == null || !type.isTextual() || !CONFIG_TYPE.equals(type.asText())) {
      throw WorkloadIdentityException.configInvalid("type must be " + CONFIG_TYPE);
    }
    JsonNode version = config.get("version");
    if (version == null || !version.isNumber() || version.asDouble() != 1) {
      throw WorkloadIdentityException.configInvalid("version must be 1");
    }
    String pool = stringField(config, "pool", "", true);
    String resource = stringField(config, "resource", "", true);
    String scope = stringField(config, "scope", "", false);
    JsonNode source = config.get("token_source");
    if (source == null || !source.isObject()) {
      throw WorkloadIdentityException.configInvalid("token_source is required");
    }
    return new WorkloadIdentityCredentials(pool, resource, scope, sourceFromConfig(source, pool, baseDir), origin);
  }

  private static TokenSource sourceFromConfig(JsonNode source, String pool, Path baseDir) {
    JsonNode typeNode = source.get("type");
    String kind = typeNode != null && typeNode.isTextual() ? typeNode.asText() : "";
    Set<String> allowed = SOURCE_FIELDS.get(kind);
    if (allowed == null) {
      List<String> kinds = new ArrayList<>(SOURCE_FIELDS.keySet());
      Collections.sort(kinds);
      throw WorkloadIdentityException.configInvalid("token_source.type must be one of " + String.join(", ", kinds));
    }
    rejectUnknown(source, allowed, "token_source");
    String prefix = "token_source.";
    String audience = stringField(source, "audience", prefix, false);
    if (audience == null) {
      audience = pool;
    }
    switch (kind) {
      case "file": {
        Path path = Paths.get(stringField(source, "path", prefix, true));
        if (!path.isAbsolute() && baseDir != null) {
          path = baseDir.resolve(path);
        }
        String format = stringField(source, "format", prefix, false);
        if (format == null) {
          format = "text";
        }
        if (!"text".equals(format) && !"json".equals(format)) {
          throw WorkloadIdentityException.configInvalid("token_source.format must be text or json");
        }
        String jsonField = stringField(source, "json_field", prefix, "json".equals(format));
        return new FileSource(path, format, jsonField);
      }
      case "env":
        return new EnvSource(stringField(source, "name", prefix, true));
      case "github_actions":
        return new GitHubActionsSource(audience);
      case "gcp":
        return new GcpSource(audience);
      case "azure":
        return new AzureSource(audience, stringField(source, "client_id", prefix, false));
      default:
        return new AwsSource(audience);
    }
  }

  private static void rejectUnknown(JsonNode object, Set<String> allowed, String where) {
    List<String> unknown = new ArrayList<>();
    for (Iterator<String> names = object.fieldNames(); names.hasNext();) {
      String name = names.next();
      if (!allowed.contains(name)) {
        unknown.add(name);
      }
    }
    if (!unknown.isEmpty()) {
      Collections.sort(unknown);
      throw WorkloadIdentityException.configInvalid("unknown field " + where + "." + unknown.get(0));
    }
  }

  /** The field's string value; null when absent or JSON null and not required. */
  private static String stringField(JsonNode object, String key, String prefix, boolean required) {
    JsonNode value = object.get(key);
    if (value == null || value.isNull()) {
      if (required) {
        throw WorkloadIdentityException.configInvalid(prefix + key + " is required");
      }
      return null;
    }
    if (!value.isTextual() || value.asText().isEmpty()) {
      throw WorkloadIdentityException.configInvalid(prefix + key + " must be a non-empty string");
    }
    return value.asText();
  }

  private static Set<String> fields(String... names) {
    return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(names)));
  }

  public static final class Builder {

    private String pool;
    private String resource;
    private String scope;
    private TokenSource tokenSource;

    private Builder() {}

    /** The workload identity pool URN, {@code urn:elevenlabs-xi:workload_identity_federation:<id>}. */
    public Builder pool(String pool) {
      this.pool = pool;
      return this;
    }

    /** The API key URN, {@code urn:elevenlabs-xi:api_key:<id>}. */
    public Builder resource(String resource) {
      this.resource = resource;
      return this;
    }

    /** Optionally narrows the access token. */
    public Builder scope(String scope) {
      this.scope = scope;
      return this;
    }

    public Builder tokenSource(TokenSource tokenSource) {
      this.tokenSource = tokenSource;
      return this;
    }

    public WorkloadIdentityCredentials build() {
      return new WorkloadIdentityCredentials(pool, resource, scope, tokenSource, "argument");
    }
  }
}
