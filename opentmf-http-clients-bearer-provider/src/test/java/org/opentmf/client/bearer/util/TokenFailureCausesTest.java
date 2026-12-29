package org.opentmf.client.bearer.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.opentmf.client.bearer.exception.BearerTokenException;
import org.opentmf.client.bearer.exception.BearerTokenResponseException;
import org.opentmf.client.bearer.exception.BearerTokenResponseException.Reason;
import org.opentmf.client.bearer.exception.BearerTokenTransportException;
import org.opentmf.client.bearer.observe.RecordingTokenFetchListener;
import org.opentmf.client.bearer.reactive.BearerTokenClientImpl;
import org.opentmf.client.common.exception.OpenTmfClientResilienceException;
import org.opentmf.client.common.model.BearerAuthConfig;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.observe.FailureCause;
import org.springframework.http.HttpStatus;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class TokenFailureCausesTest {

  private static final URI TOKEN_URL = URI.create("http://idp/token");

  static Stream<Arguments> failures() {
    return Stream.of(
        Arguments.of(new BearerTokenResponseException(TOKEN_URL, HttpStatus.OK, "access_token",
            Reason.FIELD_MISSING), FailureCause.UNUSABLE_ANSWER),
        Arguments.of(new BearerTokenException(HttpStatus.UNAUTHORIZED), FailureCause.REFUSED),
        Arguments.of(new BearerTokenException(HttpStatus.TOO_MANY_REQUESTS),
            FailureCause.THROTTLED),
        Arguments.of(new BearerTokenException(HttpStatus.BAD_GATEWAY), FailureCause.UNAVAILABLE),
        Arguments.of(new OpenTmfClientResilienceException("backend", "circuit open", null),
            FailureCause.REJECTED),
        Arguments.of(new BearerTokenTransportException(TOKEN_URL, 2, new IOException("reset")),
            FailureCause.TRANSPORT),
        Arguments.of(new IllegalStateException(new IOException("reset")), FailureCause.TRANSPORT),
        Arguments.of(new TimeoutException("time limit"), FailureCause.TRANSPORT),
        Arguments.of(new IllegalStateException("anything"), FailureCause.OTHER));
  }

  @ParameterizedTest
  @MethodSource("failures")
  void of(Throwable failure, FailureCause cause) {
    assertThat(TokenFailureCauses.of(failure)).isEqualTo(cause);
  }

  @Test
  void theReactiveTokenClient_reportsARejectedFetch() {
    var events = new RecordingTokenFetchListener();
    var rejecting = WebClient.builder().filter((request, next) -> Mono.error(
        new OpenTmfClientResilienceException("backend", "circuit open", null))).build();
    var client = new BearerTokenClientImpl(new ClientProperties(), new BearerAuthConfig(),
        rejecting, events);

    StepVerifier.create(client.retrieveToken(TOKEN_URL, new LinkedMultiValueMap<>()))
        .verifyError(OpenTmfClientResilienceException.class);

    assertThat(events.failures()).containsExactly(FailureCause.REJECTED);
    assertThat(events.retries()).isEmpty();
  }
}
