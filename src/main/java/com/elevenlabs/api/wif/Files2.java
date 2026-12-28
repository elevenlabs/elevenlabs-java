package com.elevenlabs.api.wif;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Bounded reads and path-free failure reasons. */
final class Files2 {

  private Files2() {}

  /** Up to {@code limit} bytes; a longer stream is cut off there. */
  static byte[] readAtMost(InputStream in, int limit) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    int total = 0;
    int n;
    while (total < limit && (n = in.read(buffer, 0, Math.min(buffer.length, limit - total))) != -1) {
      out.write(buffer, 0, n);
      total += n;
    }
    return out.toByteArray();
  }

  static byte[] readAtMost(Path path, int limit) throws IOException {
    try (InputStream in = Files.newInputStream(path)) {
      return readAtMost(in, limit);
    }
  }

  /** A file error's reason without the path, which the message already names. */
  static String reason(Exception e) {
    if (e instanceof NoSuchFileException) {
      return "no such file or directory";
    }
    if (e instanceof AccessDeniedException) {
      return "permission denied";
    }
    return "unreadable";
  }
}
