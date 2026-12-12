package io.github.okeimind.shared;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

class RequestIdTest {

  @ParameterizedTest
  @ValueSource(strings = {"a", "A-b_c.9", "0190f3c2-7a1b-7c00-8000-000000000000"})
  void acceptsLettersDigitsDotDashAndUnderscore(String value) {
    assertThat(RequestId.isAcceptable(value)).isTrue();
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"a b", "a\nb", "a\rb", "a\tb", "a/b", "a:b", "é", "a\u0000"})
  void rejectsEmptyAndOtherCharacters(String value) {
    assertThat(RequestId.isAcceptable(value)).isFalse();
  }

  @Test
  void lengthLimitIsSixtyFour() {
    assertThat(RequestId.isAcceptable("x".repeat(64))).isTrue();
    assertThat(RequestId.isAcceptable("x".repeat(65))).isFalse();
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
