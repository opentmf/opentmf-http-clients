package org.opentmf.client.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockserver.integration.ClientAndServer;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

/**
 * The library's meters in an application started the way a service starts: auto-configuration
 * only, the {@link MeterRegistry} made by Boot's metrics auto-configuration, none handed in by
 * the application. The other meter ITs hand the registry in as user configuration, which is
 * processed before every auto-configuration and so hid the ordering this pins.
 */
class MetersInAStartedApplicationIT {

  private static final List<String> POOL_GAUGES = List.of("opentmf.client.pool.leased",
      "opentmf.client.pool.available", "opentmf.client.pool.pending", "opentmf.client.pool.max");

  /** A service: auto-configuration, and the {@code WebClient.Builder} a reactive service has. */
  @SpringBootConfiguration
  @EnableAutoConfiguration
  static class Service {

    @Bean
    WebClient.Builder webClientBuilder() {
      return WebClient.builder();
    }
  }

  @Test
  void aStartedApplication_hasTheClientsMeters_andTheResilienceBinder() {
    try (var context = new SpringApplicationBuilder(Service.class)
        .web(WebApplicationType.NONE)
        .properties(
            "opentmf.http-clients.backend.client-type=apache",
            "opentmf.http-clients.backend.base-url=http://localhost:9999",
            "opentmf.http-clients.backend.bearer-auth.token-url=http://localhost:9999/token",
            "opentmf.http-clients.backend.bearer-auth.client-id=client",
            "opentmf.http-clients.backend.bearer-auth.client-secret=secret",
            "opentmf.http-clients.backend.bearer-auth.form-data.grant_type=client_credentials")
        .run()) {
      var registry = context.getBean(MeterRegistry.class);

      assertThat(registry.find(TokenFetchMeters.METER_NAME).tag("client", "backend").counters())
          .as("opentmf.client.token.fetch{client=backend}, one per outcome")
          .hasSize(3);
      for (var gauge : POOL_GAUGES) {
        assertThat(registry.find(gauge).tag("client", "backend").gauge()).as(gauge).isNotNull();
      }
      assertThat(registry.find(ClientMeters.RETRIES).tag("client", "backend").counters())
          .as("opentmf.client.retries{client=backend}, two for the calls, three for the token")
          .hasSize(5);
      assertThat(registry.find(ClientMeters.TOKEN_FETCH_FAILURES).tag("client", "backend")
          .counters()).as("one per cause").hasSize(7);
      assertThat(registry.find(ApachePoolMeters.POOL_WAIT).tag("client", "backend").timers())
          .as("one per outcome").hasSize(2);
      assertThat(context.getBeanProvider(ResilienceMetricsBinder.class).getIfAvailable())
          .as("the resilience4j meters binder")
          .isNotNull();
    }
  }

  /**
   * The library adds no wait timer of its own for {@code client-type: netty}: Reactor Netty has
   * one, which reaches the application's registry under the client's name.
   */
  @Test
  void aReactiveClientsWaitForAConnection_isInReactorNettysOwnTimer() {
    var server = ClientAndServer.startClientAndServer();
    server.when(request()).respond(response().withBody("ok")
        .withDelay(TimeUnit.MILLISECONDS, 300));
    try (var context = new SpringApplicationBuilder(Service.class)
        .web(WebApplicationType.NONE)
        .properties(
            "opentmf.http-clients.waiting.client-type=netty",
            "opentmf.http-clients.waiting.base-url=http://localhost:" + server.getLocalPort(),
            "opentmf.http-clients.waiting.max-connections=1")
        .run()) {
      var client = context.getBean("waitingWebClient", WebClient.class);

      var answers = Flux.range(0, 2)
          .flatMap(i -> client.get().uri("/orders").retrieve().bodyToMono(String.class))
          .collectList().block(Duration.ofSeconds(20));

      assertThat(answers).containsExactly("ok", "ok");
      var waits = context.getBean(MeterRegistry.class)
          .find("reactor.netty.connection.provider.pending.connections.time")
          .tag("name", "waiting").timers();
      assertThat(waits).as("the second call waited for the only connection")
          .anySatisfy(timer -> {
            assertThat(timer.count()).isPositive();
            assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThan(100.0);
          });
    } finally {
      server.stop();
    }
  }
}
