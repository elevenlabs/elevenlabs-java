package com.elevenlabs.api.wif;

import okhttp3.HttpUrl;
import okhttp3.Request;

/** Requests a managed identity token from Azure VM IMDS (VMs and scale sets). */
final class AzureSource extends BuiltInSource {

  private static final String IMDS_ENV = "AZURE_POD_IDENTITY_AUTHORITY_HOST";
  private static final String IMDS_DEFAULT = "http://169.254.169.254";
  /** Set by Azure App Service, Functions and Container Apps, whose managed identity endpoint is not VM IMDS. */
  private static final String APP_IDENTITY_ENV = "IDENTITY_ENDPOINT";

  final String audience;
  final String clientId;

  AzureSource(String audience, String clientId) {
    this.audience = audience;
    this.clientId = clientId;
  }

  @Override
  BuiltInSource withDefaultAudience(String pool) {
    return audience == null || audience.isEmpty() ? new AzureSource(pool, clientId) : this;
  }

  @Override
  String describe() {
    return "azure source";
  }

  @Override
  String fetch() {
    String override = Env.get(IMDS_ENV);
    // App Service, Functions and Container Apps have no VM IMDS: without this, the fetch would time out.
    if (override == null && Env.get(APP_IDENTITY_ENV) != null) {
      throw WorkloadIdentityException.sourceMisconfigured(
        APP_IDENTITY_ENV + " is set: App Service, Functions and Container Apps" +
        " are not supported by the azure source; use a callback source"
      );
    }
    String base = override != null ? override : IMDS_DEFAULT;
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    HttpUrl url = HttpUrl.parse(base + "/metadata/identity/oauth2/token");
    if (url == null || url.host().isEmpty()) {
      throw WorkloadIdentityException.sourceMisconfigured(IMDS_ENV + " is not a URL");
    }
    HttpUrl.Builder query = url
      .newBuilder()
      .query(null)
      .addQueryParameter("api-version", "2018-02-01")
      .addQueryParameter("resource", audience);
    if (clientId != null && !clientId.isEmpty()) {
      query.addQueryParameter("client_id", clientId);
    }
    Request request = new Request.Builder().url(query.build()).header("Metadata", "true").get().build();
    byte[] body = SourceHttp.send(SourceHttp.METADATA, request, describe(), describe());
    String value = SourceHttp.jsonString(body, "access_token");
    if (value == null) {
      throw WorkloadIdentityException.sourceUnavailable(describe() + " response has no access_token");
    }
    return value;
  }
}
