package org.opentmf.client.starter;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.zalando.logbook.autoconfigure.LogbookAutoConfiguration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * A client's {@code WebClient} sends a body given as a publisher as it is produced, without
 * holding it whole first: the client for a large upload. (The library's {@code RestClient} holds a
 * request body whole, since Spring passes it through the client's interceptors as one byte
 * array.)
 *
 * <p>The source holds back the rest of the body until the peer has received its first bytes. A
 * client that collected the body before sending would never send it, and the call would time
 * out; no heap is measured. With and without Logbook on the client.</p>
 */
class StreamedUploadIT {

  private static final int CHUNK_BYTES = 64 * 1024;
  private static final int CHUNKS_BEFORE_THE_GATE = 16;
  private static final int CHUNKS_AFTER_THE_GATE = 16;
  private static final long BODY_BYTES =
      (long) CHUNK_BYTES * (CHUNKS_BEFORE_THE_GATE + CHUNKS_AFTER_THE_GATE);

  @Configuration(proxyBeanMethods = false)
  static class ReactiveInfraConfig {

    @Bean
    WebClient.Builder webClientBuilder() {
      return WebClient.builder();
    }
  }

  private static DisposableServer peer;
  private static volatile CompletableFuture<Void> peerHasFirstBytes = new CompletableFuture<>();

  /** Answers with the number of body bytes it received, once the body has ended. */
  @BeforeAll
  static void start() {
    peer = HttpServer.create().port(0)
        .route(routes -> routes.post("/backend/upload", (request, response) ->
            response.sendString(request.receive()
                .doOnNext(bytes -> peerHasFirstBytes.complete(null))
                .map(ByteBuf::readableBytes)
                .reduce(0L, Long::sum)
                .map(String::valueOf))))
        .bindNow();
  }

  @AfterAll
  static void stop() {
    peer.disposeNow();
  }

  private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
      .withConfiguration(AutoConfigurations.of(LogbookAutoConfiguration.class,
          OpentmfHttpClientsAutoConfiguration.class))
      .withUserConfiguration(ReactiveInfraConfig.class);

  @ParameterizedTest(name = "logging-enabled: {0}")
  @ValueSource(booleans = {false, true})
  void aStreamedUploadReachesThePeerBeforeItsSourceHasEnded(boolean loggingEnabled) {
    peerHasFirstBytes = new CompletableFuture<>();
    var prefix = "opentmf.http-clients.backend.";
    contextRunner.withPropertyValues("opentmf.client-type=netty",
        prefix + "base-url=http://localhost:" + peer.port() + "/backend",
        prefix + "num-retries=0",
        prefix + "logging-enabled=" + loggingEnabled).run(context -> {
          assertThat(context).hasNotFailed();
          var webClient = (WebClient) context.getBean("backendWebClient");
          Flux<DataBuffer> body = Flux.concat(chunks(CHUNKS_BEFORE_THE_GATE),
              Mono.fromFuture(peerHasFirstBytes).thenMany(chunks(CHUNKS_AFTER_THE_GATE)));

          var received = webClient.post().uri("/upload")
              .contentType(MediaType.APPLICATION_OCTET_STREAM)
              .body(BodyInserters.fromDataBuffers(body))
              .retrieve()
              .bodyToMono(String.class)
              .block(Duration.ofSeconds(20));

          assertThat(received).as("body bytes the peer received").isEqualTo(
              String.valueOf(BODY_BYTES));
        });
  }

  private static Flux<DataBuffer> chunks(int count) {
    return Flux.range(0, count)
        .map(i -> DefaultDataBufferFactory.sharedInstance.wrap(new byte[CHUNK_BYTES]));
  }
}
