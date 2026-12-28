package com.elevenlabs.api.wif;

/** Reads the source token from an environment variable on every exchange. */
final class EnvSource extends BuiltInSource {

  final String name;

  EnvSource(String name) {
    if (name == null || name.isEmpty()) {
      throw WorkloadIdentityException.configInvalid("token_source.name is required");
    }
    this.name = name;
  }

  @Override
  String describe() {
    return "env source " + name;
  }

  @Override
  String fetch() {
    String value = Env.get(name);
    if (value == null) {
      throw WorkloadIdentityException.sourceMisconfigured(name + " is unset or empty");
    }
    return value;
  }
}
