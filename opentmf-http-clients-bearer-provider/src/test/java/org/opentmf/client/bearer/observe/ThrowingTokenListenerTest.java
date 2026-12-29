package org.opentmf.client.bearer.observe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.benmanes.caffeine.cache.Cache;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.opentmf.client.bearer.exception.BearerTokenException;
import org.opentmf.client.bearer.model.TokenEntry;
import org.opentmf.client.bearer.reactive.BearerTokenClientImpl;
import org.opentmf.client.bearer.reactive.BearerTokenServiceImpl;
import org.opentmf.client.bearer.sync.SyncBearerTokenServiceImpl;
import org.opentmf.client.bearer.sync.SyncTokenClientImpl;
import org.opentmf.client.bearer.util.TokenCacheUtil;
import org.opentmf.client.bearer.util.TokenMints;
import org.opentmf.client.common.model.BearerAuthConfig;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.observe.FailureCause;
import org.opentmf.client.reactive.util.WebClientConfigUtil;
import org.opentmf.client.rest.util.OpenTmfRestClientStatusHandler;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * A listener that throws in every method changes nothing for the callers of the token services:
 * they get the token or the token call's own failure, as without a listener.
 */
class ThrowingTokenListenerTest {

  private static final String TOKEN_JSON = "{\"access_token\":\"minted\",\"expires_in\":300}";

  private static final Duration LIMIT = Duration.ofSeconds(10);

  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger events = new AtomicInteger();
  private final TokenFetchListener throwing = new TokenFetchListener() {
    @Override
    public void onTokenFetch(URI tokenUrl, Outcome outcome) {
      fail();
    }

    @Override
    public void onTokenFetchFailed(URI tokenUrl, FailureCause cause) {
      fail();
    }

    @Override
    public void onTokenRetry(URI tokenUrl, FailureCause cause) {
      fail();
    }

    @Override
    public void onTokenSuppressed(Memory memory) {
      fail();
    }

    @Override
    public void onTokenRefused() {
      fail();
    }

    private void fail() {
      events.incrementAndGet();
      throw new IllegalStateException("broken listener");
    }
  };

  @Test
  void sync_theTokenIsServed_afterATransportAndAStatusRetry() {
    // transport failure, its retry answers 503, the status retry succeeds
    var service = syncService(properties(1), 0, 503, 200);

    assertThat(service.getToken()).isEqualTo("minted");
    assertThat(calls).hasValue(3);
    assertThat(events).as("two retries, one fetch").hasValue(3);

    assertThatCode(() -> service.dropRefusedToken("minted")).doesNotThrowAnyException();
    assertThat(events).hasValue(4);
  }

  @Test
  void reactive_theTokenIsServed_afterATransportAndAStatusRetry() {
    var service = reactiveService(properties(1), 0, 503, 200);

    assertThat(service.getToken().block(LIMIT)).isEqualTo("minted");
    assertThat(calls).hasValue(3);
    assertThat(events).as("two retries, one fetch").hasValue(3);

    assertThatCode(() -> service.dropRefusedToken("minted")).doesNotThrowAnyException();
    assertThat(events).hasValue(4);
  }

  @Test
  void sync_aFailedFetch_andOneFailedFromTheMemory_keepTheirOwnFailure() {
    var service = syncService(properties(0), 503, 200);

    for (int i = 0; i < 2; i++) {
      assertThatThrownBy(service::getToken).isExactlyInstanceOf(BearerTokenException.class)
          .hasMessageContaining("503").hasNoSuppressedExceptions();
    }
    assertThat(calls).as("the second one came from the memory").hasValue(1);
    assertThat(events).as("fetch, its cause, one suppressed").hasValue(3);
  }

  @Test
  void reactive_aFailedFetch_andOneFailedFromTheMemory_keepTheirOwnFailure() {
    var service = reactiveService(properties(0), 503, 200);

    for (int i = 0; i < 2; i++) {
      var token = service.getToken();
      assertThatThrownBy(() -> token.block(LIMIT))
          .isExactlyInstanceOf(BearerTokenException.class).hasMessageContaining("503");
    }
    assertThat(calls).as("the second one came from the memory").hasValue(1);
    assertThat(events).as("fetch, its cause, one suppressed").hasValue(3);
  }

  private SyncBearerTokenServiceImpl syncService(ClientProperties properties, int... statuses) {
    var restClient = RestClient.builder()
        .defaultStatusHandler(HttpStatusCode::isError,
            OpenTmfRestClientStatusHandler.errorHandler())
        .requestInterceptor((request, body, execution) -> {
          int status = statuses[calls.getAndIncrement()];
          if (status == 0) {
            throw new IOException("connection reset");
          }
          var answer = new MockClientHttpResponse(
              TOKEN_JSON.getBytes(StandardCharsets.UTF_8), HttpStatus.valueOf(status));
          answer.getHeaders().setContentType(MediaType.APPLICATION_JSON);
          return answer;
        }).build();
    var config = properties.getBearerAuth();
    return new SyncBearerTokenServiceImpl(config, cache(),
        new SyncTokenClientImpl(restClient, properties, config, throwing),
        TokenMints.DEFAULT_MAX_RETRY_AFTER, throwing);
  }

  private BearerTokenServiceImpl reactiveService(ClientProperties properties, int... statuses) {
    var webClient = WebClient.builder()
        .filter(WebClientConfigUtil.errorWrappingFilter())
        .exchangeFunction(request -> {
          int status = statuses[calls.getAndIncrement()];
          return status == 0
              ? Mono.error(new IOException("connection reset"))
              : Mono.just(ClientResponse.create(HttpStatus.valueOf(status))
                  .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                  .body(TOKEN_JSON).build());
        }).build();
    var config = properties.getBearerAuth();
    return new BearerTokenServiceImpl(config, cache(),
        new BearerTokenClientImpl(properties, config, webClient, throwing),
        TokenMints.DEFAULT_MAX_RETRY_AFTER, throwing);
  }

  private static Cache<String, TokenEntry> cache() {
    return TokenCacheUtil.buildTokenCache();
  }

  private static ClientProperties properties(int numRetries) {
    var config = new BearerAuthConfig();
    config.setTokenUrl(URI.create("http://idp/token"));
    config.setClientId("client");
    config.setClientSecret("secret");
    config.setFormData(Map.of("grant_type", "client_credentials"));
    config.setFailureMemory(Duration.ofMinutes(5));
    var properties = new ClientProperties();
    properties.setNumRetries(numRetries);
    properties.setRetryWaitDuration(Duration.ofMillis(1));
    properties.setBearerAuth(config);
    return properties;
  }
}
