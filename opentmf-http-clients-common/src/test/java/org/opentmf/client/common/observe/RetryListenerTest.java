package org.opentmf.client.common.observe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.opentmf.client.common.exception.OpenTmfClientNotFoundException;
import org.opentmf.client.common.exception.OpenTmfClientResponseException;
import org.opentmf.client.common.util.HttpClientUtil;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The listener a failure carries: it is told of the retry, it follows the failure into a
 * consumer's own type, and it shows nowhere else.
 */
class RetryListenerTest {

  private static final String LISTENER_TEXT = "the-listener-of-this-client";

  private final List<OpenTmfClientResponseException> retried = new ArrayList<>();

  /** Not serialisable: writing it would fail. And easy to find in a text it must not be in. */
  private final RetryListener listener = new RetryListener() {
    @Override
    public void onRetry(OpenTmfClientResponseException failure) {
      retried.add(failure);
    }

    @Override
    public String toString() {
      return LISTENER_TEXT;
    }
  };

  @Test
  void reportRetry_tellsTheListenerOfTheFailure() {
    var failure = failure();

    HttpClientUtil.reportRetry(failure);

    assertThat(retried).containsExactly(failure);
  }

  @Test
  void reportRetry_ofAFailureWithoutAListener_doesNothing() {
    var bare = new OpenTmfClientResponseException(HttpStatus.SERVICE_UNAVAILABLE);
    var foreign = new IllegalStateException("not of this library");

    assertThatCode(() -> {
      HttpClientUtil.reportRetry(bare);
      HttpClientUtil.reportRetry(foreign);
    }).doesNotThrowAnyException();
    assertThat(bare.attachedRetryListener()).isNull();
  }

  @ParameterizedTest
  @ValueSource(classes = {OpenTmfClientNotFoundException.class, MessageOnlyException.class})
  void remap_keepsTheListener(Class<? extends OpenTmfClientResponseException> type) {
    var remapped = HttpClientUtil.remap(failure(), type);

    HttpClientUtil.reportRetry(remapped);

    assertThat(retried).containsExactly(remapped);
  }

  @Test
  void aSerialisedFailure_leavesTheListenerBehind_andItsRetryIsReportedToNobody()
      throws Exception {
    var failure = failure();
    var bytes = new ByteArrayOutputStream();
    try (var out = new ObjectOutputStream(bytes)) {
      out.writeObject(failure);
    }

    OpenTmfClientResponseException read;
    try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
      read = (OpenTmfClientResponseException) in.readObject();
    }

    assertThat(read).hasMessage(failure.getMessage());
    assertThat(read.getStatusCode()).isEqualTo(failure.getStatusCode());
    HttpClientUtil.reportRetry(read);
    assertThat(retried).isEmpty();
    assertThatCode(() -> read.attachRetryListener(listener)).doesNotThrowAnyException();
    assertThat(read.attachedRetryListener()).isNull();
  }

  @Test
  void theListener_isNotInTheMessage_norToString_norAJsonView() {
    var failure = failure();
    var bare = new OpenTmfClientResponseException(HttpStatus.SERVICE_UNAVAILABLE, "busy");

    assertThat(failure).hasMessage(bare.getMessage()).hasToString(bare.toString());
    var json = JsonMapper.builder().build().valueToTree(failure);
    assertThat(json.toString()).doesNotContain(LISTENER_TEXT);
    assertThat(json.propertyNames()).contains("statusCode")
        .noneMatch(name -> name.toLowerCase(Locale.ROOT).contains("listener"));
  }

  private OpenTmfClientResponseException failure() {
    var failure = new OpenTmfClientResponseException(HttpStatus.SERVICE_UNAVAILABLE, "busy");
    failure.attachRetryListener(listener);
    return failure;
  }

  public static class MessageOnlyException extends OpenTmfClientResponseException {
    public MessageOnlyException(HttpStatusCode statusCode, String message) {
      super(statusCode, message);
    }
  }
}
