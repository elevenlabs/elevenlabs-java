package com.elevenlabs.api.wif;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Reads the source token from a file on every exchange. */
final class FileSource extends BuiltInSource {

  final Path path;
  final String format;
  final String jsonField;

  FileSource(Path path, String format, String jsonField) {
    if (path == null) {
      throw WorkloadIdentityException.configInvalid("token_source.path is required");
    }
    if (!"text".equals(format) && !"json".equals(format)) {
      throw WorkloadIdentityException.configInvalid("token_source.format must be text or json");
    }
    if ("json".equals(format) && (jsonField == null || jsonField.isEmpty())) {
      throw WorkloadIdentityException.configInvalid("token_source.json_field is required");
    }
    this.path = path;
    this.format = format;
    this.jsonField = jsonField;
  }

  @Override
  String describe() {
    return "file source " + path;
  }

  @Override
  String fetch() {
    if (!Files.exists(path)) {
      throw WorkloadIdentityException.sourceUnavailable(describe() + ": no such file or directory");
    }
    if (!Files.isRegularFile(path)) {
      throw WorkloadIdentityException.sourceUnavailable(describe() + " is not a regular file");
    }
    byte[] data;
    try {
      data = Files2.readAtMost(path, SourceHttp.MAX_SOURCE_TOKEN_BYTES + 1);
    } catch (IOException e) {
      throw WorkloadIdentityException.sourceUnavailable(describe() + ": " + Files2.reason(e));
    }
    if (data.length > SourceHttp.MAX_SOURCE_TOKEN_BYTES) {
      throw WorkloadIdentityException.sourceUnavailable(describe() + " is over 16 KB");
    }
    if ("json".equals(format)) {
      String value = SourceHttp.jsonString(data, jsonField);
      if (value == null) {
        throw WorkloadIdentityException.sourceUnavailable(describe() + " has no string field " + jsonField);
      }
      return value;
    }
    return SourceHttp.utf8(data);
  }
}
