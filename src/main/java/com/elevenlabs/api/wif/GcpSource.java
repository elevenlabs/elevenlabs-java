package com.elevenlabs.api.wif;

import java.util.regex.Pattern;
import okhttp3.HttpUrl;
import okhttp3.Request;

/** Requests an ID token for the attached service account from the GCE metadata server. */
final class GcpSource extends BuiltInSource {

  private static final String HOST_ENV = "GCE_METADATA_HOST";
  private static final String DEFAULT_HOST = "metadata.google.internal";
  /** A host name or IP address, IPv6 in brackets, with an optional port. */
  private static final Pattern HOST_AND_PORT = Pattern.compile(
    "^(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:.]+\\])(?::[0-9]{1,5})?$"
  );

  final String audience;

  GcpSource(String audience) {
    this.audience = audience;
  }

  @Override
  BuiltInSource withDefaultAudience(String pool) {
    return audience == null || audience.isEmpty() ? new GcpSource(pool) : this;
  }

  @Override
  String describe() {
    return "gcp source";
  }

  @Override
  String fetch() {
    String host = Env.getOr(HOST_ENV, DEFAULT_HOST);
    // A value with a path, user info or other URL parts would move the request elsewhere.
    HttpUrl base = HOST_AND_PORT.matcher(host).matches() ? HttpUrl.parse("http://" + host + "/") : null;
    if (base == null) {
      throw WorkloadIdentityException.sourceMisconfigured(HOST_ENV + " is not a host");
    }
    HttpUrl url = base
      .newBuilder()
      .encodedPath("/computeMetadata/v1/instance/service-accounts/default/identity")
      .addQueryParameter("audience", audience)
      .addQueryParameter("format", "full")
      .build();
    Request request = new Request.Builder().url(url).header("Metadata-Flavor", "Google").get().build();
    return SourceHttp.utf8(SourceHttp.send(SourceHttp.METADATA, request, describe(), describe()));
  }
}
