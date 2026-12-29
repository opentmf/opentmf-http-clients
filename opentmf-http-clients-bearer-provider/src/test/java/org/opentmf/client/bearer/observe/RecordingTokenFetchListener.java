package org.opentmf.client.bearer.observe;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.opentmf.client.common.observe.FailureCause;

/** Test double that keeps every notification in order. */
public class RecordingTokenFetchListener implements TokenFetchListener {

  public record Notification(URI tokenUrl, Outcome outcome) {
  }

  private final List<Notification> notifications = new CopyOnWriteArrayList<>();
  private final List<FailureCause> failures = new CopyOnWriteArrayList<>();
  private final List<FailureCause> retries = new CopyOnWriteArrayList<>();
  private final List<Memory> suppressed = new CopyOnWriteArrayList<>();
  private final AtomicInteger refused = new AtomicInteger();

  @Override
  public void onTokenFetch(URI tokenUrl, Outcome outcome) {
    notifications.add(new Notification(tokenUrl, outcome));
  }

  @Override
  public void onTokenFetchFailed(URI tokenUrl, FailureCause cause) {
    failures.add(cause);
  }

  @Override
  public void onTokenRetry(URI tokenUrl, FailureCause cause) {
    retries.add(cause);
  }

  @Override
  public void onTokenSuppressed(Memory memory) {
    suppressed.add(memory);
  }

  @Override
  public void onTokenRefused() {
    refused.incrementAndGet();
  }

  /** The causes of the failed mints, in order. */
  public List<FailureCause> failures() {
    return List.copyOf(failures);
  }

  /** The causes of the retries, in order. */
  public List<FailureCause> retries() {
    return List.copyOf(retries);
  }

  /** The memories that failed a request, one entry per request. */
  public List<Memory> suppressed() {
    return List.copyOf(suppressed);
  }

  public int refused() {
    return refused.get();
  }

  public List<Outcome> outcomes() {
    var outcomes = new ArrayList<Outcome>();
    notifications.forEach(n -> outcomes.add(n.outcome()));
    return outcomes;
  }

  public List<Notification> notifications() {
    return List.copyOf(notifications);
  }
}
