package org.opentmf.client.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.codec.autoconfigure.CodecsAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.webclient.autoconfigure.WebClientAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.module.SimpleModule;

/**
 * A client derived from {@code <id>WebClient} ({@code mutate()...build()}) decodes what the
 * application configured its JSON codecs for, as the bean itself does: here a Jackson module
 * that reads a price from one string. Spring re-applies the codec configuration of Boot's
 * {@code WebClient.Builder} on every derived build; a change that skipped it to save that work
 * would lose the application's configuration, and this cell would go red.
 */
class DerivedWebClientDecodesIT {

  record Price(String amount, String currency) {
  }

  record Offer(Price price) {
  }

  /** Reads {@code "12.50 EUR"} as a {@link Price}; plain Jackson cannot. */
  @Configuration(proxyBeanMethods = false)
  static class PriceModuleConfig {

    @Bean
    JacksonModule priceModule() {
      return new SimpleModule("price").addDeserializer(Price.class,
          new ValueDeserializer<Price>() {
            @Override
            public Price deserialize(JsonParser parser, DeserializationContext context) {
              var parts = parser.getString().split(" ", 2);
              return new Price(parts[0], parts[1]);
            }
          });
    }
  }

  /** The two ways consumers derive a client. */
  private static final List<UnaryOperator<WebClient.Builder>> DERIVATIONS = List.of(
      builder -> builder.filter((request, next) -> next.exchange(request)),
      builder -> builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer token"));

  private static final Offer OFFER = new Offer(new Price("12.50", "EUR"));

  private static DisposableServer peer;

  @BeforeAll
  static void start() {
    peer = HttpServer.create().port(0)
        .route(routes -> routes.get("/backend/offer", (request, response) -> response
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .sendString(Mono.just("{\"price\":\"12.50 EUR\"}"))))
        .bindNow();
  }

  @AfterAll
  static void stop() {
    peer.disposeNow();
  }

  private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
      .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
          CodecsAutoConfiguration.class, WebClientAutoConfiguration.class,
          OpentmfHttpClientsAutoConfiguration.class))
      .withUserConfiguration(PriceModuleConfig.class)
      .withPropertyValues("opentmf.client-type=netty",
          "opentmf.http-clients.backend.num-retries=0");

  @Test
  void aDerivedClientDecodesWhatItsParentWasConfiguredFor() {
    contextRunner.withPropertyValues("opentmf.http-clients.backend.base-url=" + baseUrl())
        .run(context -> {
          assertThat(context).hasNotFailed();
          var bean = (WebClient) context.getBean("backendWebClient");

          assertThat(offer(bean)).as("the bean").isEqualTo(OFFER);
          for (var derivation : DERIVATIONS) {
            assertThat(offer(derivation.apply(bean.mutate()).build()))
                .as("a derived client").isEqualTo(OFFER);
          }
        });
  }

  /** The control: without the application's configuration the price is not read. */
  @Test
  void aPlainClientCannotDecodeThePrice() {
    var plain = WebClient.builder().baseUrl(baseUrl()).build();

    assertThat(catchThrowable(() -> offer(plain))).isNotNull();
  }

  private static Offer offer(WebClient webClient) {
    return webClient.get().uri("/offer").retrieve().bodyToMono(Offer.class)
        .block(Duration.ofSeconds(10));
  }

  private static String baseUrl() {
    return "http://localhost:" + peer.port() + "/backend";
  }
}
