package com.elevenlabs.api.wif;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;

/**
 * Requests a web identity token from STS GetWebIdentityToken, signed with the workload's AWS credentials (env
 * keys, ECS or EKS Pod Identity container credentials, or EC2 instance metadata).
 */
final class AwsSource extends BuiltInSource {

  private static final String IMDS_DEFAULT = "http://169.254.169.254/";
  private static final String ECS_RELATIVE_HOST = "169.254.170.2";
  private static final String STS_DURATION_SECONDS = "300";
  private static final String CONTAINER_TOKEN_FILE_ENV = "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE";
  private static final String FORM_TYPE = "application/x-www-form-urlencoded; charset=utf-8";
  /** The ECS and EKS Pod Identity agent addresses, as HttpUrl.host() gives them. */
  private static final Set<String> CONTAINER_HOSTS = new HashSet<>(
    Arrays.asList("169.254.170.2", "169.254.170.23", "fd00:ec2::23")
  );
  private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(
    ZoneOffset.UTC
  );

  final String audience;

  AwsSource(String audience) {
    this.audience = audience;
  }

  @Override
  BuiltInSource withDefaultAudience(String pool) {
    return audience == null || audience.isEmpty() ? new AwsSource(pool) : this;
  }

  @Override
  String describe() {
    return "aws source";
  }

  static final class Credentials {

    final String accessKeyId;
    final String secretAccessKey;
    final String sessionToken;

    Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {
      this.accessKeyId = accessKeyId;
      this.secretAccessKey = secretAccessKey;
      this.sessionToken = sessionToken;
    }
  }

  @Override
  String fetch() {
    rejectIrsa();
    Imds imds = new Imds(trimTrailingSlash(Env.getOr("AWS_EC2_METADATA_SERVICE_ENDPOINT", IMDS_DEFAULT)) + "/latest/");
    String region = Env.getOr("AWS_REGION", Env.get("AWS_DEFAULT_REGION"));
    if (region == null) {
      region = imds.get("meta-data/placement/region");
    }
    Credentials credentials = resolveCredentials(imds);
    String endpoint = Env.getOr("AWS_ENDPOINT_URL_STS", "https://sts." + region + ".amazonaws.com");
    HttpUrl url = HttpUrl.parse(endpoint);
    if (!Urls.isHttpsOrLoopback(url)) {
      throw WorkloadIdentityException.sourceMisconfigured(
        "AWS_ENDPOINT_URL_STS must be https (plain http only on loopback)"
      );
    }
    // sign() signs an empty query, so a query here would only produce a signature STS rejects.
    if (url.query() != null) {
      throw WorkloadIdentityException.sourceMisconfigured("AWS_ENDPOINT_URL_STS must not have a query");
    }
    FormBody form = new FormBody.Builder()
      .add("Action", "GetWebIdentityToken")
      .add("Version", "2011-06-15")
      .add("Audience.member.1", audience)
      .add("SigningAlgorithm", "RS256")
      .add("DurationSeconds", STS_DURATION_SECONDS)
      .build();
    byte[] body = formBytes(form);
    Request.Builder request = new Request.Builder()
      .url(url)
      .post(RequestBody.create(body, MediaType.get(FORM_TYPE)));
    sign(request, url, body, credentials, region, Instant.now());
    return webIdentityToken(SourceHttp.send(SourceHttp.INTERNET, request.build(), describe(), "STS"));
  }

  private static byte[] formBytes(FormBody form) {
    okio.Buffer buffer = new okio.Buffer();
    try {
      form.writeTo(buffer);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    return buffer.readByteArray();
  }

  static String webIdentityToken(byte[] answer) {
    XMLInputFactory factory = XMLInputFactory.newInstance();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    boolean parsed = false;
    try {
      XMLStreamReader reader = factory.createXMLStreamReader(new ByteArrayInputStream(answer));
      while (reader.hasNext()) {
        int event = reader.next();
        parsed = true;
        if (event == XMLStreamConstants.START_ELEMENT && "WebIdentityToken".equals(reader.getLocalName())) {
          String value = reader.getElementText();
          if (value != null && !value.isEmpty()) {
            return value;
          }
        }
      }
    } catch (XMLStreamException | RuntimeException e) {
      if (!parsed) {
        throw WorkloadIdentityException.sourceUnavailable("STS response is not XML");
      }
    }
    if (!parsed) {
      throw WorkloadIdentityException.sourceUnavailable("STS response is not XML");
    }
    throw WorkloadIdentityException.sourceUnavailable("STS response has no WebIdentityToken");
  }

  /** EC2 instance metadata, IMDSv2 only; the session token is fetched on first use. */
  private static final class Imds {

    private final String base;
    private String token;

    Imds(String base) {
      this.base = base;
    }

    private HttpUrl url(String path) {
      HttpUrl url = HttpUrl.parse(base + path);
      if (url == null) {
        throw WorkloadIdentityException.sourceMisconfigured("AWS_EC2_METADATA_SERVICE_ENDPOINT is not a URL");
      }
      return url;
    }

    String get(String path) {
      if (token == null) {
        Request put = new Request.Builder()
          .url(url("api/token"))
          .header("X-aws-ec2-metadata-token-ttl-seconds", "300")
          .put(RequestBody.create(new byte[0], null))
          .build();
        token = SourceHttp.utf8(SourceHttp.send(SourceHttp.METADATA, put, "aws source", "IMDS session token request"));
      }
      Request request = new Request.Builder().url(url(path)).header("X-aws-ec2-metadata-token", token).get().build();
      return SourceHttp.utf8(SourceHttp.send(SourceHttp.METADATA, request, "aws source", "IMDS " + path)).trim();
    }
  }

  private static Credentials resolveCredentials(Imds imds) {
    String keyId = Env.get("AWS_ACCESS_KEY_ID");
    String secret = Env.get("AWS_SECRET_ACCESS_KEY");
    if (keyId != null && secret != null) {
      return new Credentials(keyId, secret, Env.get("AWS_SESSION_TOKEN"));
    }

    String fullUri = Env.get("AWS_CONTAINER_CREDENTIALS_FULL_URI");
    String relativeUri = Env.get("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI");
    if (fullUri != null || relativeUri != null) {
      HttpUrl target = fullUri != null ? requireContainerUri(fullUri) : containerRelativeUrl(relativeUri);
      String authorization = containerAuthorization();
      Request.Builder request = new Request.Builder().url(target).get();
      if (authorization != null) {
        request.header("Authorization", authorization);
      }
      byte[] body = SourceHttp.send(SourceHttp.METADATA, request.build(), "aws source", "ECS credentials endpoint");
      return parseCredentials(body, "ECS credentials");
    }

    String roles = imds.get("meta-data/iam/security-credentials/");
    int newline = roles.indexOf('\n');
    String role = (newline >= 0 ? roles.substring(0, newline) : roles).trim();
    if (role.isEmpty()) {
      throw WorkloadIdentityException.sourceUnavailable("IMDS lists no instance role");
    }
    String body = imds.get("meta-data/iam/security-credentials/" + role);
    return parseCredentials(body.getBytes(StandardCharsets.UTF_8), "IMDS credentials");
  }

  /**
   * Fails on an IRSA pod with no other credentials: IMDS would sign as the node role, which every pod on the node
   * shares, so fail instead of quietly using a different identity.
   */
  static void rejectIrsa() {
    boolean hasOther =
      (Env.get("AWS_ACCESS_KEY_ID") != null && Env.get("AWS_SECRET_ACCESS_KEY") != null) ||
      Env.get("AWS_CONTAINER_CREDENTIALS_FULL_URI") != null ||
      Env.get("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI") != null;
    if (Env.get("AWS_WEB_IDENTITY_TOKEN_FILE") != null && !hasOther) {
      throw WorkloadIdentityException.sourceMisconfigured(
        "AWS_WEB_IDENTITY_TOKEN_FILE is set: IRSA is not supported by the aws source;" +
        " use a file source on that token file"
      );
    }
  }

  /**
   * The AWS SDKs' rule for a full container credentials URI: https, or http to loopback or to the ECS and EKS Pod
   * Identity agent addresses, so the authorization token never crosses a network in clear.
   */
  static HttpUrl requireContainerUri(String uri) {
    HttpUrl url = HttpUrl.parse(uri);
    boolean ok = url != null && (url.isHttps() || Urls.isLoopback(url.host()) || CONTAINER_HOSTS.contains(url.host()));
    if (!ok) {
      throw WorkloadIdentityException.sourceMisconfigured(
        "AWS_CONTAINER_CREDENTIALS_FULL_URI must be https, loopback, or an ECS or EKS container address"
      );
    }
    return url;
  }

  /** The ECS agent URL for a relative URI, which must be a path: anything else could move the host. */
  static HttpUrl containerRelativeUrl(String relative) {
    WorkloadIdentityException fail = WorkloadIdentityException.sourceMisconfigured(
      "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI must be a path starting with /"
    );
    if (!relative.startsWith("/")) {
      throw fail;
    }
    HttpUrl url = HttpUrl.parse("http://" + ECS_RELATIVE_HOST + relative);
    if (
      url == null ||
      !ECS_RELATIVE_HOST.equals(url.host()) ||
      url.port() != 80 ||
      !url.username().isEmpty() ||
      !url.password().isEmpty()
    ) {
      throw fail;
    }
    return url;
  }

  /** Reads AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE (EKS Pod Identity) first, as the AWS SDKs do. */
  static String containerAuthorization() {
    String file = Env.get(CONTAINER_TOKEN_FILE_ENV);
    if (file == null) {
      return Env.get("AWS_CONTAINER_AUTHORIZATION_TOKEN");
    }
    Path path = Paths.get(file);
    byte[] data;
    try {
      data = Files2.readAtMost(path, SourceHttp.MAX_SOURCE_TOKEN_BYTES + 1);
    } catch (IOException | RuntimeException e) {
      throw WorkloadIdentityException.sourceUnavailable(CONTAINER_TOKEN_FILE_ENV + " " + file + ": " + Files2.reason(e));
    }
    if (data.length > SourceHttp.MAX_SOURCE_TOKEN_BYTES) {
      throw WorkloadIdentityException.sourceUnavailable(CONTAINER_TOKEN_FILE_ENV + " is over 16 KB");
    }
    String token = SourceHttp.utf8(data).trim();
    if (token.isEmpty()) {
      throw WorkloadIdentityException.sourceUnavailable(CONTAINER_TOKEN_FILE_ENV + " is empty");
    }
    return token;
  }

  private static Credentials parseCredentials(byte[] body, String where) {
    try {
      JsonNode node = SourceHttp.JSON.readTree(body);
      String keyId = text(node, "AccessKeyId");
      String secret = text(node, "SecretAccessKey");
      if (keyId != null && secret != null) {
        return new Credentials(keyId, secret, text(node, "Token"));
      }
    } catch (IOException | RuntimeException e) {
      // falls through to the malformed error
    }
    throw WorkloadIdentityException.sourceUnavailable(where + " response is malformed");
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node == null ? null : node.get(field);
    return value != null && value.isTextual() && !value.asText().isEmpty() ? value.asText() : null;
  }

  /** Signs an STS POST with SigV4. It uses wall-clock time, never the WIF test clock. */
  static void sign(
    Request.Builder request,
    HttpUrl endpoint,
    byte[] body,
    Credentials credentials,
    String region,
    Instant at
  ) {
    String amzDate = AMZ_DATE.format(at);
    String date = amzDate.substring(0, 8);
    Map<String, String> headers = new TreeMap<>();
    headers.put("content-type", FORM_TYPE);
    headers.put("host", hostHeader(endpoint));
    headers.put("x-amz-date", amzDate);
    if (credentials.sessionToken != null) {
      headers.put("x-amz-security-token", credentials.sessionToken);
    }
    StringBuilder canonicalHeaders = new StringBuilder();
    for (Map.Entry<String, String> header : headers.entrySet()) {
      canonicalHeaders.append(header.getKey()).append(':').append(header.getValue().trim().replaceAll("\\s+", " ")).append('\n');
    }
    String signedHeaders = String.join(";", headers.keySet());
    String canonicalRequest = String.join(
      "\n",
      "POST",
      endpoint.encodedPath(),
      "",
      canonicalHeaders.toString(),
      signedHeaders,
      hex(sha256(body))
    );
    String scope = date + "/" + region + "/sts/aws4_request";
    String stringToSign = String.join(
      "\n",
      "AWS4-HMAC-SHA256",
      amzDate,
      scope,
      hex(sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8)))
    );
    byte[] key = ("AWS4" + credentials.secretAccessKey).getBytes(StandardCharsets.UTF_8);
    for (String part : new String[] { date, region, "sts", "aws4_request" }) {
      key = hmac(key, part);
    }
    String signature = hex(hmac(key, stringToSign));
    // OkHttp sends Host and Content-Type itself, with the values signed above.
    request.header("x-amz-date", amzDate);
    if (credentials.sessionToken != null) {
      request.header("x-amz-security-token", credentials.sessionToken);
    }
    request.header(
      "Authorization",
      "AWS4-HMAC-SHA256 Credential=" + credentials.accessKeyId + "/" + scope +
      ", SignedHeaders=" + signedHeaders + ", Signature=" + signature
    );
  }

  /** The Host header OkHttp sends: the port only when it is not the scheme's default. */
  static String hostHeader(HttpUrl url) {
    String host = url.host().indexOf(':') >= 0 ? "[" + url.host() + "]" : url.host();
    return url.port() != HttpUrl.defaultPort(url.scheme()) ? host + ":" + url.port() : host;
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] hmac(byte[] key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String hex(byte[] data) {
    StringBuilder out = new StringBuilder(data.length * 2);
    for (byte b : data) {
      out.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
    }
    return out.toString();
  }

  private static String trimTrailingSlash(String value) {
    String out = value;
    while (out.endsWith("/")) {
      out = out.substring(0, out.length() - 1);
    }
    return out;
  }
}
