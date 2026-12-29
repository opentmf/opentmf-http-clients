package org.opentmf.client.starter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.apache.hc.client5.http.HttpRoute;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.io.ConnectionEndpoint;
import org.apache.hc.client5.http.io.LeaseRequest;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.pool.PoolStats;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.util.ClassUtils;

/**
 * The wrapper stands in for the pooling connection manager everywhere HttpClient looks at it, so
 * it must have every interface of the wrapped manager and pass every call on. Both are read from
 * the HttpClient on the classpath: a version that adds an interface or a method turns this red.
 */
class TimedConnectionManagerTest {

  private static final HttpRoute ROUTE = new HttpRoute(new HttpHost("localhost", 80));
  private static final Map<Type, Object> ARGUMENTS = Map.of(
      int.class, 7,
      String.class, "exchange-1",
      Object.class, "state",
      HttpRoute.class, ROUTE,
      Timeout.class, Timeout.ofSeconds(3),
      TimeValue.class, TimeValue.ofSeconds(4),
      CloseMode.class, CloseMode.IMMEDIATE,
      HttpContext.class, mock(HttpContext.class),
      ConnectionEndpoint.class, mock(ConnectionEndpoint.class));
  private static final Map<Class<?>, Object> ANSWERS = Map.of(
      int.class, 42,
      Set.class, Set.of(ROUTE),
      PoolStats.class, new PoolStats(1, 2, 3, 4),
      LeaseRequest.class, mock(LeaseRequest.class));

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final Timer leased = registry.timer("leased");
  private final Timer failed = registry.timer("failed");

  @Test
  void itHasEveryInterfaceOfTheWrappedManager() {
    assertThat(ClassUtils.getAllInterfacesForClassAsSet(PoolingHttpClientConnectionManager.class))
        .isNotEmpty()
        .allSatisfy(type -> assertThat(type).isAssignableFrom(TimedConnectionManager.class));
  }

  static Stream<Method> interfaceMethods() {
    return ClassUtils.getAllInterfacesForClassAsSet(PoolingHttpClientConnectionManager.class)
        .stream().flatMap(type -> Arrays.stream(type.getMethods()))
        .filter(method -> !Modifier.isStatic(method.getModifiers()))
        .distinct();
  }

  @ParameterizedTest
  @MethodSource("interfaceMethods")
  void itPassesEveryCallOn(Method method) throws Exception {
    var wrapped = mock(PoolingHttpClientConnectionManager.class,
        invocation -> ANSWERS.get(invocation.getMethod().getReturnType()));
    var arguments = Arrays.stream(method.getGenericParameterTypes()).map(type -> {
      // the type variable of ConnPoolControl<HttpRoute>
      var argument = type instanceof TypeVariable ? ROUTE : ARGUMENTS.get(type);
      assertThat(argument).as("a value for %s", type).isNotNull();
      return argument;
    }).toArray();

    var answer = method.invoke(new TimedConnectionManager(wrapped, leased, failed), arguments);

    assertThat(mockingDetails(wrapped).getInvocations()).singleElement().satisfies(call -> {
      assertThat(call.getMethod().getName()).isEqualTo(method.getName());
      assertThat(call.getArguments()).containsExactly(arguments);
    });
    if (method.getReturnType() != LeaseRequest.class) {
      assertThat(answer).isEqualTo(ANSWERS.get(method.getReturnType()));
    }
  }

  @Test
  void aLease_isTimedByItsOutcome_andItsFailureIsTheManagersOwn() throws Exception {
    var endpoint = mock(ConnectionEndpoint.class);
    var gaveUp = new TimeoutException("no connection");
    var request = mock(LeaseRequest.class);
    when(request.get(Timeout.ofSeconds(1))).thenReturn(endpoint).thenThrow(gaveUp);
    when(request.cancel()).thenReturn(true);
    var wrapped = mock(PoolingHttpClientConnectionManager.class);
    when(wrapped.lease("exchange-1", ROUTE, Timeout.ofSeconds(1), null)).thenReturn(request);
    var lease = new TimedConnectionManager(wrapped, leased, failed)
        .lease("exchange-1", ROUTE, Timeout.ofSeconds(1), null);

    var timeout = Timeout.ofSeconds(1);
    assertThat(lease.get(timeout)).isSameAs(endpoint);
    assertThat(leased.count()).isEqualTo(1);
    assertThat(failed.count()).isZero();

    assertThatThrownBy(() -> lease.get(timeout)).isSameAs(gaveUp);
    assertThat(leased.count()).isEqualTo(1);
    assertThat(failed.count()).isEqualTo(1);

    assertThat(lease.cancel()).isTrue();
  }

  @Test
  void aTimerThatThrows_changesNoLease() throws Exception {
    var broken = mock(Timer.class);
    doThrow(new IllegalStateException("broken timer")).when(broken)
        .record(anyLong(), any(TimeUnit.class));
    var endpoint = mock(ConnectionEndpoint.class);
    var gaveUp = new TimeoutException("no connection");
    var timeout = Timeout.ofSeconds(1);
    var request = mock(LeaseRequest.class);
    when(request.get(timeout)).thenReturn(endpoint).thenThrow(gaveUp);
    var wrapped = mock(PoolingHttpClientConnectionManager.class);
    when(wrapped.lease("exchange-1", ROUTE, timeout, null)).thenReturn(request);
    var lease = new TimedConnectionManager(wrapped, broken, broken)
        .lease("exchange-1", ROUTE, timeout, null);

    assertThat(lease.get(timeout)).isSameAs(endpoint);
    assertThatThrownBy(() -> lease.get(timeout)).isSameAs(gaveUp);
  }
}
