package org.opentmf.client.bearer.util;

import java.util.concurrent.TimeoutException;
import org.opentmf.client.bearer.exception.BearerTokenResponseException;
import org.opentmf.client.bearer.exception.BearerTokenTransportException;
import org.opentmf.client.common.exception.OpenTmfClientResilienceException;
import org.opentmf.client.common.exception.OpenTmfClientResponseException;
import org.opentmf.client.common.observe.FailureCause;

/**
 * The {@link FailureCause} of a failed token fetch.
 *
 * @since 3.1.0
 */
public final class TokenFailureCauses {

  private TokenFailureCauses() {
  }

  public static FailureCause of(Throwable failure) {
    if (failure instanceof BearerTokenResponseException) {
      return FailureCause.UNUSABLE_ANSWER;
    }
    if (failure instanceof OpenTmfClientResponseException e) {
      return FailureCause.ofStatus(e.getStatusCode());
    }
    if (failure instanceof OpenTmfClientResilienceException) {
      return FailureCause.REJECTED;
    }
    // a TimeoutException is the time limit of a reactive client's resilience settings
    return failure instanceof BearerTokenTransportException
        || failure instanceof TimeoutException
        || TransportFailures.hasIoCause(failure)
        ? FailureCause.TRANSPORT
        : FailureCause.OTHER;
  }
}
