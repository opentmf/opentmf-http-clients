package org.opentmf.client.starter.rest;

import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.classic.HttpClient;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.DefaultProxyRoutePlanner;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.resilience.ResilienceRegistries;
import org.opentmf.client.rest.service.api.OutboundInterceptorContribution;
import org.opentmf.client.starter.ApachePoolMeters;
import org.opentmf.client.starter.ClientMeters;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

@Configuration(proxyBeanMethods = false)
// The superclass implements a type of opentmf-http-clients-rest, so without that module Spring
// cannot even read this configuration. Conditioned on the module, as RestClientRegistrar is.
@ConditionalOnClass(name = {
    "org.apache.hc.client5.http.impl.classic.CloseableHttpClient",
    "org.opentmf.client.rest.service.api.SyncTokenService"})
@Slf4j
public class ApacheRestClientFactory extends AbstractRestClientFactory {

  private final ApachePoolMeters poolMeters;

  /**
   * With the meters of the clients it builds.
   *
   * @since 3.1.0
   */
  @Autowired
  public ApacheRestClientFactory(ObjectProvider<RestLogbookSupport> logbookSupportProvider,
      ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider,
      ObjectProvider<ApachePoolMeters> poolMetersProvider,
      ObjectProvider<ObservationRegistry> observationRegistryProvider,
      ObjectProvider<OutboundInterceptorContribution> contributionsProvider,
      ObjectProvider<ClientMeters> clientMetersProvider) {
    super(logbookSupportProvider, resilienceRegistriesProvider, observationRegistryProvider,
        contributionsProvider, clientMetersProvider.getIfAvailable());
    this.poolMeters = poolMetersProvider.getIfAvailable();
  }

  /** With the pool's meters only. */
  public ApacheRestClientFactory(ObjectProvider<RestLogbookSupport> logbookSupportProvider,
      ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider,
      ObjectProvider<ApachePoolMeters> poolMetersProvider,
      ObjectProvider<ObservationRegistry> observationRegistryProvider,
      ObjectProvider<OutboundInterceptorContribution> contributionsProvider) {
    super(logbookSupportProvider, resilienceRegistriesProvider, observationRegistryProvider,
        contributionsProvider, null);
    this.poolMeters = poolMetersProvider.getIfAvailable();
  }

  @Override
  SyncClientPipeline pipeline(String clientId, ClientProperties properties) {
    log.debug("Creating Apache HttpClient 5 RestClient for client: {}", clientId);
    try {
      var sslContext = buildSslContext(properties);

      var tlsStrategy = ClientTlsStrategyBuilder.create()
          .setSslContext(sslContext)
          .buildClassic();

      var socketConfig = SocketConfig.custom()
          .setSoTimeout(Timeout.ofMilliseconds(properties.getResponseTimeout().toMillis()))
          .build();

      var connectionConfig = ConnectionConfig.custom()
          .setTimeToLive(TimeValue.ofMilliseconds(
              properties.getConnectionIdleTimeout().toMillis()))
          .build();

      var connManager = PoolingHttpClientConnectionManagerBuilder.create()
          .setTlsSocketStrategy(tlsStrategy)
          .setMaxConnTotal(properties.getMaxConnections())
          .setMaxConnPerRoute(properties.getEffectiveMaxConnectionsPerRoute())
          .setDefaultSocketConfig(socketConfig)
          .setDefaultConnectionConfig(connectionConfig)
          .build();

      var requestConfig = RequestConfig.custom()
          .setConnectionRequestTimeout(Timeout.ofMilliseconds(
              properties.getRequestTimeout().toMillis()))
          .setResponseTimeout(Timeout.ofMilliseconds(
              properties.getResponseTimeout().toMillis()))
          .setRedirectsEnabled(properties.isFollowRedirects())
          .build();

      HttpClientBuilder httpClientBuilder = HttpClients.custom()
          .setConnectionManager(metered(clientId, connManager, properties))
          .setDefaultRequestConfig(requestConfig)
          // Retry policy lives in one place for all three backends: SyncClientUtil.executeWithRetry
          // / WebClientUtil.retry, opted into at the call site. Apache's default strategy would
          // otherwise add an invisible second retry (429/503, honouring Retry-After) on top of
          // whatever the caller configured, multiplying total attempts and making the same
          // num-retries behave differently here than on the JDK and Netty backends.
          .disableAutomaticRetries()
          .evictIdleConnections(TimeValue.ofMilliseconds(
              properties.getConnectionIdleTimeout().toMillis()));

      if (!properties.isCompressionEnabled()) {
        httpClientBuilder.disableContentCompression();
      }

      if (properties.getProxyConfig() != null) {
        var proxyConfig = properties.getProxyConfig();
        var proxy = new HttpHost(proxyConfig.getProxyHost(), proxyConfig.getProxyPort());
        httpClientBuilder.setRoutePlanner(new DefaultProxyRoutePlanner(proxy));
      }

      var httpClient = httpClientBuilder.build();

      var interceptors = new ArrayList<ClientHttpRequestInterceptor>();
      addContributedInterceptors(interceptors);
      addResilienceInterceptor(interceptors, clientId, properties);
      addFixedHeadersInterceptor(interceptors, properties);
      addLogbookInterceptor(interceptors, properties);
      var pipeline = pipelineOf(clientId, requestFactory(httpClient, properties), interceptors,
          properties);
      showCertificateExpiry(clientId, properties);
      return pipeline;
    } catch (Exception e) {
      throw new IllegalArgumentException(
          "Failed to create Apache RestClient for " + clientId, e);
    }
  }

  /**
   * Registers the pool's meters and returns the manager to build the client on: the pool itself
   * without a {@code MeterRegistry} or with {@code pool-wait-metrics-enabled: false}, else the
   * pool with its leases timed. When the registry refuses the meters, the client is built without
   * them.
   */
  private HttpClientConnectionManager metered(String clientId,
      PoolingHttpClientConnectionManager connManager, ClientProperties properties) {
    if (poolMeters == null) {
      return connManager;
    }
    try {
      poolMeters.register(clientId, connManager);
      return properties.isPoolWaitMetricsEnabled()
          ? poolMeters.timed(clientId, connManager)
          : connManager;
    } catch (RuntimeException e) {
      log.warn("Client '{}' is built without its pool meters", clientId, e);
      return connManager;
    }
  }

  /**
   * The request factory over the given client: bounded by {@code exchange-timeout} when it is
   * set, Spring's own otherwise, exactly as before.
   */
  static HttpComponentsClientHttpRequestFactory requestFactory(HttpClient httpClient,
      ClientProperties properties) {
    var exchangeTimeout = properties.getExchangeTimeout();
    return exchangeTimeout == null
        ? new HttpComponentsClientHttpRequestFactory(httpClient)
        : new ExchangeTimeoutRequestFactory(httpClient, exchangeTimeout);
  }
}
