package org.opentmf.client.bearer.sync;

import static org.opentmf.client.bearer.util.BearerTokenUtil.SCOPE;
import static org.springframework.util.StringUtils.hasText;

import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.opentmf.client.bearer.exception.BearerTokenException;
import org.opentmf.client.bearer.exception.BearerTokenTransportException;
import org.opentmf.client.bearer.observe.TokenFetchListener;
import org.opentmf.client.bearer.observe.TokenFetchListener.Outcome;
import org.opentmf.client.bearer.util.BearerTokenUtil;
import org.opentmf.client.bearer.util.TokenFailureCauses;
import org.opentmf.client.bearer.util.TokenStatusFailures;
import org.opentmf.client.bearer.util.TransportFailures;
import org.opentmf.client.common.exception.OpenTmfClientResponseException;
import org.opentmf.client.common.model.BearerAuthConfig;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.observe.FailureCause;
import org.opentmf.client.common.util.TokenCallProperties;
import org.opentmf.client.common.util.TokenUrls;
import org.opentmf.client.rest.util.SyncClientUtil;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.node.ObjectNode;

/**
 * Mints a bearer token over the client's {@link RestClient}. A mint is idempotent, so a
 * transport-level failure (see {@link TransportFailures}) is retried exactly once, immediately;
 * a second transport failure surfaces as {@link BearerTokenTransportException}. Retryable
 * statuses from the token endpoint are additionally retried per the client's
 * {@code num-retries} (or {@code bearer-auth.num-retries} when set) / {@code retry-wait-duration}
 * / {@code max-retry-after} — the same contract
 * as the reactive twin — and each of those attempts owns its own single transport retry. Every
 * error status from the token endpoint, a 404 included, surfaces as a
 * {@link BearerTokenException}: the status and headers kept, the body withheld. Every settled
 * mint is reported to the
 * {@link TokenFetchListener} and, on success, logged at INFO with the issuer URL. A success
 * answer without a usable token fails with {@code BearerTokenResponseException} and is not
 * retried.
 */
@Slf4j
public class SyncTokenClientImpl {

  private static final int MAX_TRANSPORT_ATTEMPTS = 2;

  private final RestClient restClient;
  private final BearerAuthConfig config;
  private final TokenFetchListener listener;
  private final int numRetries;
  private final Duration retryWaitDuration;
  private final Duration maxRetryAfter;

  /** Without client properties: the transport retry only, no status retry. */
  public SyncTokenClientImpl(RestClient restClient, BearerAuthConfig config) {
    this(restClient, config, TokenFetchListener.noop());
  }

  /** Without client properties: the transport retry only, no status retry. */
  public SyncTokenClientImpl(RestClient restClient, BearerAuthConfig config,
      TokenFetchListener listener) {
    this(restClient, config, listener, 0, Duration.ZERO, SyncClientUtil.DEFAULT_MAX_RETRY_AFTER);
  }

  /**
   * Retryable statuses are retried per the client's retry settings, with
   * {@code bearer-auth.num-retries} in place of the client's {@code num-retries} when set.
   */
  public SyncTokenClientImpl(RestClient restClient, ClientProperties properties,
      BearerAuthConfig config, TokenFetchListener listener) {
    this(restClient, config, listener, TokenCallProperties.of(properties).getNumRetries(),
        properties.getRetryWaitDuration(), properties.getMaxRetryAfter());
  }

  private SyncTokenClientImpl(RestClient restClient, BearerAuthConfig config,
      TokenFetchListener listener, int numRetries, Duration retryWaitDuration,
      Duration maxRetryAfter) {
    this.restClient = restClient;
    this.config = config;
    this.listener = TokenFetchListener.guarded(listener);
    this.numRetries = numRetries;
    this.retryWaitDuration = retryWaitDuration;
    this.maxRetryAfter = maxRetryAfter;
  }

  public ObjectNode getToken(URI tokenUrl, MultiValueMap<String, String> formData) {
    var scope = formData.get(SCOPE);
    var shownUrl = TokenUrls.shown(tokenUrl);
    log.debug("Will retrieve a new bearer token (sync) from url: {}, scope: {}, username: {}",
        shownUrl, scope, formData.get(config.getUsernameField()));
    long start = System.nanoTime();
    var attempts = new AtomicInteger();

    try {
      var token = SyncClientUtil.executeWithRetry(
          () -> exchangeWithTransportRetry(tokenUrl, formData, attempts), numRetries,
          retryWaitDuration, BearerTokenUtil.TOKEN_RETRY_JITTER, maxRetryAfter);
      log.info("Bearer token minted from {} (scope: {}, attempt {}, {} ms)", shownUrl, scope,
          attempts.get(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
      listener.onTokenFetch(shownUrl, attempts.get() == 1 ? Outcome.OK : Outcome.RETRIED);
      return token;
    } catch (RuntimeException e) {
      listener.onTokenFetch(shownUrl, Outcome.FAILED);
      listener.onTokenFetchFailed(shownUrl, TokenFailureCauses.of(e));
      throw e;
    }
  }

  private ObjectNode exchangeWithTransportRetry(URI tokenUrl,
      MultiValueMap<String, String> formData, AtomicInteger attempts) {
    for (int attempt = 1; ; attempt++) {
      attempts.incrementAndGet();
      try {
        return exchange(tokenUrl, formData);
      } catch (RuntimeException e) {
        if (!TransportFailures.isTransportFailure(e)) {
          throw e;
        }
        if (attempt >= MAX_TRANSPORT_ATTEMPTS) {
          throw new BearerTokenTransportException(tokenUrl, attempt, e);
        }
        log.warn("Bearer token fetch from {} failed at the transport level ({}); retrying once",
            TokenUrls.shown(tokenUrl),
            TokenUrls.scrubbed(TransportFailures.describeChain(e), tokenUrl));
        listener.onTokenRetry(TokenUrls.shown(tokenUrl), FailureCause.TRANSPORT);
      }
    }
  }

  private ObjectNode exchange(URI tokenUrl, MultiValueMap<String, String> formData) {
    // bearer-auth.headers first, so the protocol's own Content-Type and Basic auth win
    var requestSpec = restClient.post()
        .uri(tokenUrl)
        .headers(h -> h.setAll(config.getHeaders()))
        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
        .body(formData);

    if (hasText(config.getClientId()) && hasText(config.getClientSecret())) {
      requestSpec.headers(h -> h.setBasicAuth(config.getClientId(), config.getClientSecret()));
    }

    // read as text, so the status is kept and an unusable answer fails by name, not by parser
    ResponseEntity<String> answer;
    try {
      answer = requestSpec.retrieve().toEntity(String.class);
    } catch (OpenTmfClientResponseException e) {
      // an error status: the token call's own failure, its body withheld
      throw TokenStatusFailures.toTokenFailure(tokenUrl, e, listener);
    }
    return BearerTokenUtil.readTokenResponse(tokenUrl, answer.getStatusCode(), answer.getBody(),
        config.getTokenField());
  }
}
