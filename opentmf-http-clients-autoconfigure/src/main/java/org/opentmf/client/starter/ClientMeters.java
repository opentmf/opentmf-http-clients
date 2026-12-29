package org.opentmf.client.starter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.noop.NoopCounter;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.opentmf.client.bearer.observe.TokenFetchListener;
import org.opentmf.client.common.model.BearerAuthConfig;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.observe.FailureCause;
import org.opentmf.client.common.observe.RetryListener;

/**
 * What an operator watches per configured client, on the application's {@link MeterRegistry}:
 *
 * <ul>
 *   <li>{@value #RETRIES}{@code {client, call=api|token, cause}}: retries made;</li>
 *   <li>{@value #TOKEN_FETCH_FAILURES}{@code {client, cause}}: failed token fetches;</li>
 *   <li>{@value #TOKEN_SUPPRESSED}{@code {client, memory=failure|refusal}}: token requests failed
 *       from a memory, without a call;</li>
 *   <li>{@value #TOKEN_REFUSED}{@code {client}}: tokens an API refused as invalid;</li>
 *   <li>{@value #CERTIFICATE_EXPIRY}{@code {client, store=key|trust}}: time until the first
 *       certificate of a configured store expires.</li>
 * </ul>
 *
 * <p>{@code client} is the configured client's name and every other label comes from a fixed
 * list; no label ever carries anything a peer sent. Every series is registered when its client is
 * built, so it is there at zero before the first event. {@link #deregister(String)} removes them
 * (dynamic client evict).</p>
 *
 * <p>A meter never decides about a client: one that cannot be registered or read is logged and
 * left out, and the client is built without it.</p>
 *
 * @since 3.1.0
 */
@Slf4j
public class ClientMeters {

  public static final String RETRIES = "opentmf.client.retries";
  public static final String TOKEN_FETCH_FAILURES = "opentmf.client.token.fetch.failures";
  public static final String TOKEN_SUPPRESSED = "opentmf.client.token.suppressed";
  public static final String TOKEN_REFUSED = "opentmf.client.token.refused";
  public static final String CERTIFICATE_EXPIRY = "opentmf.client.certificate.expiry";

  private static final String CLIENT = "client";
  private static final String CAUSE = "cause";
  private static final Counter UNREGISTERED = new NoopCounter(
      new Meter.Id("unregistered", Tags.empty(), null, null, Meter.Type.COUNTER));
  private static final Set<FailureCause> API_RETRY_CAUSES =
      Set.of(FailureCause.THROTTLED, FailureCause.UNAVAILABLE);
  private static final Set<FailureCause> TOKEN_RETRY_CAUSES =
      Set.of(FailureCause.THROTTLED, FailureCause.UNAVAILABLE, FailureCause.TRANSPORT);

  private final MeterRegistry meterRegistry;
  private final Map<String, Set<Meter.Id>> countersByClient = new ConcurrentHashMap<>();
  private final Map<String, Set<Meter.Id>> certificatesByClient = new ConcurrentHashMap<>();

  public ClientMeters(MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
  }

  /** Counts the retries of the client's own calls. */
  public RetryListener apiRetries(String clientId) {
    var retries = retries(clientId, "api", API_RETRY_CAUSES);
    return failure -> increment(retries, FailureCause.ofStatus(failure.getStatusCode()));
  }

  /**
   * Counts what happens around the client's token fetches, and hands every settled fetch to
   * {@code fetches}, which counts those.
   */
  public TokenFetchListener tokenFetches(String clientId, BearerAuthConfig bearerAuth,
      TokenFetchListener fetches) {
    return new CountingTokenListener(clientId, bearerAuth, fetches);
  }

  /**
   * Shows when the first certificate of each configured store expires, below zero once it has.
   * The stores are read once, here; a client without certificates shows nothing. Called again
   * for a name (dynamic client replace), it shows the new client's certificates only.
   */
  public void certificateExpiry(String clientId, ClientProperties properties) {
    remove(certificatesByClient.remove(clientId));
    var certificates = properties.getCertificates();
    if (certificates == null) {
      return;
    }
    try {
      certificateGauge(clientId, "key", CertificateExpiry.ofKeyStore(certificates.getKeyStore()));
      certificateGauge(clientId, "trust",
          CertificateExpiry.ofTrustStore(certificates.getTrustStore()));
    } catch (GeneralSecurityException | IOException | RuntimeException e) {
      // a store that cannot be read or decoded is for the client's own SSL set-up to report
      log.warn("No {} for client '{}': its certificates could not be shown ({})",
          CERTIFICATE_EXPIRY, clientId, e.getClass().getSimpleName());
    }
  }

  /** Removes the meters of the client. */
  public void deregister(String clientId) {
    remove(countersByClient.remove(clientId));
    remove(certificatesByClient.remove(clientId));
  }

  private void certificateGauge(String clientId, String store, @Nullable Instant expiry) {
    if (expiry == null) {
      return;
    }
    var gauge = TimeGauge
        .builder(CERTIFICATE_EXPIRY,
            () -> expiry.toEpochMilli() - meterRegistry.config().clock().wallTime(),
            TimeUnit.MILLISECONDS)
        .tag(CLIENT, clientId)
        .tag("store", store)
        .description("Time until the first certificate of the tagged client's store expires")
        .register(meterRegistry);
    remember(certificatesByClient, clientId, gauge);
  }

  private Map<FailureCause, Counter> retries(String clientId, String call,
      Set<FailureCause> causes) {
    var counters = new EnumMap<FailureCause, Counter>(FailureCause.class);
    causes.forEach(cause -> counters.put(cause, counter(clientId, Counter.builder(RETRIES)
        .tag("call", call)
        .tag(CAUSE, label(cause))
        .description("Retries of failed calls of the tagged client, by cause of the failure"))));
    return counters;
  }

  /**
   * The registered counter; one that counts nothing when the registry refuses it, for example
   * because the application has a meter of another type under the same name.
   */
  private Counter counter(String clientId, Counter.Builder builder) {
    try {
      var counter = builder.tag(CLIENT, clientId).register(meterRegistry);
      remember(countersByClient, clientId, counter);
      return counter;
    } catch (RuntimeException e) {
      log.warn("Client '{}' is built without one of its counters", clientId, e);
      return UNREGISTERED;
    }
  }

  private static void remember(Map<String, Set<Meter.Id>> byClient, String clientId,
      Meter meter) {
    byClient.computeIfAbsent(clientId, id -> ConcurrentHashMap.newKeySet()).add(meter.getId());
  }

  private void remove(@Nullable Collection<Meter.Id> meterIds) {
    if (meterIds != null) {
      meterIds.forEach(meterRegistry::remove);
    }
  }

  private static <T> void increment(Map<T, Counter> counters, T value) {
    var counter = counters.get(value);
    if (counter != null) {
      counter.increment();
    }
  }

  private static String label(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }

  private final class CountingTokenListener implements TokenFetchListener {

    private final TokenFetchListener fetches;
    private final Map<FailureCause, Counter> failures = new EnumMap<>(FailureCause.class);
    private final Map<FailureCause, Counter> retries;
    private final Map<Memory, Counter> suppressed = new EnumMap<>(Memory.class);
    private final Counter refused;

    private CountingTokenListener(String clientId, BearerAuthConfig bearerAuth,
        TokenFetchListener fetches) {
      this.fetches = fetches;
      for (var cause : FailureCause.values()) {
        failures.put(cause, counter(clientId, Counter.builder(TOKEN_FETCH_FAILURES)
            .tag(CAUSE, label(cause))
            .description("Failed bearer token fetches of the tagged client, by cause")));
      }
      retries = ClientMeters.this.retries(clientId, "token", TOKEN_RETRY_CAUSES);
      if (bearerAuth.getFailureMemory() != null) {
        suppressed.put(Memory.FAILURE, suppressedCounter(clientId, Memory.FAILURE));
      }
      if (bearerAuth.getRefusalMemory() != null) {
        suppressed.put(Memory.REFUSAL, suppressedCounter(clientId, Memory.REFUSAL));
      }
      refused = counter(clientId, Counter.builder(TOKEN_REFUSED)
          .description("Bearer tokens of the tagged client that an API refused as invalid"));
    }

    private Counter suppressedCounter(String clientId, Memory memory) {
      return counter(clientId, Counter.builder(TOKEN_SUPPRESSED)
          .tag("memory", label(memory))
          .description("Bearer token requests of the tagged client failed from a memory of the"
              + " last failure, without a call"));
    }

    @Override
    public void onTokenFetch(URI tokenUrl, Outcome outcome) {
      fetches.onTokenFetch(tokenUrl, outcome);
    }

    @Override
    public void onTokenFetchFailed(URI tokenUrl, FailureCause cause) {
      increment(failures, cause);
    }

    @Override
    public void onTokenRetry(URI tokenUrl, FailureCause cause) {
      increment(retries, cause);
    }

    @Override
    public void onTokenSuppressed(Memory memory) {
      increment(suppressed, memory);
    }

    @Override
    public void onTokenRefused() {
      refused.increment();
    }
  }
}
