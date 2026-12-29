package org.opentmf.client.bearer.util;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Ticker;
import java.io.Serial;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.opentmf.client.bearer.exception.BearerTokenException;
import org.opentmf.client.bearer.exception.BearerTokenResponseException;
import org.opentmf.client.bearer.exception.BearerTokenTransportException;
import org.opentmf.client.bearer.model.TokenEntry;
import org.opentmf.client.bearer.observe.TokenFetchListener;
import org.opentmf.client.bearer.observe.TokenFetchListener.Memory;
import org.opentmf.client.common.model.ClientProperties;
import org.springframework.http.HttpStatus;

/**
 * The mints of one token service: at most one mint per token key at a time, an opt-in short
 * memory of a mint that failed retryably, and an opt-in short memory of a refused credential.
 *
 * <p><b>One mint per key.</b> A caller that finds no cached token while a mint of its key is in
 * flight does not mint again: it waits for that mint and shares its outcome, the token or the
 * failure. The mint runs on the thread of the caller that started it (sync), or subscribed with
 * that caller's Reactor context (reactive), so its call, its log lines and its trace belong to
 * that caller. A reactive caller that cancels stops waiting; the mint finishes and its token is
 * cached for the next caller. A failure is shared only by the callers waiting for that mint: once
 * it settles, the next caller mints again, unless the failure memory is on.</p>
 *
 * <p><b>The failure memory</b> ({@code bearer-auth.failure-memory}, off when unset). A mint that
 * failed retryably (a 5xx, 408 or 429 from the token endpoint, or a transport failure) is
 * remembered for that long, or for the endpoint's {@code Retry-After} when it asks for longer, up
 * to {@code max-retry-after}: until then every caller of the key fails at once with that failure,
 * without a call.</p>
 *
 * <p><b>The refusal memory</b> ({@code bearer-auth.refusal-memory}, off when unset). A mint that
 * the token endpoint refused (a 4xx other than 408 and 429: a wrong client secret, an unknown
 * client, a grant it does not allow) is remembered for that long, never longer: a
 * {@code Retry-After} does not lengthen it, so once the credential is fixed the next token comes
 * at most that late. Until then every caller of the key fails at once with the refusal, without a
 * call. An unusable answer is never remembered. Each memory is of one key: a key's failure is
 * never served to another key. {@link #forget()} drops every remembered failure and refusal.</p>
 *
 * <p>Every request that a memory failed is reported to the {@link TokenFetchListener}
 * ({@link TokenFetchListener#onTokenSuppressed}): it sends no call, so nothing else shows it.</p>
 *
 * <p>Every caller but the one that ran the mint gets its own copy of a token failure, of the same
 * type and with the same message, status, headers and cause, so no exception instance is shared
 * between callers.</p>
 */
@Slf4j
public final class TokenMints {

  /** The default {@code max-retry-after} of a client. */
  public static final Duration DEFAULT_MAX_RETRY_AFTER = new ClientProperties().getMaxRetryAfter();

  private final Cache<String, TokenEntry> cache;
  private final @Nullable Duration failureMemory;
  private final @Nullable Duration refusalMemory;
  private final Duration maxRetryAfter;
  private final Ticker ticker;
  private final TokenFetchListener listener;
  private final Map<String, CompletableFuture<TokenEntry>> inFlight = new ConcurrentHashMap<>();
  private final Map<String, Remembered> failures = new ConcurrentHashMap<>();

  /**
   * @param cache         the service's token cache: a mint's token is put there before the
   *                      callers waiting for it are released
   * @param failureMemory how long a retryable failure is remembered, or {@code null} for never
   * @param maxRetryAfter the longest {@code Retry-After} that lengthens the memory
   */
  public TokenMints(Cache<String, TokenEntry> cache, @Nullable Duration failureMemory,
      Duration maxRetryAfter) {
    this(cache, failureMemory, maxRetryAfter, Ticker.systemTicker());
  }

  /** As above, with the clock of the failure memory. */
  public TokenMints(Cache<String, TokenEntry> cache, @Nullable Duration failureMemory,
      Duration maxRetryAfter, Ticker ticker) {
    this(cache, failureMemory, null, maxRetryAfter, ticker);
  }

  /**
   * @param cache         the service's token cache: a mint's token is put there before the
   *                      callers waiting for it are released
   * @param failureMemory how long a retryable failure is remembered, or {@code null} for never
   * @param refusalMemory how long a refused credential is remembered, or {@code null} for never
   * @param maxRetryAfter the longest {@code Retry-After} that lengthens the failure memory
   * @param ticker        the clock of both memories
   */
  public TokenMints(Cache<String, TokenEntry> cache, @Nullable Duration failureMemory,
      @Nullable Duration refusalMemory, Duration maxRetryAfter, Ticker ticker) {
    this(cache, failureMemory, refusalMemory, maxRetryAfter, ticker, TokenFetchListener.noop());
  }

  /**
   * As above, with a listener told of every token request that a memory failed.
   *
   * @since 3.1.0
   */
  public TokenMints(Cache<String, TokenEntry> cache, @Nullable Duration failureMemory,
      @Nullable Duration refusalMemory, Duration maxRetryAfter, Ticker ticker,
      TokenFetchListener listener) {
    this.cache = cache;
    this.failureMemory = failureMemory;
    this.refusalMemory = refusalMemory;
    this.maxRetryAfter = maxRetryAfter;
    this.ticker = ticker;
    this.listener = TokenFetchListener.guarded(listener);
  }

  /**
   * The token of the key from the mint in flight, or from a new mint run on this thread; a
   * remembered failure without a call.
   */
  public TokenEntry get(String key, Supplier<TokenEntry> mint) {
    var mine = new CompletableFuture<TokenEntry>();
    var running = inFlight.putIfAbsent(key, mine);
    if (running != null) {
      return await(running);
    }
    try {
      var entry = settledMeanwhile(key);
      if (entry == null) {
        entry = mintAndCache(key, mint);
      }
      settle(key, mine, entry, null);
      return entry;
    } catch (Suppressed e) {
      settle(key, mine, null, e);
      throw asRuntime(delivered(e));
    } catch (RuntimeException e) {
      settle(key, mine, null, e);
      throw e;
    } finally {
      // an Error: the callers waiting for this mint fail instead of waiting for ever
      inFlight.remove(key, mine);
      mine.cancel(false);
    }
  }

  /**
   * The token of the key from the mint in flight, or from a new mint started on this thread by
   * {@code mint}; a remembered failure without a call. The future is this caller's own: its
   * failure is this caller's copy, and cancelling it cancels neither the mint nor another
   * caller's wait.
   */
  public CompletableFuture<TokenEntry> getAsync(String key,
      Supplier<CompletableFuture<TokenEntry>> mint) {
    var mine = new CompletableFuture<TokenEntry>();
    var running = inFlight.putIfAbsent(key, mine);
    if (running == null) {
      running = mine;
      start(key, mine, mint);
    }
    var callers = new CompletableFuture<TokenEntry>();
    running.whenComplete((entry, failure) -> {
      if (failure == null) {
        callers.complete(entry);
      } else {
        callers.completeExceptionally(delivered(unwrap(failure)));
      }
    });
    return callers;
  }

  /** Whether a mint of the key is in flight. */
  boolean isInFlight(String key) {
    return inFlight.containsKey(key);
  }

  /** Drops every remembered failure, so the next caller of each key mints. */
  public void forget() {
    failures.clear();
  }

  private void start(String key, CompletableFuture<TokenEntry> mine,
      Supplier<CompletableFuture<TokenEntry>> mint) {
    TokenEntry settled;
    try {
      settled = settledMeanwhile(key);
    } catch (RuntimeException remembered) {
      settle(key, mine, null, remembered);
      return;
    }
    if (settled != null) {
      settle(key, mine, settled, null);
      return;
    }
    CompletableFuture<TokenEntry> minting;
    try {
      minting = mint.get();
    } catch (RuntimeException e) {
      minting = CompletableFuture.failedFuture(e);
    }
    minting.whenComplete((entry, failure) -> {
      if (failure == null) {
        if (entry != null) {
          cache.put(key, entry);
        }
      } else {
        remember(key, unwrap(failure));
      }
      settle(key, mine, entry, failure == null ? null : unwrap(failure));
    });
  }

  private static Throwable unwrap(Throwable failure) {
    return failure instanceof CompletionException && failure.getCause() != null
        ? failure.getCause()
        : failure;
  }

  /**
   * Ends the claim of the key and answers its callers. The key is released first: completing the
   * claim runs the callers' callbacks, and a request that one of them makes, a retry without a
   * wait for example, comes after this mint. It finds the cached token or the remembered failure,
   * which are in place by now, or mints anew.
   */
  private void settle(String key, CompletableFuture<TokenEntry> mine, @Nullable TokenEntry entry,
      @Nullable Throwable failure) {
    inFlight.remove(key, mine);
    if (failure == null) {
      mine.complete(entry);
    } else {
      mine.completeExceptionally(failure);
    }
  }

  private TokenEntry mintAndCache(String key, Supplier<TokenEntry> mint) {
    TokenEntry entry;
    try {
      entry = mint.get();
    } catch (RuntimeException e) {
      remember(key, e);
      throw e;
    }
    cache.put(key, entry);
    return entry;
  }

  /**
   * What the claim of a key finds before it mints: a token cached meanwhile, or the key's
   * remembered failure, thrown as {@link Suppressed}; {@code null} when the claim must mint.
   */
  private @Nullable TokenEntry settledMeanwhile(String key) {
    var cached = cache.getIfPresent(key);
    if (cached != null) {
      return cached;
    }
    var remembered = remembered(key);
    if (remembered != null) {
      throw new Suppressed(remembered);
    }
    return null;
  }

  /**
   * The failure one caller gets: its own copy, and a report to the listener when it comes from a
   * memory. Every caller passes here once, the one that claimed the key and those that waited for
   * its claim alike.
   */
  private Throwable delivered(Throwable failure) {
    if (failure instanceof Suppressed suppressed) {
      listener.onTokenSuppressed(suppressed.remembered.memory());
      return forCaller(suppressed.remembered.failure());
    }
    return forCaller(failure);
  }

  private TokenEntry await(CompletableFuture<TokenEntry> running) {
    try {
      return running.get();
    } catch (ExecutionException e) {
      throw asRuntime(delivered(e.getCause()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for the bearer token mint in"
          + " flight", e);
    }
  }

  private static RuntimeException asRuntime(Throwable failure) {
    if (failure instanceof RuntimeException e) {
      return e;
    }
    if (failure instanceof Error e) {
      throw e;
    }
    return new IllegalStateException("Bearer token mint failed", failure);
  }

  /** The remembered failure of the key while it lasts, else {@code null}. */
  private @Nullable Remembered remembered(String key) {
    var remembered = failures.get(key);
    if (remembered == null) {
      return null;
    }
    if (ticker.read() - remembered.untilNanos() >= 0) {
      failures.remove(key, remembered);
      return null;
    }
    log.debug("Failing a bearer token request at once: the last mint failed less than {} ago"
        + " ({})", settingOf(remembered.memory()), remembered.failure().getMessage());
    return remembered;
  }

  private void remember(String key, Throwable failure) {
    if (!(failure instanceof RuntimeException runtime)) {
      return;
    }
    var failureFor = failureMemory;
    var refusalFor = refusalMemory;
    Duration lasts;
    Memory memory;
    if (failureFor != null && isRetryable(runtime)) {
      lasts = memoryFor(failureFor, runtime);
      memory = Memory.FAILURE;
    } else if (refusalFor != null && isRefusal(runtime)) {
      lasts = refusalFor;
      memory = Memory.REFUSAL;
    } else {
      return;
    }
    failures.put(key, new Remembered(runtime, ticker.read() + lasts.toNanos(), memory));
    log.warn("Bearer token mint failed ({}); every token request of this key fails at once for"
        + " {} ms ({})", runtime.getMessage(), lasts.toMillis(), settingOf(memory));
  }

  private static String settingOf(Memory memory) {
    return memory == Memory.FAILURE ? "bearer-auth.failure-memory" : "bearer-auth.refusal-memory";
  }

  /**
   * The configured memory, or the endpoint's {@code Retry-After} when it asks for longer, up to
   * max-retry-after.
   */
  Duration memoryFor(Duration configured, RuntimeException failure) {
    var retryAfter = failure instanceof BearerTokenException e ? e.getRetryAfter() : null;
    if (retryAfter == null) {
      return configured;
    }
    var asked = retryAfter.compareTo(maxRetryAfter) > 0 ? maxRetryAfter : retryAfter;
    return asked.compareTo(configured) > 0 ? asked : configured;
  }

  /** A 4xx from the token endpoint other than 408 and 429: the endpoint refused the credential. */
  static boolean isRefusal(Throwable failure) {
    if (failure instanceof BearerTokenException e) {
      var status = e.getStatusCode();
      return status.is4xxClientError()
          && status.value() != HttpStatus.REQUEST_TIMEOUT.value()
          && status.value() != HttpStatus.TOO_MANY_REQUESTS.value();
    }
    return false;
  }

  /** A transport failure, or a 5xx, 408 or 429 from the token endpoint. */
  static boolean isRetryable(Throwable failure) {
    if (failure instanceof BearerTokenTransportException) {
      return true;
    }
    if (failure instanceof BearerTokenException e) {
      var status = e.getStatusCode();
      return status.is5xxServerError()
          || status.value() == HttpStatus.REQUEST_TIMEOUT.value()
          || status.value() == HttpStatus.TOO_MANY_REQUESTS.value();
    }
    return false;
  }

  /**
   * A copy of a token failure for one caller, with its own stack trace; any other failure as it
   * is. A transport failure whose cause was withheld (a token URL with a user part, a query or a
   * fragment) cannot be rebuilt and is returned as it is.
   */
  static Throwable forCaller(Throwable failure) {
    if (failure instanceof BearerTokenTransportException e && e.getCause() != null) {
      return new BearerTokenTransportException(e.getTokenUrl(), e.getAttempts(), e.getCause());
    }
    if (failure instanceof BearerTokenException e && e.getTokenUrl() != null) {
      var copy = new BearerTokenException(e.getTokenUrl(), e.getStatusCode(), e.getOauthError());
      copy.setResponseDetails(e.getHeaders(), e.getRetryAfter());
      copy.attachRetryListener(e.attachedRetryListener());
      return copy;
    }
    if (failure instanceof BearerTokenResponseException e) {
      return new BearerTokenResponseException(e.getTokenUrl(), e.getStatusCode(),
          e.getTokenField(), e.getReason());
    }
    return failure;
  }

  private record Remembered(RuntimeException failure, long untilNanos, Memory memory) {
  }

  /**
   * How a claim ends that a memory failed; it never leaves this class. It lets every caller of the
   * claim be told apart from one that shares the failure of a real mint.
   */
  private static final class Suppressed extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient Remembered remembered;

    private Suppressed(Remembered remembered) {
      super(null, null, false, false);
      this.remembered = remembered;
    }
  }
}
