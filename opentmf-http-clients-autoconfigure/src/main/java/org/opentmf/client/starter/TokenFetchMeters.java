package org.opentmf.client.starter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.opentmf.client.bearer.observe.TokenFetchListener;
import org.opentmf.client.bearer.observe.TokenFetchListener.Outcome;

/**
 * Counts bearer-token mints per client and outcome on the application's {@link MeterRegistry}:
 * {@code opentmf.client.token.fetch{client=<id>, outcome=ok|retried|failed}} (Prometheus:
 * {@code opentmf_client_token_fetch_total}). One increment per mint; cache hits never reach the
 * token endpoint and are not counted.
 */
@Slf4j
public class TokenFetchMeters {

  public static final String METER_NAME = "opentmf.client.token.fetch";

  private final MeterRegistry meterRegistry;

  public TokenFetchMeters(MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
  }

  /**
   * A listener whose increments carry the given client id in the {@code client} tag. When the
   * registry refuses the counters, the client is built without them.
   */
  public TokenFetchListener listenerFor(String clientId) {
    try {
      return countingListener(clientId);
    } catch (RuntimeException e) {
      log.warn("Client '{}' is built without its {} counters", clientId, METER_NAME, e);
      return TokenFetchListener.noop();
    }
  }

  private TokenFetchListener countingListener(String clientId) {
    Map<Outcome, Counter> counters = new EnumMap<>(Outcome.class);
    for (Outcome outcome : Outcome.values()) {
      counters.put(outcome, Counter.builder(METER_NAME)
          .tag("client", clientId)
          .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
          .description("Bearer token mints by outcome for the tagged client")
          .register(meterRegistry));
    }
    return (tokenUrl, outcome) -> counters.get(outcome).increment();
  }
}
