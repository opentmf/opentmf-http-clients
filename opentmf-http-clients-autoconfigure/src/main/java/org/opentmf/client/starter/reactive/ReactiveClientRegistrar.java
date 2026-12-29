package org.opentmf.client.starter.reactive;

import static org.opentmf.client.common.util.TokenUtil.TOKEN_SERVICE;
import static org.opentmf.client.common.util.TokenUtil.WEB_CLIENT;

import io.micrometer.observation.ObservationRegistry;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.opentmf.client.bearer.observe.TokenFetchListener;
import org.opentmf.client.bearer.reactive.BearerTokenClientImpl;
import org.opentmf.client.bearer.reactive.BearerTokenService;
import org.opentmf.client.bearer.reactive.BearerTokenServiceImpl;
import org.opentmf.client.bearer.reactive.BearerTokenServiceMockImpl;
import org.opentmf.client.bearer.util.TokenCacheUtil;
import org.opentmf.client.common.model.AuthType;
import org.opentmf.client.common.model.BearerAuthConfig;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.util.BearerAuthRequirements;
import org.opentmf.client.common.util.TokenCallProperties;
import org.opentmf.client.common.resilience.ResilienceRegistries;
import org.opentmf.client.reactive.resilience.ReactiveResilience;
import org.opentmf.client.reactive.service.api.TokenService;
import org.opentmf.client.reactive.service.impl.BasicTokenServiceImpl;
import org.opentmf.client.reactive.service.impl.NoOpTokenService;
import org.opentmf.client.reactive.util.RefusedTokenFilter;
import org.opentmf.client.reactive.util.WebClientConfigUtil;
import org.opentmf.client.starter.ClientMeters;
import org.opentmf.client.starter.TokenFetchMeters;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.Connection;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

@Configuration(proxyBeanMethods = false)
// Conditioned on the REACTIVE MODULE's presence (TokenService), not only on WebClient's: Spring
// AI's Ollama module and others put spring-webflux on the classpath of servlet-only services.
// With WebClient alone the registrar class was loaded for bean introspection and its imports
// from opentmf-http-clients-reactive failed with NoClassDefFoundError (reported 2026-09-06).
@ConditionalOnClass(name = {
    "org.springframework.web.reactive.function.client.WebClient",
    "org.opentmf.client.reactive.service.api.TokenService"})
@Slf4j
public class ReactiveClientRegistrar {

  private final ConfigurableListableBeanFactory factory;
  private final WebClient.@Nullable Builder webClientBuilder;
  private final ReactiveLogbookSupport logbookSupport;
  private final ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider;
  private final ObjectProvider<TokenFetchMeters> tokenFetchMetersProvider;
  private final ObjectProvider<ClientMeters> clientMetersProvider;

  /**
   * Takes the application's {@code WebClient.Builder} if it has one. An application whose clients
   * are all synchronous needs none; building a reactive client without one is refused.
   *
   * @since 3.0.1
   */
  @Autowired
  public ReactiveClientRegistrar(ConfigurableApplicationContext ctx,
      ObjectProvider<WebClient.Builder> webClientBuilderProvider,
      ObjectProvider<ReactiveLogbookSupport> logbookSupportProvider,
      ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider,
      ObjectProvider<ObservationRegistry> observationRegistryProvider,
      ObjectProvider<TokenFetchMeters> tokenFetchMetersProvider) {
    // Once: Boot's builder is a prototype bean, and every client comes off the same one
    this(ctx, webClientBuilderProvider.getIfAvailable(), logbookSupportProvider,
        resilienceRegistriesProvider, observationRegistryProvider, tokenFetchMetersProvider);
  }

  public ReactiveClientRegistrar(ConfigurableApplicationContext ctx,
      WebClient.@Nullable Builder webClientBuilder,
      ObjectProvider<ReactiveLogbookSupport> logbookSupportProvider,
      ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider,
      ObjectProvider<ObservationRegistry> observationRegistryProvider,
      ObjectProvider<TokenFetchMeters> tokenFetchMetersProvider) {
    this.factory = ctx.getBeanFactory();
    this.webClientBuilder = webClientBuilder;
    this.logbookSupport = logbookSupportProvider.getIfAvailable();
    this.resilienceRegistriesProvider = resilienceRegistriesProvider;
    this.tokenFetchMetersProvider = tokenFetchMetersProvider;
    this.clientMetersProvider = factory.getBeanProvider(ClientMeters.class);
    // Every library-built WebClient (static, dynamic, token) comes off this builder. Handing it
    // the application's ObservationRegistry makes outbound calls observable regardless of
    // whether the injected builder was Boot's observation-aware one or a bare WebClient.builder().
    // With Micrometer-tracing configured, its propagating handler then emits W3C trace context
    // (traceparent) on every outbound request; without a tracer the observation is a no-op.
    var observationRegistry = observationRegistryProvider.getIfAvailable();
    if (webClientBuilder != null && observationRegistry != null) {
      webClientBuilder.observationRegistry(observationRegistry);
    }
  }

  /**
   * Registers the client's {@code <id>WebClient} and {@code <id>TokenService} beans.
   *
   * <p>Derive a client from the {@code WebClient} once and keep it, not per call: each
   * {@code mutate()...build()} on Boot's {@code WebClient.Builder} builds the codecs anew. The
   * {@code WebClient} sends a body given as a publisher as it is produced, so a large upload goes
   * through it.</p>
   */
  public void registerBeans(String clientId, ClientProperties properties) {
    BearerAuthRequirements.requireTokenUrl(clientId, properties);
    if (properties.isLoggingEnabled() && logbookSupport == null) {
      log.warn("Client '{}' has logging-enabled: true, but no Logbook bean found. "
          + "Add org.zalando:logbook-netty to your classpath to enable HTTP logging.", clientId);
    }
    var webClient = createWebClient(clientId, clientId, properties,
        WebClientConfigUtil.buildConnectionProvider(clientId, properties));
    var tokenService = createTokenService(clientId, properties, null);
    bindRefusedTokens(webClient, tokenService);
    registerIfAbsent(clientId + WEB_CLIENT, webClient);
    registerIfAbsent(clientId + TOKEN_SERVICE, tokenService);
  }

  /**
   * Lets the client's {@code WebClient} report an API's refusal of a bearer token as invalid
   * ({@code 401} with {@code error="invalid_token"}) to its token service, which drops that token
   * from its cache; the refused call fails as before and is not retried. Does nothing unless the
   * client was built by {@link #createWebClient} for bearer authentication.
   *
   * @since 3.0.0
   */
  public void bindRefusedTokens(WebClient webClient, TokenService tokenService) {
    if (tokenService instanceof BearerTokenService bearer) {
      RefusedTokenFilter.bind(webClient, bearer::dropRefusedToken);
    }
  }

  /**
   * Builds a fully configured {@code WebClient} without registering any bean — the entry point
   * for lifecycle-managing callers such as the dynamic-client registry, which supply their own
   * {@link ConnectionProvider} so they can dispose it on eviction.
   *
   * <p>The {@code resilienceName} deliberately differs from {@code connectionName} for token
   * clients: the token WebClient gets its own connection pool ({@code <id>Token}) but shares the
   * OWNING client's resilience instances, so a broken token endpoint opens the same circuit. The
   * client's {@link ClientMeters} carry the {@code resilienceName} too.</p>
   */
  public WebClient createWebClient(String connectionName, String resilienceName,
      ClientProperties properties, ConnectionProvider connectionProvider) {
    var clientMeters = clientMetersProvider.getIfAvailable();
    var retryListener = clientMeters == null ? null : clientMeters.apiRetries(resilienceName);
    var webClient = build(connectionName, resilienceName, properties, connectionProvider,
        (builder, httpClient, clientProperties) -> WebClientConfigUtil.createWebClient(
            builder, httpClient, clientProperties, retryListener), false);
    if (clientMeters != null) {
      clientMeters.certificateExpiry(resilienceName, properties);
    }
    if (properties.getAuthType() != AuthType.BEARER || properties.getBearerAuth().isUseMock()) {
      return webClient;
    }
    // innermost: sees the answer as the API sent it; bound by bindRefusedTokens
    return webClient.mutate().filter(new RefusedTokenFilter()).build();
  }

  /**
   * As {@link #createWebClient}, for a client's token calls: the same decoration, without the
   * client's {@code fixed-headers}, which never reach the token endpoint, and on the token
   * request's own {@code request-timeout} / {@code response-timeout} where {@code bearer-auth}
   * sets them (the client's own otherwise).
   */
  public WebClient createTokenWebClient(String connectionName, String resilienceName,
      ClientProperties properties, ConnectionProvider connectionProvider) {
    return build(connectionName, resilienceName, TokenCallProperties.of(properties),
        connectionProvider, WebClientConfigUtil::createTokenWebClient, true);
  }

  private WebClient build(String connectionName, String resilienceName,
      ClientProperties properties, ConnectionProvider connectionProvider,
      WebClientAssembler assembler, boolean tokenCalls) {
    if (webClientBuilder == null) {
      throw new IllegalStateException("Client '" + connectionName + "' is reactive and needs a "
          + "WebClient.Builder bean, which the application does not have. "
          + "Add spring-boot-starter-webclient, declare a WebClient.Builder bean, "
          + "or change to client-type: jdk.");
    }
    try {
      Consumer<Connection> logbookHandler = logbookHandler(properties, tokenCalls);
      var httpClient = WebClientConfigUtil.httpClient(
          logbookHandler, properties, connectionProvider);
      var webClient = assembler.assemble(webClientBuilder, httpClient, properties);
      return ReactiveResilience.decorate(webClient, resilienceName, properties,
          resilienceRegistriesProvider.getIfAvailable());
    } catch (Exception e) {
      throw new IllegalArgumentException("Can't create WebClient for " + connectionName, e);
    }
  }

  /**
   * The Logbook handler of a client's connections, or {@code null} without logging. The token
   * calls' handler withholds the token endpoint's response body unless
   * {@code bearer-auth.log-response-body} is set.
   */
  private @Nullable Consumer<Connection> logbookHandler(ClientProperties properties,
      boolean tokenCalls) {
    if (!properties.isLoggingEnabled() || logbookSupport == null) {
      return null;
    }
    var bearer = properties.getBearerAuth();
    return tokenCalls && (bearer == null || !bearer.isLogResponseBody())
        ? logbookSupport::addTokenCallHandler
        : logbookSupport::addHandler;
  }

  @FunctionalInterface
  private interface WebClientAssembler {
    WebClient assemble(WebClient.Builder builder, HttpClient httpClient,
        ClientProperties properties);
  }

  /**
   * Builds the token service matching the client's auth configuration. For bearer auth,
   * {@code tokenWebClient} may be supplied by lifecycle-managing callers (so they own its
   * connection provider); when {@code null}, a token WebClient named {@code <clientId>Token} is
   * built internally, sharing the owning client's resilience instances.
   */
  public TokenService createTokenService(String clientId, ClientProperties properties,
      @Nullable WebClient tokenWebClient) {
    return switch (properties.getAuthType()) {
      case NONE -> new NoOpTokenService();
      case BASIC -> new BasicTokenServiceImpl(properties.getBasicAuth());
      case BEARER -> buildBearerTokenService(clientId, properties, tokenWebClient);
    };
  }

  private TokenService buildBearerTokenService(String clientId, ClientProperties properties,
      @Nullable WebClient suppliedTokenWebClient) {
    var bearerConfig = properties.getBearerAuth();
    if (bearerConfig.isUseMock()) {
      return new BearerTokenServiceMockImpl();
    }
    BearerAuthRequirements.requireTokenUrl(clientId, properties);
    var tokenWebClient = suppliedTokenWebClient != null
        ? suppliedTokenWebClient
        : createTokenWebClient(clientId + "Token", clientId, properties,
            WebClientConfigUtil.buildConnectionProvider(clientId + "Token", properties));
    var listener = tokenFetchListener(clientId, bearerConfig);
    var tokenClient = new BearerTokenClientImpl(properties, bearerConfig, tokenWebClient,
        listener);
    var cache = TokenCacheUtil.buildTokenCache();
    return new BearerTokenServiceImpl(bearerConfig, cache, tokenClient,
        properties.getMaxRetryAfter(), listener);
  }

  private TokenFetchListener tokenFetchListener(String clientId, BearerAuthConfig bearerConfig) {
    var fetchMeters = tokenFetchMetersProvider.getIfAvailable();
    var fetches = fetchMeters == null
        ? TokenFetchListener.noop() : fetchMeters.listenerFor(clientId);
    var clientMeters = clientMetersProvider.getIfAvailable();
    return clientMeters == null
        ? fetches : clientMeters.tokenFetches(clientId, bearerConfig, fetches);
  }

  private void registerIfAbsent(String beanName, Object bean) {
    if (!factory.containsBean(beanName)) {
      factory.registerSingleton(beanName, bean);
      log.debug("Exposed: {}", beanName);
    }
  }
}
