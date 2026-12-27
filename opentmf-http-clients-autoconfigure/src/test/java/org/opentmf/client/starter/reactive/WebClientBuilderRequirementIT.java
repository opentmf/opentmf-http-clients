package org.opentmf.client.starter.reactive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.model.ClientType;
import org.opentmf.client.common.resilience.ResilienceRegistries;
import org.opentmf.client.starter.OpentmfHttpClientsAutoConfiguration;
import org.opentmf.client.starter.TokenFetchMeters;
import org.opentmf.client.starter.registry.HttpClientRegistry;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webclient.autoconfigure.WebClientAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * Only a reactive client needs a {@code WebClient.Builder} bean. With both modules present, as
 * with the umbrella starter, an application whose clients are all synchronous starts without one,
 * and a reactive client without one is refused with a message that says what to add.
 */
class WebClientBuilderRequirementIT {

  private static final String BOOT_STARTER = "spring-boot-starter-webclient";
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  /** An application's own builder, a new one for each request as Spring Boot's is. */
  @Configuration(proxyBeanMethods = false)
  static class OwnBuilder {

    static final List<WebClient.Builder> CREATED = new CopyOnWriteArrayList<>();

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    WebClient.Builder ownWebClientBuilder() {
      var builder = spy(WebClient.builder());
      CREATED.add(builder);
      return builder;
    }

    @Bean
    ObservationRegistry observationRegistry() {
      return ObservationRegistry.create();
    }
  }

  private static DisposableServer peer;
  private static String peerUrl;

  @BeforeAll
  static void start() {
    peer = HttpServer.create().port(0)
        .route(routes -> routes.get("/ping",
            (request, response) -> response.sendString(Mono.just("pong"))))
        .bindNow();
    peerUrl = "http://localhost:" + peer.port();
  }

  @AfterAll
  static void stop() {
    peer.disposeNow();
  }

  private static ApplicationContextRunner runner(String clientType) {
    return new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(OpentmfHttpClientsAutoConfiguration.class))
        .withPropertyValues(
            "opentmf.client-type=" + clientType,
            "opentmf.http-clients.catalog.base-url=" + peerUrl);
  }

  private static ClientProperties properties() {
    var properties = new ClientProperties();
    properties.setBaseUrl(peerUrl);
    return properties;
  }

  private static String ping(RestClient client) {
    return client.get().uri("/ping").retrieve().body(String.class);
  }

  private static String ping(WebClient client) {
    return client.get().uri("/ping").retrieve().bodyToMono(String.class).block(TIMEOUT);
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache"})
  void synchronousClientsOnly_startWithoutABuilder(String clientType) {
    runner(clientType).run(context -> {
      assertThat(context).hasNotFailed();
      assertThat(context).doesNotHaveBean(WebClient.Builder.class);
      assertThat(ping(context.getBean("catalogRestClient", RestClient.class))).isEqualTo("pong");
    });
  }

  @Test
  void reactiveClient_withoutABuilder_stopsTheStartAndNamesWhatIsMissing() {
    runner("netty").run(context -> {
      assertThat(context).hasFailed();
      assertThat(context.getStartupFailure()).rootCause()
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("'catalog'")
          .hasMessageContaining(BOOT_STARTER);
    });
  }

  @Test
  void reactiveClientAddedAtRuntime_withoutABuilder_isRefusedAndTheOthersGoOn() {
    runner("jdk").run(context -> {
      assertThat(context).hasNotFailed();
      var registry = context.getBean(HttpClientRegistry.class);
      var dynamic = registry.getOrCreateRestClient("orders", ClientType.JDK, properties());
      var properties = properties();

      assertThatThrownBy(() -> registry.getOrCreateReactive("events", properties))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("'events'")
          .hasMessageContaining(BOOT_STARTER);

      assertThat(registry.names()).containsExactly("orders");
      assertThat(ping(dynamic.restClient())).isEqualTo("pong");
      assertThat(ping(context.getBean("catalogRestClient", RestClient.class))).isEqualTo("pong");
    });
  }

  @Test
  void ownBuilder_isFetchedOnceAndServesEveryReactiveClient() {
    OwnBuilder.CREATED.clear();
    runner("netty")
        .withConfiguration(AutoConfigurations.of(WebClientAutoConfiguration.class))
        .withUserConfiguration(OwnBuilder.class)
        .withPropertyValues("opentmf.http-clients.billing.base-url=" + peerUrl)
        .run(context -> {
          assertThat(context).hasNotFailed();
          var dynamic = context.getBean(HttpClientRegistry.class)
              .getOrCreateReactive("events", properties());

          assertThat(OwnBuilder.CREATED).hasSize(1);
          var builder = OwnBuilder.CREATED.get(0);
          verify(builder, times(1)).observationRegistry(any());
          verify(builder, atLeast(3)).clone();
          assertThat(ping(context.getBean("catalogWebClient", WebClient.class)))
              .isEqualTo("pong");
          assertThat(ping(context.getBean("billingWebClient", WebClient.class)))
              .isEqualTo("pong");
          assertThat(ping(dynamic.webClient())).isEqualTo("pong");
        });
  }

  @Test
  void constructorTakingTheBuilderItself_buildsClientsFromIt() {
    runner("jdk").withUserConfiguration(OwnBuilder.class).run(context -> {
      var builder = spy(WebClient.builder());
      var registrar = new ReactiveClientRegistrar(
          context.getSourceApplicationContext(ConfigurableApplicationContext.class),
          builder,
          context.getBeanProvider(ReactiveLogbookSupport.class),
          context.getBeanProvider(ResilienceRegistries.class),
          context.getBeanProvider(ObservationRegistry.class),
          context.getBeanProvider(TokenFetchMeters.class));

      registrar.registerBeans("direct", properties());

      verify(builder, atLeast(1)).clone();
      assertThat(ping(context.getBean("directWebClient", WebClient.class))).isEqualTo("pong");
      assertThat(context).hasBean("directTokenService");
    });
  }
}
