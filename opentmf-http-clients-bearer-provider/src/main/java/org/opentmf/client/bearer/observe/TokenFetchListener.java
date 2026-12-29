package org.opentmf.client.bearer.observe;

import java.net.URI;
import org.opentmf.client.common.observe.FailureCause;

/**
 * Receives one notification per bearer-token mint, after the fetch has settled. The library's
 * token clients call it with {@link Outcome#OK} when the first attempt succeeded,
 * {@link Outcome#RETRIED} when a later attempt did, and {@link Outcome#FAILED} when the mint
 * threw — whatever the cause. Exactly one notification per {@code getToken} call that reached
 * the token endpoint; cache hits are not reported.
 *
 * <p>The other methods report what happens around a mint and do nothing unless overridden, so a
 * listener may stay a lambda. A listener only observes: what it throws is logged, and the token
 * call goes on as without it.</p>
 *
 * <p>Deliberately free of any metrics-library type, so the bearer provider stays usable without
 * Micrometer. The autoconfigure module supplies a Micrometer-backed implementation when a
 * {@code MeterRegistry} bean exists.</p>
 */
@FunctionalInterface
public interface TokenFetchListener {

  /** How a mint ended. */
  enum Outcome {
    /** The first attempt returned a token. */
    OK,
    /** A retry returned a token after an earlier attempt failed. */
    RETRIED,
    /** No token: the mint threw (transport failure after the retry, or a status error). */
    FAILED
  }

  /** Which opt-in memory of the last failed mint answered a token request. */
  enum Memory {
    /** {@code bearer-auth.failure-memory}: a retryable failure. */
    FAILURE,
    /** {@code bearer-auth.refusal-memory}: a refused credential. */
    REFUSAL
  }

  /**
   * @param tokenUrl the token endpoint, without a user part, a query or a fragment of the
   *                 configured URL
   * @param outcome  how the mint ended
   */
  void onTokenFetch(URI tokenUrl, Outcome outcome);

  /**
   * A mint failed. Called once per failed mint, in addition to
   * {@link #onTokenFetch(URI, Outcome)} with {@link Outcome#FAILED}.
   *
   * @param tokenUrl the token endpoint, as in {@link #onTokenFetch(URI, Outcome)}
   * @param cause    the kind of failure; never anything the endpoint sent
   * @since 3.1.0
   */
  default void onTokenFetchFailed(URI tokenUrl, FailureCause cause) {
  }

  /**
   * A token call is about to be attempted again: by the token client itself, or by a caller's
   * retry that the failed mint caused.
   *
   * @param tokenUrl the token endpoint, as in {@link #onTokenFetch(URI, Outcome)}
   * @param cause    why the attempt before failed
   * @since 3.1.0
   */
  default void onTokenRetry(URI tokenUrl, FailureCause cause) {
  }

  /**
   * A token request failed at once from a memory of the last failed mint, without a call to the
   * token endpoint. Called once per request.
   *
   * @since 3.1.0
   */
  default void onTokenSuppressed(Memory memory) {
  }

  /**
   * An API refused a token of this client as invalid, and the token was dropped from the cache.
   * Called once per refused token: calls that were refused with the same token at the same time
   * are one.
   *
   * @since 3.1.0
   */
  default void onTokenRefused() {
  }

  /**
   * The given listener, made safe to call: what it throws is logged and changes neither a token
   * nor a failure that a caller gets. The library's token clients and services guard the listener
   * they are given.
   *
   * @since 3.1.0
   */
  static TokenFetchListener guarded(TokenFetchListener listener) {
    return listener instanceof GuardedTokenFetchListener
        ? listener : new GuardedTokenFetchListener(listener);
  }

  /** A listener that ignores every notification. */
  static TokenFetchListener noop() {
    return (tokenUrl, outcome) -> {
    };
  }
}
