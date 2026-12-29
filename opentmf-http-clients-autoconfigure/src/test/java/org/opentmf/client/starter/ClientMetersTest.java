package org.opentmf.client.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.within;

import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.opentmf.client.bearer.observe.TokenFetchListener;
import org.opentmf.client.bearer.observe.TokenFetchListener.Memory;
import org.opentmf.client.common.exception.OpenTmfClientResponseException;
import org.opentmf.client.common.model.BearerAuthConfig;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.observe.FailureCause;
import org.springframework.http.HttpStatus;

class ClientMetersTest {

  private final MockClock clock = new MockClock();
  private final SimpleMeterRegistry registry =
      new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
  private final ClientMeters meters = new ClientMeters(registry);

  @Test
  void theCertificateGauge_followsTheClock() throws Exception {
    clock.add(Duration.between(Instant.ofEpochMilli(clock.wallTime()), Instant.now()));
    var properties = new ClientProperties();
    properties.setCertificates(TestCertificates.keyStore(Duration.ofDays(3)));
    meters.certificateExpiry("backend", properties);
    var gauge = registry.get(ClientMeters.CERTIFICATE_EXPIRY).timeGauge();

    assertThat(gauge.value(TimeUnit.SECONDS))
        .isCloseTo(Duration.ofDays(3).toSeconds(), within(120.0));

    clock.add(Duration.ofDays(4));
    assertThat(gauge.value(TimeUnit.SECONDS)).as("expired a day ago")
        .isCloseTo(Duration.ofDays(-1).toSeconds(), within(120.0));
  }

  @Test
  void aStoreThatCannotBeRead_showsNoGauge_andFailsNothing() throws Exception {
    var certificates = TestCertificates.keyStore(Duration.ofDays(3));
    certificates.getKeyStore().setPassword("wrong");
    var properties = new ClientProperties();
    properties.setCertificates(certificates);

    assertThatCode(() -> meters.certificateExpiry("backend", properties))
        .doesNotThrowAnyException();

    assertThat(registry.getMeters()).isEmpty();
  }

  @Test
  void anEmptyStore_showsNoGauge() throws Exception {
    var certificates = new ClientProperties.Certificates();
    certificates.setTrustStore(TestCertificates.trustStore());
    var properties = new ClientProperties();
    properties.setCertificates(certificates);

    meters.certificateExpiry("backend", properties);

    assertThat(registry.getMeters()).isEmpty();
  }

  /** A cause or a memory without a series of its own never adds one. */
  @Test
  void anEventWithoutASeries_isDropped() {
    var tokens = meters.tokenFetches("backend", new BearerAuthConfig(),
        TokenFetchListener.noop());
    var retries = meters.apiRetries("backend");
    int series = registry.getMeters().size();

    tokens.onTokenRetry(URI.create("http://idp/token"), FailureCause.OTHER);
    tokens.onTokenSuppressed(Memory.FAILURE);
    retries.onRetry(new OpenTmfClientResponseException(HttpStatus.BAD_REQUEST));

    assertThat(registry.getMeters()).hasSize(series);
    assertThat(registry.find(ClientMeters.RETRIES).counters())
        .allSatisfy(counter -> assertThat(counter.count()).isZero());
  }

  @Test
  void deregister_ofAnUnknownClient_changesNothing() {
    meters.apiRetries("backend");

    meters.deregister("other");

    assertThat(registry.getMeters()).hasSize(2);
  }

  @Test
  void aStoreThatCannotBeDecoded_showsNoGauge_andFailsNothing() throws Exception {
    var certificates = TestCertificates.keyStore(Duration.ofDays(3));
    certificates.getKeyStore().setBase64Jks("*** not base64 ***");
    var properties = new ClientProperties();
    properties.setCertificates(certificates);

    assertThatCode(() -> meters.certificateExpiry("backend", properties))
        .doesNotThrowAnyException();

    assertThat(registry.getMeters()).isEmpty();
  }

  /** One refused series costs that series only. */
  @Test
  void aSeriesTheRegistryRefuses_leavesTheOthersCounting() {
    registry.gauge(ClientMeters.RETRIES,
        Tags.of("client", "backend", "call", "api", "cause", "throttled"), 1);

    var retries = meters.apiRetries("backend");
    retries.onRetry(new OpenTmfClientResponseException(HttpStatus.TOO_MANY_REQUESTS));
    retries.onRetry(new OpenTmfClientResponseException(HttpStatus.SERVICE_UNAVAILABLE));

    assertThat(registry.get(ClientMeters.RETRIES).tag("cause", "unavailable").counter().count())
        .isEqualTo(1.0);
  }
}
