package com.elevenlabs.api.wif;

import okhttp3.HttpUrl;
import okhttp3.Request;

/** Requests a GitHub Actions OIDC token; the job needs the id-token: write permission. */
final class GitHubActionsSource extends BuiltInSource {

  private static final String URL_ENV = "ACTIONS_ID_TOKEN_REQUEST_URL";
  private static final String TOKEN_ENV = "ACTIONS_ID_TOKEN_REQUEST_TOKEN";

  final String audience;

  GitHubActionsSource(String audience) {
    this.audience = audience;
  }

  @Override
  BuiltInSource withDefaultAudience(String pool) {
    return audience == null || audience.isEmpty() ? new GitHubActionsSource(pool) : this;
  }

  @Override
  String describe() {
    return "github_actions source";
  }

  @Override
  String fetch() {
    String requestUrl = Env.get(URL_ENV);
    String requestToken = Env.get(TOKEN_ENV);
    if (requestUrl == null || requestToken == null) {
      String missing = requestUrl == null && requestToken == null
        ? URL_ENV + " and " + TOKEN_ENV
        : requestUrl == null ? URL_ENV : TOKEN_ENV;
      throw WorkloadIdentityException.sourceMisconfigured(missing + " not set");
    }
    // The request token is a bearer credential: never sent over plain http off loopback.
    HttpUrl url = HttpUrl.parse(requestUrl);
    if (!Urls.isHttpsOrLoopback(url)) {
      throw WorkloadIdentityException.sourceMisconfigured(URL_ENV + " must be https (plain http only on loopback)");
    }
    Request request = new Request.Builder()
      .url(url.newBuilder().setQueryParameter("audience", audience).build())
      .header("Authorization", "Bearer " + requestToken)
      .get()
      .build();
    byte[] body = SourceHttp.send(SourceHttp.INTERNET, request, describe(), describe());
    String value = SourceHttp.jsonString(body, "value");
    if (value == null) {
      throw WorkloadIdentityException.sourceUnavailable(describe() + " response has no value");
    }
    return value;
  }
}
