package com.elevenlabs.api.wif;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Produces the workload's ID token, one per call; the SDK exchanges it for an ElevenLabs access token.
 *
 * <p>Implement it (a lambda works) for platforms the built-in sources do not cover. Such a source gets {@link
 * #FETCH_TIMEOUT_SECONDS} per call: the attempt counts as failed then, and the thread running the call is
 * interrupted. The built-in sources below carry their own per-request timeouts instead.
 *
 * <p>A built-in source created without an audience uses the credentials' pool.
 */
@FunctionalInterface
public interface TokenSource {

  /** How long a custom source may take before the attempt counts as failed. */
  long FETCH_TIMEOUT_SECONDS = 10;

  /** Returns one source ID token, a compact JWS. */
  String token() throws Exception;

  /** Reads the token from a file on every exchange, such as a projected Kubernetes service account token. */
  static TokenSource file(Path path) {
    return new FileSource(path, "text", null);
  }

  static TokenSource file(String path) {
    return file(Paths.get(path));
  }

  /** Reads the token from the string field {@code jsonField} of a JSON file, on every exchange. */
  static TokenSource jsonFile(Path path, String jsonField) {
    return new FileSource(path, "json", jsonField);
  }

  /** Reads the token from an environment variable on every exchange. */
  static TokenSource env(String name) {
    return new EnvSource(name);
  }

  /** A GitHub Actions OIDC token; the job needs the {@code id-token: write} permission. */
  static TokenSource githubActions() {
    return new GitHubActionsSource(null);
  }

  static TokenSource githubActions(String audience) {
    return new GitHubActionsSource(audience);
  }

  /** An ID token for the attached service account, from the GCE metadata server. */
  static TokenSource gcp() {
    return new GcpSource(null);
  }

  static TokenSource gcp(String audience) {
    return new GcpSource(audience);
  }

  /** A managed identity token from Azure VM IMDS (VMs and scale sets). */
  static TokenSource azure() {
    return new AzureSource(null, null);
  }

  /** {@code clientId} selects a user-assigned identity; either argument may be null. */
  static TokenSource azure(String audience, String clientId) {
    return new AzureSource(audience, clientId);
  }

  /**
   * A web identity token from STS GetWebIdentityToken, signed with the workload's AWS credentials (env keys, ECS
   * or EKS Pod Identity container credentials, or EC2 instance metadata).
   */
  static TokenSource aws() {
    return new AwsSource(null);
  }

  static TokenSource aws(String audience) {
    return new AwsSource(audience);
  }
}
