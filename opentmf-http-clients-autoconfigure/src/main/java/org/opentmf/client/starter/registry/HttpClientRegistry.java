package org.opentmf.client.starter.registry;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.opentmf.client.common.model.AuthType;
import org.opentmf.client.common.model.ClientProperties;
import org.opentmf.client.common.model.ClientType;
import org.opentmf.client.common.resilience.ResilienceRegistries;
import org.opentmf.client.common.util.BearerAuthRequirements;
import org.opentmf.client.reactive.service.api.TokenService;
import org.opentmf.client.reactive.util.WebClientConfigUtil;
import org.opentmf.client.rest.service.api.SyncTokenService;
import org.opentmf.client.starter.ApachePoolMeters;
import org.opentmf.client.starter.ClientMeters;
import org.opentmf.client.starter.reactive.ReactiveClientRegistrar;
import org.opentmf.client.starter.rest.RestClientRegistrar;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * Registry-style lifecycle API for clients built programmatically at runtime (e.g. from catalog
 * rows), complementing the create-once Spring beans of the static
 * {@code opentmf.http-clients.*} path. Supports hot-swap ({@link #replaceRestClient},
 * {@link #replaceReactive}) and removal ({@link #evict}); a retired client is closed only after a
 * grace period, so requests already in flight on it can finish.
 *
 * <p>Close semantics per client type: Apache — graceful close of the pooled connection manager
 * (via the request factory's {@code DisposableBean}); JDK — guarded {@code AutoCloseable} close,
 * effective on Java 21+ runtimes and a GC-reclaimed no-op on 17; Netty — graceful
 * {@code ConnectionProvider.disposeLater()} of the client's (and its token client's) pools.</p>
 *
 * <p>Replacing or evicting a name also resets its resilience4j instances, so a re-created client
 * starts with fresh state built from its current properties.</p>
 */
@Slf4j
public class HttpClientRegistry implements DisposableBean {

  /**
   * A dynamically managed synchronous client and the token service matching its auth
   * configuration.
   *
   * @since 3.0.0
   */
  public record ManagedRestClient(RestClient restClient, SyncTokenService tokenService) {}

  /**
   * A dynamically managed reactive client and the token service matching its auth configuration.
   */
  public record ManagedReactiveClient(WebClient webClient, TokenService tokenService) {}

  private record Entry(ClientType type, Object managed, Runnable closer) {}

  private record RetiringClient(String name, Runnable closer) {}

  private final @Nullable RestClientRegistrar restRegistrar;
  private final @Nullable ReactiveClientRegistrar reactiveRegistrar;
  private final ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider;
  private final ObjectProvider<ApachePoolMeters> poolMetersProvider;
  private final @Nullable ObjectProvider<ClientMeters> clientMetersProvider;
  private final Duration closeGracePeriod;
  private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
  private final Set<RetiringClient> retiring = ConcurrentHashMap.newKeySet();
  private final ScheduledExecutorService closeScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
    var thread = new Thread(runnable, "opentmf-client-close");
    thread.setDaemon(true);
    return thread;
  });

  /** Without the {@link ClientMeters}: evicting a client leaves those registered. */
  public HttpClientRegistry(@Nullable RestClientRegistrar restRegistrar,
      @Nullable ReactiveClientRegistrar reactiveRegistrar,
      ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider,
      ObjectProvider<ApachePoolMeters> poolMetersProvider,
      Duration closeGracePeriod) {
    this(restRegistrar, reactiveRegistrar, resilienceRegistriesProvider, poolMetersProvider, null,
        closeGracePeriod);
  }

  /**
   * @since 3.1.0
   */
  public HttpClientRegistry(@Nullable RestClientRegistrar restRegistrar,
      @Nullable ReactiveClientRegistrar reactiveRegistrar,
      ObjectProvider<ResilienceRegistries> resilienceRegistriesProvider,
      ObjectProvider<ApachePoolMeters> poolMetersProvider,
      @Nullable ObjectProvider<ClientMeters> clientMetersProvider,
      Duration closeGracePeriod) {
    this.restRegistrar = restRegistrar;
    this.reactiveRegistrar = reactiveRegistrar;
    this.resilienceRegistriesProvider = resilienceRegistriesProvider;
    this.poolMetersProvider = poolMetersProvider;
    this.clientMetersProvider = clientMetersProvider;
    this.closeGracePeriod = closeGracePeriod;
  }

  /**
   * Returns the client registered under {@code name}, creating it when absent. The existing
   * client is returned as-is even if {@code properties} differ — use {@link #replaceRestClient}
   * to apply changed properties.
   *
   * @since 3.0.0
   */
  public ManagedRestClient getOrCreateRestClient(String name, ClientType type,
      ClientProperties properties) {
    return getOrCreateSync(name, type, properties);
  }

  /**
   * Builds a new client from the given properties, swaps it in under {@code name}, and closes
   * the previous client (if any) after the grace period. Its resilience instances are reset
   * first, so the new client runs with resilience state built from the new properties.
   *
   * @since 3.0.0
   */
  public ManagedRestClient replaceRestClient(String name, ClientType type,
      ClientProperties properties) {
    return replaceSync(name, type, properties);
  }

  private ManagedRestClient getOrCreateSync(String name, ClientType type,
      ClientProperties properties) {
    requireSync(name, type);
    var entry = entries.computeIfAbsent(name, n -> buildSyncEntry(n, type, properties));
    return syncClient(name, entry);
  }

  private ManagedRestClient replaceSync(String name, ClientType type, ClientProperties properties) {
    requireSync(name, type);
    resetResilience(name);
    var entry = buildSyncEntry(name, type, properties);
    var previous = entries.put(name, entry);
    scheduleClose(name, previous);
    return syncClient(name, entry);
  }

  /**
   * Reactive counterpart of {@link #getOrCreateRestClient(String, ClientType, ClientProperties)}.
   */
  public ManagedReactiveClient getOrCreateReactive(String name, ClientProperties properties) {
    requireReactive(name);
    var entry = entries.computeIfAbsent(name, n -> buildReactiveEntry(n, properties));
    return reactiveClient(name, entry);
  }

  /**
   * Reactive counterpart of {@link #replaceRestClient(String, ClientType, ClientProperties)}.
   */
  public ManagedReactiveClient replaceReactive(String name, ClientProperties properties) {
    requireReactive(name);
    resetResilience(name);
    var entry = buildReactiveEntry(name, properties);
    var previous = entries.put(name, entry);
    scheduleClose(name, previous);
    return reactiveClient(name, entry);
  }

  /**
   * Removes the client registered under {@code name}: its pool meters and its
   * {@link ClientMeters} disappear immediately, its resilience instances are reset, and the
   * client itself closes after the grace period.
   *
   * @return true when a client was registered under the name
   */
  public boolean evict(String name) {
    var entry = entries.remove(name);
    if (entry == null) {
      return false;
    }
    var poolMeters = poolMetersProvider.getIfAvailable();
    if (poolMeters != null) {
      poolMeters.deregister(name);
    }
    var clientMeters = clientMetersProvider == null ? null : clientMetersProvider.getIfAvailable();
    if (clientMeters != null) {
      clientMeters.deregister(name);
    }
    resetResilience(name);
    scheduleClose(name, entry);
    return true;
  }

  /**
   * Names of all currently registered clients.
   */
  public Set<String> names() {
    return Set.copyOf(entries.keySet());
  }

  @Override
  public void destroy() {
    // Application shutdown: close retiring clients still inside their grace period (the
    // scheduler's own queued tasks refuse to run after shutdown, hence the explicit set)
    // plus every live client, immediately.
    closeScheduler.shutdownNow();
    List.copyOf(retiring).forEach(this::closeRetiring);
    entries.forEach((name, entry) -> runCloser(name, entry.closer()));
    entries.clear();
  }

  private Entry buildSyncEntry(String name, ClientType type, ClientProperties properties) {
    BearerAuthRequirements.requireTokenUrl(name, properties);
    var pipeline = restRegistrar.createPipeline(name, type, properties);
    var tokenService = restRegistrar.createTokenService(name, pipeline);
    var requestFactory = pipeline.requestFactory();
    Runnable closer = () -> closeRequestFactory(name, requestFactory);
    return new Entry(type, new ManagedRestClient(pipeline.restClient(), tokenService), closer);
  }

  private Entry buildReactiveEntry(String name, ClientProperties properties) {
    BearerAuthRequirements.requireTokenUrl(name, properties);
    var connectionProvider = WebClientConfigUtil.buildConnectionProvider(name, properties);
    var webClient = reactiveRegistrar.createWebClient(name, name, properties, connectionProvider);
    ConnectionProvider tokenConnectionProvider = null;
    WebClient tokenWebClient = null;
    if (properties.getAuthType() == AuthType.BEARER && !properties.getBearerAuth().isUseMock()) {
      tokenConnectionProvider =
          WebClientConfigUtil.buildConnectionProvider(name + "Token", properties);
      tokenWebClient = reactiveRegistrar.createTokenWebClient(
          name + "Token", name, properties, tokenConnectionProvider);
    }
    var tokenService = reactiveRegistrar.createTokenService(name, properties, tokenWebClient);
    reactiveRegistrar.bindRefusedTokens(webClient, tokenService);
    var managed = new ManagedReactiveClient(webClient, tokenService);
    // The closer MUST NOT be a lambda declared in this class: a lambda capturing
    // ConnectionProvider compiles to a synthetic method of THIS class whose descriptor
    // references reactor-netty — and reactor-netty is optional, so getDeclaredMethods()
    // (Spring bean introspection) would NoClassDefFoundError on every non-reactive
    // classpath. ReactiveEntryCloser keeps the lambda in its own, lazily-loaded class file.
    return new Entry(ClientType.NETTY, managed,
        ReactiveEntryCloser.of(connectionProvider, tokenConnectionProvider));
  }

  private ManagedRestClient syncClient(String name, Entry entry) {
    if (entry.managed() instanceof ManagedRestClient managed) {
      return managed;
    }
    throw new IllegalStateException("Client '" + name + "' is registered as " + entry.type()
        + " — use the reactive registry methods for it.");
  }

  private ManagedReactiveClient reactiveClient(String name, Entry entry) {
    if (entry.managed() instanceof ManagedReactiveClient managed) {
      return managed;
    }
    throw new IllegalStateException("Client '" + name + "' is registered as " + entry.type()
        + " — use the synchronous registry methods for it.");
  }

  private void requireSync(String name, ClientType type) {
    if (type.isReactive()) {
      throw new IllegalArgumentException("Client '" + name + "': use getOrCreateReactive/"
          + "replaceReactive for client-type " + type + ".");
    }
    if (restRegistrar == null) {
      throw new IllegalStateException("Client '" + name + "' requires the synchronous client "
          + "support. Add opentmf-http-clients-starter-rest to your classpath.");
    }
  }

  private void requireReactive(String name) {
    if (reactiveRegistrar == null) {
      throw new IllegalStateException("Client '" + name + "' requires the reactive client "
          + "support. Add opentmf-http-clients-starter-reactive to your classpath.");
    }
  }

  private void resetResilience(String name) {
    var registries = resilienceRegistriesProvider.getIfAvailable();
    if (registries != null) {
      registries.remove(name);
    }
  }

  private void scheduleClose(String name, @Nullable Entry entry) {
    if (entry == null) {
      return;
    }
    if (closeGracePeriod.isZero() || closeGracePeriod.isNegative()) {
      runCloser(name, entry.closer());
      return;
    }
    var retiringClient = new RetiringClient(name, entry.closer());
    retiring.add(retiringClient);
    closeScheduler.schedule(() -> closeRetiring(retiringClient),
        closeGracePeriod.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void closeRetiring(RetiringClient retiringClient) {
    if (retiring.remove(retiringClient)) {
      runCloser(retiringClient.name(), retiringClient.closer());
    }
  }

  private void runCloser(String name, Runnable closer) {
    try {
      closer.run();
      log.debug("Closed retired client '{}'", name);
    } catch (Exception e) {
      log.warn("Error closing retired client '{}'", name, e);
    }
  }

  private void closeRequestFactory(String name, ClientHttpRequestFactory requestFactory) {
    if (requestFactory instanceof DisposableBean disposable) {
      try {
        disposable.destroy();
      } catch (Exception e) {
        log.warn("Error closing HTTP client of '{}'", name, e);
      }
    }
  }
}
