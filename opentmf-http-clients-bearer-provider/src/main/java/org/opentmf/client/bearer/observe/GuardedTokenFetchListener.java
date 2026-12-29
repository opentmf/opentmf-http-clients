package org.opentmf.client.bearer.observe;

import java.net.URI;
import lombok.extern.slf4j.Slf4j;
import org.opentmf.client.common.observe.FailureCause;

/** Passes every event on; what the listener throws is logged and goes no further. */
@Slf4j
final class GuardedTokenFetchListener implements TokenFetchListener {

  private final TokenFetchListener listener;

  GuardedTokenFetchListener(TokenFetchListener listener) {
    this.listener = listener;
  }

  @Override
  public void onTokenFetch(URI tokenUrl, Outcome outcome) {
    guard(() -> listener.onTokenFetch(tokenUrl, outcome));
  }

  @Override
  public void onTokenFetchFailed(URI tokenUrl, FailureCause cause) {
    guard(() -> listener.onTokenFetchFailed(tokenUrl, cause));
  }

  @Override
  public void onTokenRetry(URI tokenUrl, FailureCause cause) {
    guard(() -> listener.onTokenRetry(tokenUrl, cause));
  }

  @Override
  public void onTokenSuppressed(Memory memory) {
    guard(() -> listener.onTokenSuppressed(memory));
  }

  @Override
  public void onTokenRefused() {
    guard(listener::onTokenRefused);
  }

  private static void guard(Runnable event) {
    try {
      event.run();
    } catch (RuntimeException e) {
      log.warn("A token fetch listener failed; the token call goes on as without it", e);
    }
  }
}
