package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Endereço do cliente: o da conexão, com qualquer cabeçalho, a não ser que a conexão venha de um
 * proxy confiável; então, a entrada mais à direita de {@code X-Forwarded-For} fora da lista, e nada
 * à esquerda dela conta. Só há endereços reservados para documentação.
 */
class ClientIpResolverTest {

  private static final String DIRECT = "192.0.2.10";
  private static final String PROXY = "192.0.2.200";
  private static final String CLIENT = "203.0.113.7";
  private static final List<String> PROXIES = List.of("192.0.2.128/25", "2001:db8:ffff::/48");

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @ParameterizedTest
  @ValueSource(
      strings = {
        "X-Forwarded-For",
        "Forwarded",
        "X-Real-IP",
        "True-Client-IP",
        "CF-Connecting-IP",
        "X-Client-IP"
      })
  void noHeaderChangesTheAddressOfAConnectionOutsideTheList(String header) {
    MockHttpServletRequest request = from(DIRECT);
    request.addHeader(header, header.equals("Forwarded") ? "for=" + CLIENT : CLIENT);

    assertAddress(resolver(PROXIES).resolve(request), DIRECT);
    assertAddress(resolver(List.of()).resolve(request), DIRECT);
  }

  /** De fora da lista, o cabeçalho ilegível nem é lido, e o contador não sobe. */
  @Test
  void unreadableHeaderOfAConnectionOutsideTheListDoesNotCount() {
    MockHttpServletRequest request = from(DIRECT);
    request.addHeader(ClientIpResolver.FORWARDED_FOR, "unknown");

    assertAddress(resolver(PROXIES).resolve(request), DIRECT);
    assertThat(invalid()).isZero();
  }

  /** Do proxy confiável, só o {@code X-Forwarded-For} é lido. */
  @ParameterizedTest
  @ValueSource(
      strings = {"Forwarded", "X-Real-IP", "True-Client-IP", "CF-Connecting-IP", "X-Client-IP"})
  void otherHeadersAreIgnoredEvenFromATrustedProxy(String header) {
    MockHttpServletRequest request = from(PROXY);
    request.addHeader(header, header.equals("Forwarded") ? "for=" + CLIENT : CLIENT);

    assertAddress(resolver(PROXIES).resolve(request), PROXY);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "203.0.113.7 | 203.0.113.7",
        "198.51.100.9, 203.0.113.7 | 203.0.113.7",
        "198.51.100.9,203.0.113.7,192.0.2.201 | 203.0.113.7",
        "203.0.113.7, 192.0.2.201, 2001:db8:ffff::9 | 203.0.113.7",
        "198.51.100.9, 2001:db8:1::5 | 2001:db8:1::5",
        "192.0.2.201, 192.0.2.202 | 192.0.2.200"
      })
  void trustedProxyGivesTheRightmostEntryOutsideTheList(String header, String expected) {
    assertAddress(resolver(PROXIES).resolve(forwarded(header)), expected);
  }

  @Test
  void repeatedHeaderIsReadInOrderAsOne() {
    assertAddress(
        resolver(PROXIES).resolve(forwarded("198.51.100.9", "198.51.100.8, 203.0.113.7")), CLIENT);
    assertAddress(
        resolver(PROXIES).resolve(forwarded("203.0.113.7, 198.51.100.9", "192.0.2.201")),
        "198.51.100.9");
  }

  /** Nada à esquerda do cliente é lido nem conta: é ele quem escreve ali. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "garbage",
        "unknown",
        "203.0.113.1:80",
        "fe80::1%eth0",
        "[2001:db8::1]",
        "198.51.100.9, 192.0.2.201",
        "a,b,c,d,e,f,g,h,i,j,k,l",
        ",,,"
      })
  void nothingToTheLeftOfTheClientIsRead(String left) {
    for (String client : List.of(CLIENT, CLIENT + ", 192.0.2.201")) {
      assertAddress(resolver(PROXIES).resolve(forwarded(left + ", " + client)), CLIENT);
      assertAddress(resolver(PROXIES).resolve(forwarded(left, client)), CLIENT);
    }
    assertThat(invalid()).isZero();
  }

  /** A entrada do cliente quem escreve é o proxy, e alguns acrescentam a porta. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "203.0.113.7:443 | 203.0.113.7",
        "203.0.113.7:0 | 203.0.113.7",
        "203.0.113.7:65535, 192.0.2.201:8080 | 203.0.113.7",
        "[2001:db8:1::5] | 2001:db8:1::5",
        "[2001:db8:1::5]:443 | 2001:db8:1::5",
        "2001:db8:1::5 | 2001:db8:1::5",
        "[2001:db8:1::5]:443, [2001:db8:ffff::9]:443 | 2001:db8:1::5",
        "[::ffff:203.0.113.7]:443 | 203.0.113.7"
      })
  void clientEntryIsAcceptedWithPortAndBrackets(String header, String expected) {
    assertAddress(resolver(PROXIES).resolve(forwarded("198.51.100.9, " + header)), expected);
    assertThat(invalid()).isZero();
  }

  /** A entrada do cliente ilegível é erro do proxy: vale o endereço dele, e o contador sobe. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        " ",
        ",",
        "203.0.113.7,",
        "203.0.113.7,, 192.0.2.201",
        "unknown",
        "203.0.113.7, unknown",
        "203.0.113.7, unknown, 192.0.2.201",
        "fe80::1%eth0",
        "[fe80::1%eth0]:443",
        "2001:db8:1::5%1",
        "203.0.113",
        "203.0.113.007",
        "203.0.113.256",
        "203.0.113.7:",
        "203.0.113.7:65536",
        "203.0.113.7:http",
        "203.0.113.7:443:1",
        "[203.0.113.7]",
        "[203.0.113.7]:443",
        "[2001:db8:1::5",
        "2001:db8:1::5]",
        "[2001:db8:1::5]443",
        "[2001:db8:1::5]:",
        "[]:443",
        ":443",
        "0xCB007107",
        "3405803783",
        "example.com",
        "::ffff:203.0.113.256",
        "2001:db8::1::2",
        ":",
        "\"203.0.113.7\"",
        "203.0.113.7;for=198.51.100.9"
      })
  void unreadableClientEntryIsTheConnectionAndCounts(String header) {
    assertAddress(resolver(PROXIES).resolve(forwarded(header)), PROXY);
    assertThat(invalid()).isEqualTo(1);
    assertAddress(resolver(PROXIES).resolve(forwarded(CLIENT, header)), PROXY);
    assertThat(invalid()).isEqualTo(2);
  }

  @Test
  void upToTenTrustedProxiesAreSkippedAndTheEleventhDiscardsTheHeader() {
    String ten = ", 192.0.2.201".repeat(10);

    assertAddress(resolver(PROXIES).resolve(forwarded(CLIENT + ten)), CLIENT);
    assertAddress(resolver(PROXIES).resolve(forwarded(ten.substring(2))), PROXY);
    assertThat(invalid()).isZero();

    assertAddress(resolver(PROXIES).resolve(forwarded(CLIENT + ten + ", 192.0.2.202")), PROXY);
    assertAddress(
        resolver(PROXIES).resolve(forwarded(CLIENT + ", 192.0.2.202", ten.substring(2))), PROXY);
    assertThat(invalid()).isEqualTo(2);
  }

  @Test
  void missingHeaderFromATrustedProxyIsTheConnection() {
    assertAddress(resolver(PROXIES).resolve(from(PROXY)), PROXY);
    assertThat(invalid()).isZero();
  }

  @Test
  void ipv4MappedAddressIsTheIpv4() {
    ClientAddress plain = resolver(PROXIES).resolve(from(CLIENT));

    assertThat(resolver(PROXIES).resolve(from("::ffff:203.0.113.7"))).isEqualTo(plain);
    assertThat(resolver(PROXIES).resolve(forwarded("::ffff:203.0.113.7"))).isEqualTo(plain);
    // O proxy que chega com o endereço mapeado continua na lista.
    MockHttpServletRequest mappedProxy = from("::ffff:192.0.2.200");
    mappedProxy.addHeader(ClientIpResolver.FORWARDED_FOR, CLIENT);
    assertThat(resolver(PROXIES).resolve(mappedProxy)).isEqualTo(plain);
  }

  @Test
  void ipv4CountsWhole() {
    ClientIpResolver resolver = resolver(List.of());

    assertThat(bucket(resolver, "203.0.113.7")).isNotEqualTo(bucket(resolver, "203.0.113.8"));
  }

  /** Sem configuração, 64 bits: a mesma rede é um balde só, e a vizinha é outro. */
  @Test
  void ipv6CountsByTheDefaultPrefixOfSixtyFourBits() {
    ClientIpResolver resolver =
        AddressRateLimitPropertiesTest.bound(Map.of()).clientIpResolver(new SimpleMeterRegistry());

    assertThat(bucket(resolver, "2001:db8:1:2::1"))
        .isEqualTo(bucket(resolver, "2001:db8:1:2:ffff:ffff:ffff:ffff"))
        .isNotEqualTo(bucket(resolver, "2001:db8:1:3::1"));
  }

  /** Sem configuração, nenhum proxy é confiável, nem o da rede local. */
  @Test
  void noProxyIsTrustedByDefault() {
    AddressRateLimitProperties defaults = AddressRateLimitPropertiesTest.bound(Map.of());
    assertThat(defaults.trustedProxies()).isEmpty();

    MockHttpServletRequest loopback = from("127.0.0.1");
    loopback.addHeader(ClientIpResolver.FORWARDED_FOR, CLIENT);
    assertAddress(
        defaults.clientIpResolver(new SimpleMeterRegistry()).resolve(loopback), "127.0.0.1");
  }

  @Test
  void rangesAndPrefixComeFromTheProperties() {
    AddressRateLimitProperties bound =
        AddressRateLimitPropertiesTest.bound(
            Map.of(
                "okei.ratelimit.trusted-proxies", "192.0.2.128/25, 2001:db8:ffff::/48",
                "okei.ratelimit.ipv6-prefix", "56"));

    assertThat(bound.trustedProxies()).isEqualTo(PROXIES);
    assertThat(bound.ipv6Prefix()).isEqualTo(56);
  }

  @Test
  void ipv6CountsByTheConfiguredPrefix() {
    ClientIpResolver resolver =
        AddressRateLimitPropertiesTest.with(List.of(), 56)
            .clientIpResolver(new SimpleMeterRegistry());

    assertThat(bucket(resolver, "2001:db8:1:200::1"))
        .isEqualTo(bucket(resolver, "2001:db8:1:2ff::1"))
        .isNotEqualTo(bucket(resolver, "2001:db8:1:300::1"));
  }

  /** O contêiner acrescenta a zona ao endereço de enlace local da conexão. */
  @Test
  void zoneOfTheConnectionIsNotPartOfTheAddress() {
    ClientIpResolver resolver = resolver(List.of());

    assertThat(bucket(resolver, "2001:db8:1:2::1%en0"))
        .isEqualTo(bucket(resolver, "2001:db8:1:2::1"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "192.0.2.1",
        "192.0.2.0/",
        "192.0.2.0/33",
        "192.0.2.0/-1",
        "2001:db8::/129",
        "192.0.2/24",
        "proxy.example.com/24",
        "::ffff:192.0.2.0/120",
        "/24"
      })
  void malformedRangeIsRefusedWithoutItsValue(String range) {
    assertThatThrownBy(() -> resolver(List.of(range)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("okei.ratelimit.trusted-proxies must list ranges as address/prefix");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 129})
  void prefixOutOfRangeIsRefused(int prefix) {
    assertThatThrownBy(() -> AddressRateLimitPropertiesTest.with(List.of(), prefix))
        .hasMessage("okei.ratelimit.ipv6-prefix must be from 1 to 128");
  }

  @Test
  void addressStaysOutOfToString() {
    ClientAddress address = resolver(PROXIES).resolve(from(CLIENT));

    assertThat(address.toString()).isEqualTo("ClientAddress[redacted]");
    assertThat(IpRange.parse("192.0.2.128/25").toString()).doesNotContain("192.0.2");
    assertThat(AddressRateLimitPropertiesTest.with(PROXIES, 64).toString())
        .doesNotContain("192.0.2");
    assertThat(resolver(PROXIES).toString()).doesNotContain("192.0.2");
  }

  /** O contador das entradas ilegíveis, sem rótulo. */
  private double invalid() {
    Counter counter = registry.get("okei.ratelimit.invalid_forwarded_for").counter();
    assertThat(counter.getId().getTags()).isEmpty();
    return counter.count();
  }

  private static String bucket(ClientIpResolver resolver, String connection) {
    return resolver.resolve(from(connection)).bucketText();
  }

  private ClientIpResolver resolver(List<String> proxies) {
    return AddressRateLimitPropertiesTest.with(proxies, 64).clientIpResolver(registry);
  }

  private static MockHttpServletRequest from(String connection) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/test");
    request.setRemoteAddr(connection);
    return request;
  }

  private static MockHttpServletRequest forwarded(String... headers) {
    MockHttpServletRequest request = from(PROXY);
    for (String header : headers) {
      request.addHeader(ClientIpResolver.FORWARDED_FOR, header);
    }
    return request;
  }

  private static void assertAddress(ClientAddress address, String expected) {
    assertThat(address.address()).isEqualTo(InetAddress.ofLiteral(expected));
  }
}
