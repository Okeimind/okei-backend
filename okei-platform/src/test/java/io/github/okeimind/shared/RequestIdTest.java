package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.ops.logging.LogTestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

class RequestIdTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "0190f3c2-7a1b-7c00-8000-000000000000",
        "123e4567-e89b-42d3-a456-426614174000",
        "123E4567-E89B-12D3-A456-426614174000"
      })
  void acceptsUuidsOfAnyVersionAndCase(String value) {
    assertThat(RequestId.isAcceptable(value)).isTrue();
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(
      strings = {
        "a",
        "A-b_c.9",
        "client-id_1.A",
        "a b",
        "a\nb",
        "é",
        "a\u0000",
        "123e4567e89b42d3a456426614174000",
        "{123e4567-e89b-42d3-a456-426614174000}",
        "123e4567-e89b-42d3-a456-426614174000\n",
        "123e4567-e89b-42d3-a456-42661417400g",
        " 123e4567-e89b-42d3-a456-426614174000"
      })
  void rejectsAnythingThatIsNotAUuid(String value) {
    assertThat(RequestId.isAcceptable(value)).isFalse();
  }

  @Test
  void rejectsTokenSecretAndOneTimeCodeShapes() {
    assertThat(RequestId.isAcceptable(LogTestData.linkToken())).isFalse();
    assertThat(RequestId.isAcceptable(LogTestData.credentialSecret())).isFalse();
    assertThat(RequestId.isAcceptable(LogTestData.otp())).isFalse();
    assertThat(RequestId.isAcceptable(LogTestData.phone().substring(1))).isFalse();
  }

  @Test
  void readsTheIdOnlyFromTheRequestAttribute() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader(RequestId.HEADER, "from-header");
    assertThat(RequestId.of(request)).isEmpty();

    request.setAttribute(RequestId.ATTRIBUTE, "from-filter");
    assertThat(RequestId.of(request)).contains("from-filter");
  }
}
