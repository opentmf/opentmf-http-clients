package org.opentmf.client.common.observe;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

/**
 * Why a call failed, as a short fixed list: the values of a meter's {@code cause} label. It names
 * a kind of failure and never anything the peer sent.
 *
 * @since 3.1.0
 */
public enum FailureCause {
  /** The peer refused the call: a 4xx other than 408 and 429. */
  REFUSED,
  /** The peer asked for fewer calls: 429. */
  THROTTLED,
  /** The peer could not serve the call: a 5xx or 408. */
  UNAVAILABLE,
  /** No answer came back: the connection failed, broke or timed out. */
  TRANSPORT,
  /** The peer answered with a success status, but the answer cannot be used. */
  UNUSABLE_ANSWER,
  /** The client's own open circuit breaker or full bulkhead rejected the call. */
  REJECTED,
  /** Anything else. */
  OTHER;

  /** The cause an error status stands for; {@link #OTHER} for one that is not an error. */
  public static FailureCause ofStatus(@Nullable HttpStatusCode status) {
    if (status == null || !status.isError()) {
      return OTHER;
    }
    if (status.value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
      return THROTTLED;
    }
    return status.is5xxServerError() || status.value() == HttpStatus.REQUEST_TIMEOUT.value()
        ? UNAVAILABLE
        : REFUSED;
  }
}
