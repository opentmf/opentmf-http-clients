package org.opentmf.client.starter;

import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.io.ConnectionEndpoint;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.client5.http.io.LeaseRequest;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.pool.ConnPoolControl;
import org.apache.hc.core5.pool.PoolStats;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

/**
 * A pooling connection manager whose leases are timed: how long a call waited until it had a
 * connection of the pool, or gave up. Everything else is the wrapped manager's.
 *
 * <p>It implements every interface of the wrapped manager. {@link ConnPoolControl} is not a
 * formality: {@code HttpClientBuilder.evictIdleConnections} starts its evictor only for a manager
 * that has it, and says nothing otherwise.</p>
 *
 * <p>A timer that throws changes no lease: the call gets its connection or the manager's own
 * failure. The first throw is logged; the others are not, because every call comes through
 * here.</p>
 */
@Slf4j
final class TimedConnectionManager
    implements HttpClientConnectionManager, ConnPoolControl<HttpRoute> {

  private final PoolingHttpClientConnectionManager delegate;
  private final Timer leased;
  private final Timer failed;
  private final AtomicBoolean timerFailureLogged = new AtomicBoolean();

  TimedConnectionManager(PoolingHttpClientConnectionManager delegate, Timer leased,
      Timer failed) {
    this.delegate = delegate;
    this.leased = leased;
    this.failed = failed;
  }

  @Override
  public LeaseRequest lease(String id, HttpRoute route, Timeout requestTimeout, Object state) {
    return new TimedLeaseRequest(delegate.lease(id, route, requestTimeout, state));
  }

  @Override
  public void release(ConnectionEndpoint endpoint, Object newState, TimeValue validDuration) {
    delegate.release(endpoint, newState, validDuration);
  }

  @Override
  public void connect(ConnectionEndpoint endpoint, TimeValue connectTimeout, HttpContext context)
      throws IOException {
    delegate.connect(endpoint, connectTimeout, context);
  }

  @Override
  public void upgrade(ConnectionEndpoint endpoint, HttpContext context) throws IOException {
    delegate.upgrade(endpoint, context);
  }

  @Override
  public void close() {
    delegate.close();
  }

  @Override
  public void close(CloseMode closeMode) {
    delegate.close(closeMode);
  }

  @Override
  public void setMaxTotal(int max) {
    delegate.setMaxTotal(max);
  }

  @Override
  public int getMaxTotal() {
    return delegate.getMaxTotal();
  }

  @Override
  public void setDefaultMaxPerRoute(int max) {
    delegate.setDefaultMaxPerRoute(max);
  }

  @Override
  public int getDefaultMaxPerRoute() {
    return delegate.getDefaultMaxPerRoute();
  }

  @Override
  public void setMaxPerRoute(HttpRoute route, int max) {
    delegate.setMaxPerRoute(route, max);
  }

  @Override
  public int getMaxPerRoute(HttpRoute route) {
    return delegate.getMaxPerRoute(route);
  }

  @Override
  public void closeIdle(TimeValue idleTime) {
    delegate.closeIdle(idleTime);
  }

  @Override
  public void closeExpired() {
    delegate.closeExpired();
  }

  @Override
  public Set<HttpRoute> getRoutes() {
    return delegate.getRoutes();
  }

  @Override
  public PoolStats getTotalStats() {
    return delegate.getTotalStats();
  }

  @Override
  public PoolStats getStats(HttpRoute route) {
    return delegate.getStats(route);
  }

  private final class TimedLeaseRequest implements LeaseRequest {

    private final LeaseRequest request;

    private TimedLeaseRequest(LeaseRequest request) {
      this.request = request;
    }

    @Override
    public ConnectionEndpoint get(Timeout timeout)
        throws InterruptedException, ExecutionException, TimeoutException {
      long start = System.nanoTime();
      var timer = failed;
      try {
        var endpoint = request.get(timeout);
        timer = leased;
        return endpoint;
      } finally {
        recordWait(timer, System.nanoTime() - start);
      }
    }

    @Override
    public boolean cancel() {
      return request.cancel();
    }

    private void recordWait(Timer timer, long nanos) {
      try {
        timer.record(nanos, TimeUnit.NANOSECONDS);
      } catch (RuntimeException e) {
        if (timerFailureLogged.compareAndSet(false, true)) {
          log.warn("The wait for a pooled connection could not be recorded; the calls go on", e);
        }
      }
    }
  }
}
