package org.opentmf.client.common.observe;

import org.opentmf.client.common.exception.OpenTmfClientResponseException;

/**
 * Told of every retry of one client's failed calls. A client built by the library attaches its
 * listener to the failures it raises
 * ({@link OpenTmfClientResponseException#attachRetryListener(RetryListener)}); the retry
 * utilities {@code SyncClientUtil.executeWithRetry} and {@code WebClientUtil.retry} tell the
 * listener of the failure they retry, right before the next attempt. So a retry is reported on
 * the client whose call failed, although the utilities do not know any client.
 *
 * <p>Deliberately free of any metrics-library type; the autoconfigure module supplies a
 * Micrometer-backed one when a {@code MeterRegistry} bean exists.</p>
 *
 * @since 3.1.0
 */
@FunctionalInterface
public interface RetryListener {

  /**
   * The call that failed with {@code failure} is about to be attempted again. What it throws is
   * logged and does not stop the retry.
   */
  void onRetry(OpenTmfClientResponseException failure);
}
