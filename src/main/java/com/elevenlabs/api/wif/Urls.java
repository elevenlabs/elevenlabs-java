package com.elevenlabs.api.wif;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;

/** URL rules shared by the sources, the exchange and the interceptor. */
final class Urls {

  private static final Pattern IPV4 = Pattern.compile("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$");

  private Urls() {}

  /** localhost or a loopback IP literal; never resolves a name. */
  static boolean isLoopback(String host) {
    String h = host;
    if (h.startsWith("[") && h.endsWith("]")) {
      h = h.substring(1, h.length() - 1);
    }
    if (h.equalsIgnoreCase("localhost")) {
      return true;
    }
    if (!IPV4.matcher(h).matches() && h.indexOf(':') < 0) {
      return false; // a name: InetAddress would look it up
    }
    try {
      return InetAddress.getByName(h).isLoopbackAddress();
    } catch (UnknownHostException e) {
      return false;
    }
  }

  /** Plain http is allowed only on loopback, so the conformance harness can run. */
  static boolean isHttpsOrLoopback(HttpUrl url) {
    return url != null && (url.isHttps() || isLoopback(url.host()));
  }

  static void requireHttpsOrLoopback(String raw, String what) {
    if (!isHttpsOrLoopback(raw == null ? null : HttpUrl.parse(raw))) {
      throw WorkloadIdentityException.configInvalid(what + " must be https (plain http only on loopback)");
    }
  }

  /** Same scheme, host and port. */
  static boolean sameOrigin(HttpUrl a, HttpUrl b) {
    return a.scheme().equals(b.scheme()) && a.host().equalsIgnoreCase(b.host()) && a.port() == b.port();
  }
}
