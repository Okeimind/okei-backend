package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.github.okeimind.shared.outbound.RefusedUrlException.Reason;
import java.net.URI;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Leitura estrita da URL de saída, sem rede. */
class OutboundUrlTest {

  private static final int MAX_LENGTH = 2048;
  private static final OutboundRules DEPLOYED =
      new OutboundRules(Set.of(443), MAX_LENGTH, false, false);
  private static final OutboundRules LOCAL =
      new OutboundRules(Set.of(443), MAX_LENGTH, true, false);
  private static final OutboundRules LOCAL_WITH_LOOPBACK =
      new OutboundRules(Set.of(443), MAX_LENGTH, true, true);

  private static void assertRefused(String url, OutboundRules rules, Reason reason) {
    assertThatExceptionOfType(RefusedUrlException.class)
        .as(url)
        .isThrownBy(() -> OutboundUrl.read(url, rules))
        .satisfies(e -> assertThat(e.reason()).as(url).isEqualTo(reason))
        .withMessage("outbound URL refused: " + reason.value())
        .withNoCause();
  }

  @Test
  void httpsUrlWithADomainNameIsAccepted() {
    OutboundUrl url = OutboundUrl.read("https://hooks.example.com/okei?x=1", DEPLOYED);
    assertThat(url.toUri()).isEqualTo(URI.create("https://hooks.example.com/okei?x=1"));
    assertThat(url.host()).isEqualTo("hooks.example.com");
    assertThat(url.port()).isEqualTo(443);
    assertThat(url.https()).isTrue();
    assertThat(url).hasToString("OutboundUrl[hidden]");
  }

  @ParameterizedTest
  @CsvSource({
    "HTTPS://Hooks.Example.COM/A, https://hooks.example.com/A",
    "https://hooks.example.com./a, https://hooks.example.com/a",
    "https://hooks.example.com:443/a, https://hooks.example.com/a",
    "https://hooks.example.com, https://hooks.example.com",
    "https://hooks.example.com?a=b, https://hooks.example.com?a=b",
    "https://hooks.example.com/a?u=https://x@y/, https://hooks.example.com/a?u=https://x@y/",
    "https://café.example.com/a, https://xn--caf-dma.example.com/a",
    "https://1a.example.com/, https://1a.example.com/",
    "https://127.0.0.1.example.com/, https://127.0.0.1.example.com/"
  })
  void hostIsNormalized(String text, String expected) {
    assertThat(OutboundUrl.read(text, DEPLOYED).toUri()).isEqualTo(URI.create(expected));
  }

  /** O host é um IP, em qualquer forma, interno ou público. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "127.0.0.1",
        "93.184.216.34",
        "169.254.169.254",
        "127.0.0.1.",
        "2130706433",
        "0x7f000001",
        "0X7F000001",
        "0x7f.0.0.1",
        "0x7f.0x0.0x0.0x1",
        "127.0.0.0x1",
        "0177.0.0.1",
        "017700000001",
        "127.1",
        "127.0.1",
        "0",
        "127.000.000.001",
        "0127.0.0.1",
        "010.0.0.1",
        "1.2.3.4.5",
        "999.999.999.999",
        "[::1]",
        "[::]",
        "[::ffff:127.0.0.1]",
        "[::ffff:7f00:1]",
        "[0:0:0:0:0:0:0:1]",
        "[fe80::1%25eth0]",
        "[2606:2800:220:1:248:1893:25c8:1946]",
        "[v1.fe80::a+en1]",
        "１２７.0.0.1",
        "127。0。0。1",
        "①②⑦.0.0.1"
      })
  void ipLiteralInAnyFormIsRefused(String host) {
    assertRefused("https://" + host + "/a", DEPLOYED, Reason.IP_LITERAL);
    assertRefused("https://" + host + "/a", LOCAL, Reason.IP_LITERAL);
  }

  /** O {@code InetAddress} aceita estas formas; o leitor que o consultasse as deixaria passar. */
  @ParameterizedTest
  @ValueSource(strings = {"2130706433", "127.1", "127.0.1"})
  void formsTheJdkReadsAsAnAddressAreRefusedByTheReader(String host) throws Exception {
    assertThat(java.net.InetAddress.getByName(host).isLoopbackAddress()).isTrue();
    assertRefused("https://" + host + "/", DEPLOYED, Reason.IP_LITERAL);
  }

  @ParameterizedTest
  @CsvSource({
    "http://hooks.example.com/, SCHEME",
    "http://127.0.0.1/, SCHEME",
    "ftp://hooks.example.com/, SCHEME",
    "file:///etc/passwd, SCHEME",
    "gopher://hooks.example.com/, SCHEME",
    "https://a@hooks.example.com/, USER_INFO",
    "https://a:b@hooks.example.com/, USER_INFO",
    "https://@hooks.example.com/, USER_INFO",
    "https://hooks.example.com@127.0.0.1/, USER_INFO",
    "http://a:b@hooks.example.com/, USER_INFO",
    "'https://hooks.example.com#@interno/', FRAGMENT",
    "'https://hooks.example.com/#a', FRAGMENT",
    "'https://hooks.example.com\\@interno/', ILLEGAL_CHARACTER",
    "'https://hooks.example.com\\interno/', ILLEGAL_CHARACTER",
    "https://localhost/, RESERVED_NAME",
    "https://localhost./, RESERVED_NAME",
    "https://LOCALHOST/, RESERVED_NAME",
    "https://a.localhost/, RESERVED_NAME",
    "https://metadata.example.internal/, RESERVED_NAME",
    "https://impressora.local/, RESERVED_NAME",
    "https://hooks.example.test/, RESERVED_NAME",
    "https://hooks.example.invalid./, RESERVED_NAME",
    "https://intranet/, HOST",
    "https://hooks..example.com/, HOST",
    "https://hooks.example.com../, HOST",
    "https://-hooks.example.com/, HOST",
    "https://hooks_1.example.com/, HOST",
    "https://hooks%2eexample.com/, HOST",
    "https:///okei, HOST",
    "https://:443/, HOST",
    "https://hooks.example.com:8443/, PORT",
    "https://hooks.example.com:80/, PORT",
    "https://hooks.example.com:22/, PORT",
    "https://hooks.example.com:6379/, PORT",
    "https://hooks.example.com:0/, PORT",
    "https://hooks.example.com:0443/, PORT",
    "https://hooks.example.com:65979/, PORT",
    "https://hooks.example.com:-443/, PORT",
    "https://hooks.example.com:/, PORT",
    "https://hooks.example.com:443:443/, PORT",
    "https:hooks.example.com/, MALFORMED",
    "https:/hooks.example.com/, MALFORMED",
    "//hooks.example.com/, MALFORMED",
    "hooks.example.com/okei, MALFORMED",
    "'', MALFORMED",
    "https://hooks.example.com/%zz, MALFORMED",
    "https://hooks.example.com/{id}, MALFORMED",
    "https://hooks.example.com/café, ILLEGAL_CHARACTER"
  })
  void refusedForm(String url, Reason reason) {
    assertRefused(url, DEPLOYED, reason);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {" ", "\t", "\r", "\n", "\u0000", "\u007f", "\u0085", " ", "​", " ", "‮", "﻿", "　"})
  void controlSpaceAndInvisibleCharactersAreRefusedAnywhere(String character) {
    for (String template :
        new String[] {
          "%shttps://hooks.example.com/a",
          "https://hooks%s.example.com/a",
          "https://hooks.example.com/a%s",
          "https://hooks.example.com/a?b=%s"
        }) {
      assertRefused(template.formatted(character), DEPLOYED, Reason.ILLEGAL_CHARACTER);
    }
  }

  @Test
  void lengthCeilingCountsTheWholeUrl() {
    String prefix = "https://hooks.example.com/";
    String atTheCeiling = prefix + "a".repeat(MAX_LENGTH - prefix.length());
    assertThat(OutboundUrl.read(atTheCeiling, DEPLOYED).toUri()).hasToString(atTheCeiling);
    assertRefused(atTheCeiling + "a", DEPLOYED, Reason.TOO_LONG);
  }

  @Test
  void hostGoesUpTo253Characters() {
    String longest = "b".repeat(49) + ("." + "a".repeat(63)).repeat(3) + ".example.com";
    assertThat(longest).hasSize(253);
    assertThat(OutboundUrl.read("https://" + longest + "/", DEPLOYED).host()).isEqualTo(longest);
    assertThat(OutboundUrl.read("https://" + longest + "./", DEPLOYED).host()).isEqualTo(longest);
    assertRefused("https://b" + longest + "/", DEPLOYED, Reason.HOST);
  }

  /** O {@link URI} não reconhece host com o último rótulo começado por dígito. */
  @ParameterizedTest
  @ValueSource(
      strings = {"1.2.3.4a", "127.0.0.1e1", "1.2.3.0x1g", "hooks.example.1a", "hooks.example.0-a"})
  void hostTheUriDoesNotRecognizeIsRefused(String host) {
    assertThat(URI.create("https://" + host + "/").getHost()).isNull();
    assertRefused("https://" + host + "/", DEPLOYED, Reason.HOST);
    assertRefused("https://" + host + "/", LOCAL_WITH_LOOPBACK, Reason.HOST);
  }

  @Test
  void portListIsAProperty() {
    OutboundRules wider = new OutboundRules(Set.of(443, 8443), MAX_LENGTH, false, false);
    assertThat(OutboundUrl.read("https://hooks.example.com:8443/a", wider).port()).isEqualTo(8443);
    assertRefused("https://hooks.example.com:8444/a", wider, Reason.PORT);
  }

  // Modo local

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://localhost:18080/a",
        "http://127.0.0.1:18080/a",
        "http://127.8.9.10/a",
        "http://[::1]:18080/a",
        "https://localhost:18443/a",
        "https://127.0.0.1:18443/a",
        "https://receptor.test:18443/a"
      })
  void releasedLoopbackIsAcceptedOnAnyPort(String url) {
    assertThat(OutboundUrl.read(url, LOCAL_WITH_LOOPBACK).toUri()).isEqualTo(URI.create(url));
  }

  @ParameterizedTest
  @CsvSource({
    "http://hooks.example.com/, SCHEME",
    "http://receptor.test/, SCHEME",
    "http://10.0.0.5/, IP_LITERAL",
    "http://127.1/, IP_LITERAL",
    "http://2130706433/, IP_LITERAL",
    "http://0177.0.0.1/, IP_LITERAL",
    "http://127.0.0.256/, IP_LITERAL",
    "http://[::ffff:127.0.0.1]/, IP_LITERAL",
    "https://93.184.216.34/, IP_LITERAL",
    "http://a@localhost/, USER_INFO",
    "http://localhost:0/, PORT"
  })
  void releasedLoopbackIsOnlyTheCanonicalLoopback(String url, Reason reason) {
    assertRefused(url, LOCAL_WITH_LOOPBACK, reason);
  }

  @ParameterizedTest
  @CsvSource({
    "http://localhost/, SCHEME",
    "https://localhost/, RESERVED_NAME",
    "https://127.0.0.1/, IP_LITERAL",
    "https://[::1]/, IP_LITERAL",
    "https://receptor.test:18443/, PORT"
  })
  void localModeWithoutTheReleaseRefusesTheLoopback(String url, Reason reason) {
    assertRefused(url, LOCAL, reason);
  }

  @Test
  void localModeAcceptsReservedNames() {
    assertThat(OutboundUrl.read("https://receptor.test/a", LOCAL).host())
        .isEqualTo("receptor.test");
  }
}
