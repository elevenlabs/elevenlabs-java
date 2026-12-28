package com.elevenlabs.api.wif;

import java.util.Optional;

/**
 * A workload identity federation failure; branch on {@link #category()}, never on the message.
 *
 * <p>Configuration errors are thrown as they are, from {@link WorkloadIdentityCredentials} and from
 * {@code ElevenLabsClient.builder().build()}. A failure while sending a request reaches the caller as
 * the cause of the SDK's usual exception (an {@code ElevenlabsApiException}); use {@link
 * #find(Throwable)} to get it.
 */
public class WorkloadIdentityException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Categories from the WIF client behavior spec; identical in every SDK. */
  public enum Category {
    CONFIG_INVALID("config_invalid"),
    SOURCE_TOKEN_UNAVAILABLE("source_token_unavailable"),
    EXCHANGE_REJECTED("exchange_rejected"),
    EXCHANGE_UNAVAILABLE("exchange_unavailable"),
    TOKEN_REJECTED("token_rejected");

    private final String value;

    Category(String value) {
      this.value = value;
    }

    /** The spec's name for the category, such as {@code config_invalid}. */
    public String value() {
      return value;
    }
  }

  private final Category category;
  private final String oauthError;
  private final String oauthErrorDescription;
  private final boolean permanent;

  WorkloadIdentityException(
    Category category,
    String message,
    String oauthError,
    String oauthErrorDescription,
    boolean permanent
  ) {
    super(message);
    this.category = category;
    this.oauthError = oauthError;
    this.oauthErrorDescription = oauthErrorDescription;
    this.permanent = permanent;
  }

  public Category category() {
    return category;
  }

  /** The exchange's OAuth {@code error}, on {@link Category#EXCHANGE_REJECTED} only. */
  public Optional<String> oauthError() {
    return Optional.ofNullable(oauthError);
  }

  /** The exchange's OAuth {@code error_description}, on {@link Category#EXCHANGE_REJECTED} only. */
  public Optional<String> oauthErrorDescription() {
    return Optional.ofNullable(oauthErrorDescription);
  }

  /** The WIF failure in {@code throwable}'s cause chain, if there is one. */
  public static Optional<WorkloadIdentityException> find(Throwable throwable) {
    for (Throwable t = throwable; t != null; t = t.getCause() == t ? null : t.getCause()) {
      if (t instanceof WorkloadIdentityException) {
        return Optional.of((WorkloadIdentityException) t);
      }
    }
    return Optional.empty();
  }

  /** Whether retrying the attempt that threw it is pointless. */
  boolean isPermanent() {
    return category == Category.CONFIG_INVALID || permanent;
  }

  private static WorkloadIdentityException of(Category category, String cause, boolean permanent) {
    return new WorkloadIdentityException(
      category,
      "ElevenLabs WIF " + category.value() + ": " + cause,
      null,
      null,
      permanent
    );
  }

  static WorkloadIdentityException configInvalid(String cause) {
    return of(Category.CONFIG_INVALID, cause, true);
  }

  static WorkloadIdentityException sourceUnavailable(String cause) {
    return of(Category.SOURCE_TOKEN_UNAVAILABLE, cause, false);
  }

  /** A source_token_unavailable that no retry can fix, such as an unset variable or a refused URL. */
  static WorkloadIdentityException sourceMisconfigured(String cause) {
    return of(Category.SOURCE_TOKEN_UNAVAILABLE, cause, true);
  }

  static WorkloadIdentityException exchangeUnavailable(String cause) {
    return of(Category.EXCHANGE_UNAVAILABLE, cause, false);
  }

  static WorkloadIdentityException tokenRejected(String cause) {
    return of(Category.TOKEN_REJECTED, cause, false);
  }
}
