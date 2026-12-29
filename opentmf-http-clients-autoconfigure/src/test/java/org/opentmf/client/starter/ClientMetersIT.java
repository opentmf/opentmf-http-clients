package org.opentmf.client.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockserver.model.HttpError.error;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.pause.PauseDetector;
import io.micrometer.core.instrument.noop.NoopCounter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.matchers.Times;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.opentmf.client.bearer.exception.BearerTokenException;
import org.opentmf.client.common.exception.OpenTmfClientResponseException;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.model.ClientType;
import org.opentmf.client.reactive.service.api.TokenService;
import org.opentmf.client.reactive.util.WebClientUtil;
import org.opentmf.client.rest.service.api.SyncTokenService;
import org.opentmf.client.rest.util.SyncClientUtil;
import org.opentmf.client.starter.registry.HttpClientRegistry;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * What the library counts and times per configured client: the retries, the failed token fetches
 * by cause, the token requests failed from a memory, the refused tokens, the wait for a pooled
 * connection and the time until a certificate expires. The meters are looked up by their names,
 * the way a dashboard does.
 */
class ClientMetersIT {

  private static final String RETRIES = "opentmf.client.retries";
  private static final String FETCH_FAILURES = "opentmf.client.token.fetch.failures";
  private static final String SUPPRESSED = "opentmf.client.token.suppressed";
  private static final String REFUSED = "opentmf.client.token.refused";
  private static final String POOL_WAIT = "opentmf.client.pool.wait";
  private static final String CERTIFICATE_EXPIRY = "opentmf.client.certificate.expiry";

  private static final List<String> CAUSES = List.of("refused", "throttled", "unavailable",
      "transport", "unusable_answer", "rejected", "other");
  private static final String TOKEN_JSON =
      "{\"access_token\":\"minted\",\"expires_in\":3600,\"token_type\":\"Bearer\"}";
  private static final Duration NO_WAIT = Duration.ofMillis(1);
  private static final Duration LIMIT = Duration.ofSeconds(20);

  private static ClientAndServer mockServer;
  private static String serverUrl;

  @Configuration(proxyBeanMethods = false)
  static class ReactiveInfraConfig {

    @Bean
    WebClient.Builder webClientBuilder() {
      return WebClient.builder();
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class MeterRegistryConfig {

    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }
  }

  @BeforeAll
  static void startMockServer() {
    mockServer = ClientAndServer.startClientAndServer();
    serverUrl = "http://localhost:" + mockServer.getLocalPort();
  }

  @AfterAll
  static void stopMockServer() {
    mockServer.stop();
  }

  @BeforeEach
  void reset() {
    mockServer.reset();
  }

  private final ApplicationContextRunner withoutRegistry = new ApplicationContextRunner()
      .withConfiguration(AutoConfigurations.of(OpentmfHttpClientsAutoConfiguration.class))
      .withUserConfiguration(ReactiveInfraConfig.class);
  private final ApplicationContextRunner contextRunner =
      withoutRegistry.withUserConfiguration(MeterRegistryConfig.class);

  // ---- retries of the client's own calls

  @ParameterizedTest
  @CsvSource({"jdk,503,unavailable", "apache,503,unavailable", "netty,503,unavailable",
      "jdk,429,throttled", "apache,429,throttled", "netty,429,throttled",
      "jdk,408,unavailable", "netty,500,unavailable"})
  void retriesOfAnApiCall_areCountedByCause(String type, int status, String cause) {
    mockServer.when(orders(), Times.exactly(2)).respond(response().withStatusCode(status));
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok"));

    contextRunner.withPropertyValues(client("backend", type)).run(context -> {
      assertThat(callWithRetry(context, "backend", 3)).isEqualTo("ok");

      var registry = context.getBean(MeterRegistry.class);
      assertThat(retries(registry, "backend", "api", cause)).isEqualTo(2.0);
      assertThat(total(registry, RETRIES)).as("no other series counted").isEqualTo(2.0);
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache", "netty"})
  void theAttemptAfterTheLastRetry_isNotCounted(String type) {
    mockServer.when(orders()).respond(response().withStatusCode(503));

    contextRunner.withPropertyValues(client("backend", type)).run(context -> {
      assertThat(catchThrowable(() -> callWithRetry(context, "backend", 1)))
          .isInstanceOf(OpenTmfClientResponseException.class);

      var registry = context.getBean(MeterRegistry.class);
      assertThat(retries(registry, "backend", "api", "unavailable")).isEqualTo(1.0);
    });
  }

  @ParameterizedTest
  @CsvSource({"jdk,400,", "netty,400,", "jdk,503,3600", "netty,503,3600"})
  void aCallThatIsNotRetried_countsNothing(String type, int status, String retryAfter) {
    var answer = response().withStatusCode(status);
    if (retryAfter != null) {
      answer.withHeader("Retry-After", retryAfter);
    }
    mockServer.when(orders()).respond(answer);

    contextRunner.withPropertyValues(client("backend", type)).run(context -> {
      assertThat(catchThrowable(() -> callWithRetry(context, "backend", 3)))
          .isInstanceOf(OpenTmfClientResponseException.class);

      var registry = context.getBean(MeterRegistry.class);
      assertThat(retries(registry, "backend", "api", "unavailable")).isEqualTo(0.0);
      assertThat(total(registry, RETRIES)).isZero();
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "netty"})
  void aClientDerivedFromTheBean_countsOnItsClient(String type) {
    mockServer.when(orders(), Times.once()).respond(response().withStatusCode(503));
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok"));

    contextRunner.withPropertyValues(client("backend", type)).run(context -> {
      if ("netty".equals(type)) {
        var derived = context.getBean("backendWebClient", WebClient.class).mutate()
            .defaultHeader("X-Derived", "yes").build();
        derived.get().uri("/orders").retrieve().bodyToMono(String.class)
            .retryWhen(WebClientUtil.retry(1, NO_WAIT)).block(LIMIT);
      } else {
        var derived = context.getBean("backendRestClient", RestClient.class).mutate()
            .defaultHeader("X-Derived", "yes").build();
        SyncClientUtil.executeWithRetry(
            () -> derived.get().uri("/orders").retrieve().body(String.class), 1, NO_WAIT);
      }

      assertThat(retries(context.getBean(MeterRegistry.class), "backend", "api", "unavailable"))
          .isEqualTo(1.0);
    });
  }

  @Test
  void eachClientCountsItsOwnRetries() {
    mockServer.when(orders(), Times.once()).respond(response().withStatusCode(503));
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok"));

    contextRunner.withPropertyValues(client("first", "jdk"))
        .withPropertyValues(client("second", "jdk")).run(context -> {
          callWithRetry(context, "first", 1);
          callWithRetry(context, "second", 1);

          var registry = context.getBean(MeterRegistry.class);
          assertThat(retries(registry, "first", "api", "unavailable")).isEqualTo(1.0);
          assertThat(retries(registry, "second", "api", "unavailable")).isEqualTo(0.0);
        });
  }

  // ---- retries of the token call

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache", "netty"})
  void aRetriedTokenStatus_isCountedAsATokenRetry(String type) {
    mockServer.when(tokenCall(), Times.once()).respond(response().withStatusCode(503));
    mockServer.when(tokenCall()).respond(token());

    contextRunner.withPropertyValues(bearerClient("backend", type)).withPropertyValues(
        "opentmf.http-clients.backend.num-retries=1").run(context -> {
          assertThat(fetchToken(context, "backend")).isEqualTo("minted");

          var registry = context.getBean(MeterRegistry.class);
          assertThat(retries(registry, "backend", "token", "unavailable")).isEqualTo(1.0);
          assertThat(total(registry, RETRIES)).isEqualTo(1.0);
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache", "netty"})
  void aRetriedTokenTransportFailure_isCountedAsATokenRetry(String type) {
    mockServer.when(tokenCall(), Times.once()).error(error().withDropConnection(true));
    mockServer.when(tokenCall()).respond(token());

    contextRunner.withPropertyValues(bearerClient("backend", type)).run(context -> {
      assertThat(fetchToken(context, "backend")).isEqualTo("minted");

      var registry = context.getBean(MeterRegistry.class);
      assertThat(retries(registry, "backend", "token", "transport")).isEqualTo(1.0);
      assertThat(total(registry, RETRIES)).isEqualTo(1.0);
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "netty"})
  void anApplicationsRetryAfterAFailedTokenFetch_isCountedAsATokenRetry(String type) {
    mockServer.when(tokenCall(), Times.once()).respond(response().withStatusCode(503));
    mockServer.when(tokenCall()).respond(token());

    contextRunner.withPropertyValues(bearerClient("backend", type)).run(context -> {
      if ("netty".equals(type)) {
        context.getBean("backendTokenService", TokenService.class).getToken()
            .retryWhen(WebClientUtil.retry(1, NO_WAIT)).block(LIMIT);
      } else {
        SyncClientUtil.executeWithRetry(() -> fetchToken(context, "backend"), 1, NO_WAIT);
      }

      var registry = context.getBean(MeterRegistry.class);
      assertThat(retries(registry, "backend", "token", "unavailable")).isEqualTo(1.0);
      assertThat(total(registry, RETRIES)).isEqualTo(1.0);
    });
  }

  // ---- failed token fetches by cause

  @ParameterizedTest
  @CsvSource({
      "jdk,400,refused", "jdk,401,refused", "jdk,404,refused", "jdk,429,throttled",
      "jdk,408,unavailable", "jdk,500,unavailable", "jdk,503,unavailable",
      "jdk,200,unusable_answer", "jdk,0,transport",
      "apache,401,refused", "apache,503,unavailable", "apache,200,unusable_answer",
      "apache,0,transport",
      "netty,401,refused", "netty,429,throttled", "netty,503,unavailable",
      "netty,200,unusable_answer", "netty,0,transport"})
  void aFailedTokenFetch_isCountedByItsCause(String type, int status, String cause) {
    if (status == 0) {
      mockServer.when(tokenCall()).error(error().withDropConnection(true));
    } else {
      mockServer.when(tokenCall()).respond(response().withStatusCode(status)
          .withHeader("Content-Type", "application/json")
          .withBody("{\"error\":\"invalid_client\"}"));
    }

    contextRunner.withPropertyValues(bearerClient("backend", type)).run(context -> {
      assertThat(catchThrowable(() -> fetchToken(context, "backend"))).isNotNull();

      var registry = context.getBean(MeterRegistry.class);
      assertThat(count(registry, FETCH_FAILURES, "client", "backend", "cause", cause))
          .isEqualTo(1.0);
      assertThat(total(registry, FETCH_FAILURES)).as("one cause per fetch").isEqualTo(1.0);
      assertThat(count(registry, "opentmf.client.token.fetch", "client", "backend", "outcome",
          "failed")).as("the released counter").isEqualTo(1.0);
    });
  }

  /** A reactive client needs resilience4j-reactor for this; its cause has a unit test. */
  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache"})
  void aTokenFetchRejectedByTheOpenBreaker_isCountedAsRejected(String type) {
    mockServer.when(tokenCall()).respond(response().withStatusCode(503));

    contextRunner.withPropertyValues(bearerClient("backend", type)).withPropertyValues(
        "opentmf.http-clients.backend.resilience.enabled=true",
        "opentmf.http-clients.backend.resilience.circuit-breaker.sliding-window-size=1",
        "opentmf.http-clients.backend.resilience.circuit-breaker.minimum-number-of-calls=1")
        .run(context -> {
          catchThrowable(() -> fetchToken(context, "backend"));
          catchThrowable(() -> fetchToken(context, "backend"));

          var registry = context.getBean(MeterRegistry.class);
          assertThat(count(registry, FETCH_FAILURES, "client", "backend", "cause",
              "unavailable")).isEqualTo(1.0);
          assertThat(count(registry, FETCH_FAILURES, "client", "backend", "cause",
              "rejected")).isEqualTo(1.0);
        });
  }

  // ---- token requests failed from a memory

  @ParameterizedTest
  @CsvSource({"jdk,failure,503,unavailable", "netty,failure,503,unavailable",
      "jdk,refusal,401,refused", "netty,refusal,401,refused"})
  void aTokenRequestFailedFromAMemory_isCountedWithoutAFetch(String type, String memory,
      int status, String cause) {
    mockServer.when(tokenCall()).respond(response().withStatusCode(status));

    contextRunner.withPropertyValues(bearerClient("backend", type)).withPropertyValues(
        "opentmf.http-clients.backend.bearer-auth." + memory + "-memory=PT5M").run(context -> {
          for (int i = 0; i < 4; i++) {
            assertThat(catchThrowable(() -> fetchToken(context, "backend"))).isNotNull();
          }

          var registry = context.getBean(MeterRegistry.class);
          assertThat(count(registry, SUPPRESSED, "client", "backend", "memory", memory))
              .isEqualTo(3.0);
          assertThat(registry.find(SUPPRESSED).counters())
              .as("a series only for the memory that is set").hasSize(1);
          assertThat(count(registry, FETCH_FAILURES, "client", "backend", "cause", cause))
              .as("the one real fetch").isEqualTo(1.0);
        });
  }

  // ---- refused tokens

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache", "netty"})
  void aTokenTheApiRefusesAsInvalid_isCounted(String type) {
    mockServer.when(tokenCall()).respond(token());
    mockServer.when(orders()).respond(response().withStatusCode(401)
        .withHeader("WWW-Authenticate", "Bearer error=\"invalid_token\""));

    contextRunner.withPropertyValues(bearerClient("backend", type)).run(context -> {
      var registry = context.getBean(MeterRegistry.class);
      assertThat(count(registry, REFUSED, "client", "backend")).isEqualTo(0.0);

      callWithToken(context, "backend", fetchToken(context, "backend"));
      assertThat(count(registry, REFUSED, "client", "backend")).isEqualTo(1.0);

      callWithToken(context, "backend", "a-token-of-somebody-else");
      assertThat(count(registry, REFUSED, "client", "backend"))
          .as("not a token of this client").isEqualTo(1.0);
    });
  }

  // ---- the wait for a pooled connection

  @Test
  void apache_everyLease_isTimed() {
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok"));

    contextRunner.withPropertyValues(client("backend", "apache")).run(context -> {
      var registry = context.getBean(MeterRegistry.class);
      assertThat(poolWait(registry, "failed").count()).isZero();

      callWithRetry(context, "backend", 0);
      callWithRetry(context, "backend", 0);

      assertThat(poolWait(registry, "ok").count()).isEqualTo(2);
      assertThat(poolWait(registry, "failed").count()).isZero();
    });
  }

  @Test
  void apache_aCallThatWaitsForTheOnlyConnection_isTimed_andOneThatGivesUpIsFailed() {
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok")
        .withDelay(TimeUnit.MILLISECONDS, 1500));

    contextRunner.withPropertyValues(client("backend", "apache")).withPropertyValues(
        "opentmf.http-clients.backend.max-connections=1",
        "opentmf.http-clients.backend.request-timeout=300ms").run(context -> {
          var registry = context.getBean(MeterRegistry.class);
          var holder = CompletableFuture.supplyAsync(() -> callWithRetry(context, "backend", 0));
          Awaitility.await().until(() -> registry.get("opentmf.client.pool.leased")
              .tag("client", "backend").gauge().value() == 1.0);

          assertThat(catchThrowable(() -> callWithRetry(context, "backend", 0)))
              .hasStackTraceContaining("ConnectionRequestTimeoutException");

          assertThat(poolWait(registry, "failed").count()).isEqualTo(1);
          assertThat(poolWait(registry, "failed").totalTime(TimeUnit.MILLISECONDS))
              .isGreaterThanOrEqualTo(290.0);
          assertThat(holder.join()).isEqualTo("ok");
          assertThat(poolWait(registry, "ok").count()).isEqualTo(1);
        });
  }

  @Test
  void apache_theWaitTimerHasItsOwnSwitch() {
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok"));

    contextRunner.withPropertyValues(client("backend", "apache"))
        .withPropertyValues(client("timed", "apache"))
        .withPropertyValues("opentmf.http-clients.backend.pool-wait-metrics-enabled=false")
        .run(context -> {
          assertThat(callWithRetry(context, "backend", 0)).isEqualTo("ok");

          var registry = context.getBean(MeterRegistry.class);
          assertThat(registry.find(POOL_WAIT).tag("client", "timed").timers()).hasSize(2);
          assertThat(registry.find(POOL_WAIT).tag("client", "backend").timers()).isEmpty();
          assertThat(registry.find("opentmf.client.pool.max").tag("client", "backend").gauge())
              .as("the pool gauges stay").isNotNull();
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "netty"})
  void aClientWithoutAnApachePool_hasNoWaitTimerOfTheLibrary(String type) {
    contextRunner.withPropertyValues(client("backend", type)).run(context -> {
      var registry = context.getBean(MeterRegistry.class);
      assertThat(registry.find(RETRIES).tag("client", "backend").counters()).isNotEmpty();
      assertThat(registry.find(POOL_WAIT).meters()).isEmpty();
    });
  }

  @Test
  void apache_idleConnectionsAreStillEvicted() {
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok"));

    contextRunner.withPropertyValues(client("backend", "apache")).withPropertyValues(
        "opentmf.http-clients.backend.connection-idle-timeout=1s").run(context -> {
          callWithRetry(context, "backend", 0);
          var registry = context.getBean(MeterRegistry.class);
          var available = registry.get("opentmf.client.pool.available")
              .tag("client", "backend").gauge();
          assertThat(poolWait(registry, "ok").count()).isEqualTo(1);
          assertThat(available.value()).isEqualTo(1.0);

          Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> available.value() == 0.0);
        });
  }

  // ---- certificates

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache", "netty"})
  void theFirstCertificateToExpire_isShownPerStore(String type) throws Exception {
    var certificates = TestCertificates.keyStore(Duration.ofDays(90), Duration.ofDays(30));
    certificates.setTrustStore(
        TestCertificates.trustStore(Duration.ofDays(10), Duration.ofDays(-2)));

    contextRunner.withPropertyValues(client("other", "jdk")).run(context -> {
      create(context, "secured", type, certificates);

      var registry = context.getBean(MeterRegistry.class);
      assertThat(certificateExpiry(registry, "secured", "key"))
          .isCloseTo(Duration.ofDays(30).toSeconds(), within(120.0));
      assertThat(certificateExpiry(registry, "secured", "trust"))
          .as("already expired: below zero")
          .isCloseTo(Duration.ofDays(-2).toSeconds(), within(120.0));
      assertThat(registry.find(CERTIFICATE_EXPIRY).tag("client", "other").meters()).isEmpty();
    });
  }

  @Test
  void aReplacedClient_showsItsNewCertificate_andOneWithoutShowsNone() throws Exception {
    var shortLived = TestCertificates.keyStore(Duration.ofDays(1));
    var renewed = TestCertificates.keyStore(Duration.ofDays(365));

    contextRunner.withPropertyValues(client("other", "jdk")).run(context -> {
      var registry = context.getBean(MeterRegistry.class);
      var clients = context.getBean(HttpClientRegistry.class);
      create(context, "secured", "jdk", shortLived);
      assertThat(certificateExpiry(registry, "secured", "key"))
          .isCloseTo(Duration.ofDays(1).toSeconds(), within(120.0));

      clients.replaceRestClient("secured", ClientType.JDK, properties(renewed));
      assertThat(certificateExpiry(registry, "secured", "key"))
          .isCloseTo(Duration.ofDays(365).toSeconds(), within(120.0));

      clients.replaceRestClient("secured", ClientType.JDK, properties(null));
      assertThat(registry.find(CERTIFICATE_EXPIRY).meters()).isEmpty();
    });
  }

  // ---- the series and their labels

  @Test
  void everySeriesIsThereAtZero_withLabelsFromAFixedList() throws Exception {
    var stores = TestCertificates.keyStore(Duration.ofDays(1));
    stores.setTrustStore(TestCertificates.trustStore(Duration.ofDays(1)));

    contextRunner.withPropertyValues(bearerClient("backend", "apache")).withPropertyValues(
        "opentmf.http-clients.backend.bearer-auth.failure-memory=PT1M",
        "opentmf.http-clients.backend.bearer-auth.refusal-memory=PT1M",
        "opentmf.http-clients.backend.certificates.key-store.base64-jks="
            + stores.getKeyStore().getBase64Jks(),
        "opentmf.http-clients.backend.certificates.key-store.password="
            + TestCertificates.STORE_PASSWORD,
        "opentmf.http-clients.backend.certificates.key-store.pk-password="
            + TestCertificates.KEY_PASSWORD,
        "opentmf.http-clients.backend.certificates.trust-store.base64-jks="
            + stores.getTrustStore().getBase64Jks(),
        "opentmf.http-clients.backend.certificates.trust-store.password="
            + TestCertificates.STORE_PASSWORD).run(context -> {
              var expected = new TreeSet<String>();
              for (var cause : List.of("throttled", "unavailable")) {
                expected.add(RETRIES + "{call=api, cause=" + cause + ", client=backend}");
              }
              for (var cause : List.of("throttled", "unavailable", "transport")) {
                expected.add(RETRIES + "{call=token, cause=" + cause + ", client=backend}");
              }
              CAUSES.forEach(cause -> expected.add(
                  FETCH_FAILURES + "{cause=" + cause + ", client=backend}"));
              expected.add(SUPPRESSED + "{client=backend, memory=failure}");
              expected.add(SUPPRESSED + "{client=backend, memory=refusal}");
              expected.add(REFUSED + "{client=backend}");
              expected.add(POOL_WAIT + "{client=backend, outcome=failed}");
              expected.add(POOL_WAIT + "{client=backend, outcome=ok}");
              expected.add(CERTIFICATE_EXPIRY + "{client=backend, store=key}");
              expected.add(CERTIFICATE_EXPIRY + "{client=backend, store=trust}");
              expected.addAll(releasedSeries("backend"));

              assertThat(series(context.getBean(MeterRegistry.class)))
                  .containsExactlyInAnyOrderElementsOf(expected);
            });
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "netty"})
  void aClientWithoutBearerAuth_hasOnlyItsApiRetries(String type) {
    contextRunner.withPropertyValues(client("backend", type)).run(context ->
        assertThat(series(context.getBean(MeterRegistry.class))).containsExactlyInAnyOrder(
            RETRIES + "{call=api, cause=throttled, client=backend}",
            RETRIES + "{call=api, cause=unavailable, client=backend}"));
  }

  @Test
  void evict_removesTheClientsNewMeters() throws Exception {
    var stores = TestCertificates.keyStore(Duration.ofDays(1));
    contextRunner.withPropertyValues(client("other", "jdk")).run(context -> {
      var registry = context.getBean(MeterRegistry.class);
      create(context, "sync", "apache", stores);
      create(context, "reactive", "netty", stores);
      assertThat(series(registry)).anyMatch(id -> id.contains("client=sync"))
          .anyMatch(id -> id.contains("client=reactive"));

      context.getBean(HttpClientRegistry.class).evict("sync");
      context.getBean(HttpClientRegistry.class).evict("reactive");

      assertThat(series(registry)).allMatch(id -> id.contains("client=other")).isNotEmpty();
    });
  }

  // ---- what stays as it was

  /** The meters of 3.0.1 for a bearer client on Apache, by name and labels. */
  private static Set<String> releasedSeries(String client) {
    var released = new TreeSet<String>();
    for (var outcome : List.of("ok", "retried", "failed")) {
      released.add("opentmf.client.token.fetch{client=" + client + ", outcome=" + outcome + "}");
    }
    for (var gauge : List.of("leased", "available", "pending", "max")) {
      released.add("opentmf.client.pool." + gauge + "{client=" + client + "}");
    }
    return released;
  }

  @Test
  void theReleasedMeters_keepTheirNamesLabelsAndTypes() {
    contextRunner.withPropertyValues(bearerClient("backend", "apache")).withPropertyValues(
        "opentmf.http-clients.backend.resilience.enabled=true",
        "opentmf.http-clients.backend.resilience.bulkhead.max-concurrent-calls=5")
        .run(context -> {
          var registry = context.getBean(MeterRegistry.class);
          assertThat(series(registry)).containsAll(releasedSeries("backend"));
          assertThat(registry.get("opentmf.client.token.fetch").counters()).hasSize(3);
          assertThat(registry.get("opentmf.client.pool.max").gauge().value()).isEqualTo(200.0);

          var resilience = new TreeMap<String, Set<String>>();
          registry.getMeters().stream().map(Meter::getId)
              .filter(id -> id.getName().startsWith("resilience4j."))
              .forEach(id -> resilience.computeIfAbsent(id.getName(), name -> new TreeSet<>())
                  .addAll(id.getTags().stream().map(Tag::getKey).toList()));
          assertThat(resilience).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
              Map.entry("resilience4j.bulkhead.available.concurrent.calls", Set.of("name")),
              Map.entry("resilience4j.bulkhead.max.allowed.concurrent.calls", Set.of("name")),
              Map.entry("resilience4j.circuitbreaker.buffered.calls", Set.of("kind", "name")),
              Map.entry("resilience4j.circuitbreaker.calls", Set.of("kind", "name")),
              Map.entry("resilience4j.circuitbreaker.failure.rate", Set.of("name")),
              Map.entry("resilience4j.circuitbreaker.not.permitted.calls",
                  Set.of("kind", "name")),
              Map.entry("resilience4j.circuitbreaker.slow.call.rate", Set.of("name")),
              Map.entry("resilience4j.circuitbreaker.slow.calls", Set.of("kind", "name")),
              Map.entry("resilience4j.circuitbreaker.state", Set.of("name", "state"))));
        });
  }

  @ParameterizedTest
  @ValueSource(strings = {"jdk", "apache", "netty"})
  void withoutARegistry_everythingWorksAndNothingIsCounted(String type) throws Exception {
    mockServer.when(tokenCall()).respond(token());
    mockServer.when(orders(), Times.once()).respond(response().withStatusCode(503));
    mockServer.when(orders()).respond(response().withStatusCode(200).withBody("ok"));
    var stores = TestCertificates.keyStore(Duration.ofDays(1));

    withoutRegistry.withPropertyValues(bearerClient("backend", type)).run(context -> {
      assertThat(context).hasNotFailed().doesNotHaveBean(MeterRegistry.class);
      assertThat(fetchToken(context, "backend")).isEqualTo("minted");
      assertThat(callWithRetry(context, "backend", 1)).isEqualTo("ok");
      create(context, "secured", type, stores);
      assertThat(context.getBean(HttpClientRegistry.class).evict("secured")).isTrue();
    });
  }

  // ---- a registry that fails

  /** A registry with a filter that throws: no meter of the library can be registered. */
  @Configuration(proxyBeanMethods = false)
  static class RefusingRegistryConfig {

    @Bean
    MeterRegistry meterRegistry() {
      var registry = new SimpleMeterRegistry();
      registry.config().meterFilter(MeterFilter.deny(id -> {
        if (id.getName().startsWith("opentmf.client.")) {
          throw new IllegalStateException("refused: " + id.getName());
        }
        return false;
      }));
      return registry;
    }
  }

  /** A registry whose counters and timers throw when they are used. */
  @Configuration(proxyBeanMethods = false)
  static class ThrowingMetersConfig {

    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry() {
        @Override
        protected Counter newCounter(Meter.Id id) {
          return new NoopCounter(id) {
            @Override
            public void increment(double amount) {
              throw new IllegalStateException("broken: " + id.getName());
            }
          };
        }

        @Override
        protected Timer newTimer(Meter.Id id, DistributionStatisticConfig config,
            PauseDetector pauseDetector) {
          var timer = mock(Timer.class);
          when(timer.getId()).thenReturn(id);
          doThrow(new IllegalStateException("broken: " + id.getName())).when(timer)
              .record(anyLong(), any(TimeUnit.class));
          return timer;
        }
      };
    }
  }

  static Stream<Arguments> failingRegistries() {
    return Stream.of("jdk", "apache", "netty").flatMap(type -> Stream.of(
        Arguments.of(type, RefusingRegistryConfig.class),
        Arguments.of(type, ThrowingMetersConfig.class)));
  }

  @ParameterizedTest
  @MethodSource("failingRegistries")
  void aFailingRegistry_changesNeitherTheClientNorACall(String type, Class<?> registryConfig)
      throws Exception {
    var stores = TestCertificates.keyStore(Duration.ofDays(1));
    mockServer.when(tokenCall(), Times.once()).error(error().withDropConnection(true));
    mockServer.when(tokenCall(), Times.once()).respond(token());
    mockServer.when(tokenCall()).respond(response().withStatusCode(503));
    mockServer.when(orders(), Times.once()).respond(response().withStatusCode(503));
    mockServer.when(orders(), Times.once()).respond(response().withStatusCode(200)
        .withBody("ok"));
    mockServer.when(orders()).respond(response().withStatusCode(401)
        .withHeader("WWW-Authenticate", "Bearer error=\"invalid_token\""));

    withoutRegistry.withUserConfiguration(registryConfig)
        .withPropertyValues(bearerClient("backend", type))
        .withPropertyValues("opentmf.http-clients.backend.bearer-auth.failure-memory=PT5M")
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(fetchToken(context, "backend")).isEqualTo("minted");
          assertThat(callWithRetry(context, "backend", 1)).isEqualTo("ok");
          callWithToken(context, "backend", "minted");
          for (int i = 0; i < 2; i++) {
            assertThat(catchThrowable(() -> fetchToken(context, "backend")))
                .isExactlyInstanceOf(BearerTokenException.class).hasMessageContaining("503");
          }
          create(context, "secured", type, stores);
          assertThat(context.getBean(HttpClientRegistry.class).evict("secured")).isTrue();
        });
  }

  // ---- helpers

  private static String[] client(String id, String type) {
    return new String[] {
        "opentmf.http-clients." + id + ".client-type=" + type,
        "opentmf.http-clients." + id + ".base-url=" + serverUrl,
        "opentmf.http-clients." + id + ".num-retries=0",
        "opentmf.http-clients." + id + ".retry-wait-duration=1ms"};
  }

  private static String[] bearerClient(String id, String type) {
    var properties = new ArrayList<>(List.of(client(id, type)));
    var bearer = "opentmf.http-clients." + id + ".bearer-auth.";
    properties.add(bearer + "token-url=" + serverUrl + "/token");
    properties.add(bearer + "client-id=client");
    properties.add(bearer + "client-secret=secret");
    properties.add(bearer + "form-data.grant_type=client_credentials");
    return properties.toArray(String[]::new);
  }

  private static ClientProperties properties(ClientProperties.Certificates certificates) {
    var properties = new ClientProperties();
    properties.setBaseUrl(serverUrl);
    properties.setCertificates(certificates);
    return properties;
  }

  private static void create(ApplicationContext context, String id, String type,
      ClientProperties.Certificates certificates) {
    var clients = context.getBean(HttpClientRegistry.class);
    if ("netty".equals(type)) {
      clients.getOrCreateReactive(id, properties(certificates));
    } else {
      clients.getOrCreateRestClient(id, "apache".equals(type) ? ClientType.APACHE : ClientType.JDK,
          properties(certificates));
    }
  }

  /** {@code GET /orders} on the client, retried by the library's own utility for its kind. */
  private static String callWithRetry(ApplicationContext context, String id, int retries) {
    if (context.containsBean(id + "WebClient")) {
      return context.getBean(id + "WebClient", WebClient.class).get().uri("/orders").retrieve()
          .bodyToMono(String.class).retryWhen(WebClientUtil.retry(retries, NO_WAIT)).block(LIMIT);
    }
    var restClient = context.getBean(id + "RestClient", RestClient.class);
    return SyncClientUtil.executeWithRetry(
        () -> restClient.get().uri("/orders").retrieve().body(String.class), retries, NO_WAIT);
  }

  private static void callWithToken(ApplicationContext context, String id, String token) {
    assertThat(catchThrowable(() -> {
      if (context.containsBean(id + "WebClient")) {
        context.getBean(id + "WebClient", WebClient.class).get().uri("/orders")
            .headers(headers -> headers.setBearerAuth(token)).retrieve()
            .bodyToMono(String.class).block(LIMIT);
      } else {
        context.getBean(id + "RestClient", RestClient.class).get().uri("/orders")
            .headers(headers -> headers.setBearerAuth(token)).retrieve().body(String.class);
      }
    })).isInstanceOf(OpenTmfClientResponseException.class);
  }

  private static String fetchToken(ApplicationContext context, String id) {
    var service = context.getBean(id + "TokenService");
    return service instanceof SyncTokenService sync
        ? sync.getToken()
        : ((TokenService) service).getToken().block(LIMIT);
  }

  private static double retries(MeterRegistry registry, String client, String call,
      String cause) {
    return count(registry, RETRIES, "client", client, "call", call, "cause", cause);
  }

  /** The counter's value; fails when the series does not exist. */
  private static double count(MeterRegistry registry, String name, String... tags) {
    var counter = registry.find(name).tags(tags).counter();
    assertThat(counter).as("%s%s", name, List.of(tags)).isNotNull();
    return counter.count();
  }

  private static double total(MeterRegistry registry, String name) {
    return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
  }

  private static Timer poolWait(MeterRegistry registry, String outcome) {
    var timer = registry.find(POOL_WAIT).tags("client", "backend", "outcome", outcome).timer();
    assertThat(timer).as("%s{outcome=%s}", POOL_WAIT, outcome).isNotNull();
    return timer;
  }

  private static double certificateExpiry(MeterRegistry registry, String client, String store) {
    var gauge = registry.find(CERTIFICATE_EXPIRY).tags("client", client, "store", store)
        .timeGauge();
    assertThat(gauge).as("%s{client=%s, store=%s}", CERTIFICATE_EXPIRY, client, store)
        .isNotNull();
    return gauge.value(TimeUnit.SECONDS);
  }

  /** Every series of the library, as {@code name{label=value, ...}} with sorted labels. */
  private static List<String> series(MeterRegistry registry) {
    return registry.getMeters().stream().map(Meter::getId)
        .filter(id -> id.getName().startsWith("opentmf.client."))
        .map(id -> id.getName() + id.getTags().stream()
            .map(tag -> tag.getKey() + "=" + tag.getValue()).sorted()
            .toList().toString().replace('[', '{').replace(']', '}'))
        .toList();
  }

  private static HttpRequest orders() {
    return request().withMethod("GET").withPath("/orders");
  }

  private static HttpRequest tokenCall() {
    return request().withMethod("POST").withPath("/token");
  }

  private static HttpResponse token() {
    return response().withHeader("Content-Type", "application/json").withBody(TOKEN_JSON);
  }
}
