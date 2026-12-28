package com.elevenlabs.api.wif;

import com.fasterxml.jackson.databind.JsonNode;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * Drops the token a handshake used when the server answers it with an auth_error message: the realtime servers
 * accept the handshake, send auth_error and close instead of answering 401. The next connect, including the
 * generated clients' automatic reconnect, then exchanges a fresh token.
 */
final class AuthErrorWatcher extends WebSocketListener {

  private static final int MAX_WATCHED_MESSAGE = 4 * 1024;

  private final WebSocketListener delegate;
  private final TokenManager manager;
  private volatile String token;
  private volatile boolean done;

  AuthErrorWatcher(WebSocketListener delegate, TokenManager manager) {
    this.delegate = delegate;
    this.manager = manager;
  }

  @Override
  public void onOpen(WebSocket webSocket, Response response) {
    // The handshake as sent, after the interceptor added the token.
    String authorization = response.request().header("Authorization");
    if (authorization != null && authorization.startsWith("Bearer ")) {
      token = authorization.substring("Bearer ".length());
    }
    delegate.onOpen(webSocket, response);
  }

  @Override
  public void onMessage(WebSocket webSocket, String text) {
    if (!done && token != null && isAuthError(text)) {
      done = true;
      manager.invalidate(token);
    }
    delegate.onMessage(webSocket, text);
  }

  @Override
  public void onMessage(WebSocket webSocket, ByteString bytes) {
    delegate.onMessage(webSocket, bytes);
  }

  @Override
  public void onClosing(WebSocket webSocket, int code, String reason) {
    delegate.onClosing(webSocket, code, reason);
  }

  @Override
  public void onClosed(WebSocket webSocket, int code, String reason) {
    delegate.onClosed(webSocket, code, reason);
  }

  @Override
  public void onFailure(WebSocket webSocket, Throwable t, Response response) {
    delegate.onFailure(webSocket, t, response);
  }

  static boolean isAuthError(String text) {
    if (text.length() > MAX_WATCHED_MESSAGE || !text.contains("auth_error")) {
      return false;
    }
    try {
      JsonNode message = SourceHttp.JSON.readTree(text);
      JsonNode type = message == null ? null : message.get("message_type");
      return type != null && type.isTextual() && "auth_error".equals(type.asText());
    } catch (Exception e) {
      return false;
    }
  }
}
