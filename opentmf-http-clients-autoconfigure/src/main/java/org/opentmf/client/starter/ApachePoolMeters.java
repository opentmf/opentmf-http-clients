package org.opentmf.client.starter;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.ToDoubleFunction;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.core5.pool.PoolStats;

/**
 * Per-client connection-pool gauges for Apache HttpClient 5:
 * {@code opentmf.client.pool.leased|available|pending|max}, tagged {@code client=<name>}; and
 * the timer {@value #POOL_WAIT}{@code {client, outcome=ok|failed}} of a client whose connection
 * manager is {@link #timed timed}.
 * Registered by the Apache factory whenever a client is built; other client types expose no
 * pool and register nothing. Re-registering a name (dynamic client replace) swaps the meters;
 * {@link #deregister(String)} removes them (dynamic client evict).
 */
public class ApachePoolMeters {

  /** How long a call waited for a connection of the pool. */
  public static final String POOL_WAIT = "opentmf.client.pool.wait";

  private final MeterRegistry meterRegistry;
  private final Map<String, List<Meter.Id>> metersByClient = new ConcurrentHashMap<>();

  public ApachePoolMeters(MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
  }

  public void register(String clientName, PoolingHttpClientConnectionManager connectionManager) {
    deregister(clientName);
    metersByClient.put(clientName, new CopyOnWriteArrayList<>(List.of(
        poolGauge("opentmf.client.pool.leased", clientName, connectionManager,
            PoolStats::getLeased),
        poolGauge("opentmf.client.pool.available", clientName, connectionManager,
            PoolStats::getAvailable),
        poolGauge("opentmf.client.pool.pending", clientName, connectionManager,
            PoolStats::getPending),
        poolGauge("opentmf.client.pool.max", clientName, connectionManager,
            PoolStats::getMax))));
  }

  /**
   * The connection manager to build the client on, so that every lease of a connection is timed:
   * {@code outcome=ok} when the call got one, {@code failed} when it gave up, mostly because the
   * client's {@code request-timeout} ran out. The connection's own set-up is not part of the wait.
   * To be called after {@link #register}, which drops the meters the name had before.
   *
   * @since 3.1.0
   */
  public HttpClientConnectionManager timed(String clientName,
      PoolingHttpClientConnectionManager connectionManager) {
    return new TimedConnectionManager(connectionManager, waitTimer(clientName, "ok"),
        waitTimer(clientName, "failed"));
  }

  private Timer waitTimer(String clientName, String outcome) {
    var timer = Timer.builder(POOL_WAIT)
        .tag("client", clientName)
        .tag("outcome", outcome)
        .description("Time a call of the tagged client waited for a pooled connection")
        .register(meterRegistry);
    metersByClient.computeIfAbsent(clientName, name -> new CopyOnWriteArrayList<>())
        .add(timer.getId());
    return timer;
  }

  public void deregister(String clientName) {
    var meterIds = metersByClient.remove(clientName);
    if (meterIds != null) {
      meterIds.forEach(meterRegistry::remove);
    }
  }

  private Meter.Id poolGauge(String name, String clientName,
      PoolingHttpClientConnectionManager connectionManager,
      ToDoubleFunction<PoolStats> statExtractor) {
    return Gauge
        .builder(name, connectionManager,
            cm -> statExtractor.applyAsDouble(cm.getTotalStats()))
        .tag("client", clientName)
        .description("Apache HttpClient 5 total pool statistic for the tagged client")
        .register(meterRegistry)
        .getId();
  }
}
