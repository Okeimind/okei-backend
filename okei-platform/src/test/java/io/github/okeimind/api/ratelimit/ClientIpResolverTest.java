package io.github.okeimind.api.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Endereço do cliente: o da conexão, com qualquer cabeçalho, a não ser que a conexão venha de um
 * proxy confiável; então, a entrada mais à direita de {@code X-Forwarded-For} fora da lista. O
 * cabeçalho malformado ou longo vale como ausente. Só há endereços reservados para documentação.
 */
class ClientIpResolverTest {

  private static final String DIRECT = "192.0.2.10";
  private static final String PROXY = "192.0.2.200";
  private static final String CLIENT = "203.0.113.7";
  private static final List<String> PROXIES = List.of("192.0.2.128/25", "2001:db8:ffff::/48");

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

  /** A entrada malformada descarta o cabeçalho inteiro, em qualquer posição. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        " ",
        ",",
        "203.0.113.7,",
        ", 203.0.113.7",
        "203.0.113.7,, 192.0.2.201",
        "unknown",
        "unknown, 203.0.113.7",
        "203.0.113.7, unknown",
        "203.0.113.7:443",
        "[2001:db8:1::5]",
        "[2001:db8:1::5]:443",
        "fe80::1%eth0",
        "2001:db8:1::5%1",
        "203.0.113",
        "203.0.113.007",
        "203.0.113.256",
        "0xCB007107",
        "3405803783",
        "example.com",
        "::ffff:203.0.113.256",
        "2001:db8::1::2",
        ":",
        "\"203.0.113.7\"",
        "203.0.113.7;for=198.51.100.9"
      })
  void malformedHeaderFallsBackToTheConnection(String header) {
    assertAddress(resolver(PROXIES).resolve(forwarded(header)), PROXY);
    assertAddress(resolver(PROXIES).resolve(forwarded("198.51.100.9", header)), PROXY);
  }

  @Test
  void upToTenEntriesAreReadAndTheEleventhDiscardsTheHeader() {
    String nine = "198.51.100.9, ".repeat(9);

    assertAddress(resolver(PROXIES).resolve(forwarded(nine + CLIENT)), CLIENT);
    assertAddress(resolver(PROXIES).resolve(forwarded("198.51.100.9, " + nine + CLIENT)), PROXY);
    assertAddress(
        resolver(PROXIES).resolve(forwarded("198.51.100.9, " + nine.replaceAll(", $", ""), CLIENT)),
        PROXY);
  }

  @Test
  void missingHeaderFromATrustedProxyIsTheConnection() {
    assertAddress(resolver(PROXIES).resolve(from(PROXY)), PROXY);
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
    ClientIpResolver resolver = bound(Map.of()).clientIpResolver();

    assertThat(bucket(resolver, "2001:db8:1:2::1"))
        .isEqualTo(bucket(resolver, "2001:db8:1:2:ffff:ffff:ffff:ffff"))
        .isNotEqualTo(bucket(resolver, "2001:db8:1:3::1"));
  }

  /** Sem configuração, nenhum proxy é confiável, nem o da rede local. */
  @Test
  void noProxyIsTrustedByDefault() {
    AddressRateLimitProperties defaults = bound(Map.of());
    assertThat(defaults.trustedProxies()).isEmpty();

    MockHttpServletRequest loopback = from("127.0.0.1");
    loopback.addHeader(ClientIpResolver.FORWARDED_FOR, CLIENT);
    assertAddress(defaults.clientIpResolver().resolve(loopback), "127.0.0.1");
  }

  @Test
  void rangesAndPrefixComeFromTheProperties() {
    AddressRateLimitProperties bound =
        bound(
            Map.of(
                "okei.ratelimit.trusted-proxies", "192.0.2.128/25, 2001:db8:ffff::/48",
                "okei.ratelimit.ipv6-prefix", "56"));

    assertThat(bound.trustedProxies()).isEqualTo(PROXIES);
    assertThat(bound.ipv6Prefix()).isEqualTo(56);
  }

  @Test
  void ipv6CountsByTheConfiguredPrefix() {
    ClientIpResolver resolver = new AddressRateLimitProperties(List.of(), 56).clientIpResolver();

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
    assertThatThrownBy(() -> new AddressRateLimitProperties(List.of(), prefix))
        .hasMessage("okei.ratelimit.ipv6-prefix must be from 1 to 128");
  }

  @Test
  void addressStaysOutOfToString() {
    ClientAddress address = resolver(PROXIES).resolve(from(CLIENT));

    assertThat(address.toString()).isEqualTo("ClientAddress[redacted]");
    assertThat(IpRange.parse("192.0.2.128/25").toString()).doesNotContain("192.0.2");
    assertThat(new AddressRateLimitProperties(PROXIES, 64).toString()).doesNotContain("192.0.2");
    assertThat(resolver(PROXIES).toString()).doesNotContain("192.0.2");
  }

  private static AddressRateLimitProperties bound(Map<String, String> properties) {
    return new Binder(new MapConfigurationPropertySource(properties))
        .bindOrCreate("okei.ratelimit", AddressRateLimitProperties.class);
  }

  private static String bucket(ClientIpResolver resolver, String connection) {
    return resolver.resolve(from(connection)).bucketText();
  }

  private static ClientIpResolver resolver(List<String> proxies) {
    return new AddressRateLimitProperties(proxies, 64).clientIpResolver();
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
