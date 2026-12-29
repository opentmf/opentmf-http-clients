package org.opentmf.client.common.observe;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatusCode;

class FailureCauseTest {

  @ParameterizedTest
  @CsvSource({"400,REFUSED", "401,REFUSED", "403,REFUSED", "404,REFUSED", "499,REFUSED",
      "429,THROTTLED", "408,UNAVAILABLE", "500,UNAVAILABLE", "501,UNAVAILABLE",
      "503,UNAVAILABLE", "509,UNAVAILABLE", "200,OTHER", "302,OTHER", "999,OTHER"})
  void ofStatus(int status, FailureCause cause) {
    assertThat(FailureCause.ofStatus(HttpStatusCode.valueOf(status))).isEqualTo(cause);
  }

  @Test
  void ofStatus_withoutAStatus_isOther() {
    assertThat(FailureCause.ofStatus(null)).isEqualTo(FailureCause.OTHER);
  }
}
