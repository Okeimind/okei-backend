package io.github.okeimind.shared.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Política única de endereços. As faixas ficam fixas aqui, por literal, com o primeiro e o último
 * endereço de cada uma e os vizinhos de fora; nada é lido da política. Em IPv6 só passa o unicast
 * global, e as faixas de fora dele têm caso próprio mesmo sem estar na lista do código.
 */
class AddressPolicyTest {

  private static final AddressPolicy PUBLIC = AddressPolicy.publicOnly();

  private static InetAddress ip(String literal) {
    return InetAddress.ofLiteral(literal);
  }

  /** IPv6 mapeado como {@link Inet6Address}: o JDK converte o literal mapeado em IPv4. */
  private static InetAddress mapped(int a, int b, int c, int d) throws UnknownHostException {
    byte[] bytes = new byte[16];
    bytes[10] = (byte) 0xff;
    bytes[11] = (byte) 0xff;
    bytes[12] = (byte) a;
    bytes[13] = (byte) b;
    bytes[14] = (byte) c;
    bytes[15] = (byte) d;
    return Inet6Address.getByAddress(null, bytes, -1);
  }

  @ParameterizedTest(name = "{0}: {1} a {2}")
  @CsvSource({
    "0.0.0.0/8, 0.0.0.0, 0.255.255.255",
    "10.0.0.0/8, 10.0.0.0, 10.255.255.255",
    "100.64.0.0/10, 100.64.0.0, 100.127.255.255",
    "127.0.0.0/8, 127.0.0.0, 127.255.255.255",
    "169.254.0.0/16, 169.254.0.0, 169.254.255.255",
    "172.16.0.0/12, 172.16.0.0, 172.31.255.255",
    "192.0.0.0/24, 192.0.0.0, 192.0.0.255",
    "192.0.2.0/24, 192.0.2.0, 192.0.2.255",
    "192.88.99.0/24, 192.88.99.0, 192.88.99.255",
    "192.168.0.0/16, 192.168.0.0, 192.168.255.255",
    "198.18.0.0/15, 198.18.0.0, 198.19.255.255",
    "198.51.100.0/24, 198.51.100.0, 198.51.100.255",
    "203.0.113.0/24, 203.0.113.0, 203.0.113.255",
    "224.0.0.0/4, 224.0.0.0, 239.255.255.255",
    "240.0.0.0/4, 240.0.0.0, 255.255.255.254",
    "broadcast, 255.255.255.255, 255.255.255.255",
    "::, ::, ::",
    "::1, ::1, ::1",
    "fc00::/7, fc00::, fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
    "fe80::/10, fe80::, febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
    "fec0::/10, fec0::, feff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
    "ff00::/8, ff00::, ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
    "2001:db8::/32, 2001:db8::, 2001:db8:ffff:ffff:ffff:ffff:ffff:ffff",
    "2001::/23, 2001::, 2001:1ff:ffff:ffff:ffff:ffff:ffff:ffff",
    "2001::/32, 2001::, 2001:0:ffff:ffff:ffff:ffff:ffff:ffff",
    "3fff::/20, 3fff::, 3fff:fff:ffff:ffff:ffff:ffff:ffff:ffff",
    "2002::/16, 2002::, 2002:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
    "::/96, ::, ::ffff:ffff",
    "::ffff:0:0:0/96, ::ffff:0:0:0, ::ffff:0:ffff:ffff",
    "64:ff9b::/96, 64:ff9b::, 64:ff9b::ffff:ffff",
    "64:ff9b:1::/48, 64:ff9b:1::, 64:ff9b:1:ffff:ffff:ffff:ffff:ffff",
    "100::/64, 100::, 100::ffff:ffff:ffff:ffff",
    "5f00::/16, 5f00::, 5f00:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
    "antes de 2000::/3, ::, 1fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
    "depois de 2000::/3, 4000::, ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"
  })
  void refusedRange(String range, String first, String last) {
    assertThat(PUBLIC.test(ip(first))).as("%s, %s", range, first).isFalse();
    assertThat(PUBLIC.test(ip(last))).as("%s, %s", range, last).isFalse();
  }

  /** O endereço logo antes ou logo depois de cada faixa, quando ele é público. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "1.0.0.0",
        "9.255.255.255",
        "11.0.0.0",
        "100.63.255.255",
        "100.128.0.0",
        "126.255.255.255",
        "128.0.0.0",
        "169.253.255.255",
        "169.255.0.0",
        "172.15.255.255",
        "172.32.0.0",
        "191.255.255.255",
        "192.0.1.0",
        "192.0.1.255",
        "192.0.3.0",
        "192.88.98.255",
        "192.88.100.0",
        "192.167.255.255",
        "192.169.0.0",
        "198.17.255.255",
        "198.20.0.0",
        "198.51.99.255",
        "198.51.101.0",
        "203.0.112.255",
        "203.0.114.0",
        "223.255.255.255",
        "168.63.129.15",
        "168.63.129.17",
        "2000::",
        "2000:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        "2001:200::",
        "2001:db7:ffff:ffff:ffff:ffff:ffff:ffff",
        "2001:db9::",
        "2001:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        "2003::",
        "3ffe:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        "3fff:1000::",
        "3fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        "93.184.216.34",
        "2606:2800:220:1:248:1893:25c8:1946"
      })
  void publicAddressIsApproved(String literal) {
    assertThat(PUBLIC.test(ip(literal))).isTrue();
  }

  /** Metadados e serviço das plataformas de nuvem, um por um. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "169.254.169.254",
        "fd00:ec2::254",
        "100.100.100.200",
        "192.0.0.192",
        "168.63.129.16"
      })
  void cloudMetadataAddressIsRefused(String literal) {
    assertThat(PUBLIC.test(ip(literal))).isFalse();
    assertThat(AddressPolicy.publicOrLoopback().test(ip(literal))).isFalse();
  }

  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource({
    "compatível, ::7f00:1",
    "compatível, ::a9fe:a9fe",
    "compatível, ::a83f:8110",
    "SIIT, ::ffff:0:7f00:1",
    "SIIT, ::ffff:0:a9fe:a9fe",
    "SIIT, ::ffff:0:a83f:8110",
    "NAT64, 64:ff9b::7f00:1",
    "NAT64, 64:ff9b::a9fe:a9fe",
    "NAT64, 64:ff9b::a83f:8110"
  })
  void ipv6ThatEmbedsARefusedIpv4IsRefused(String form, String literal) {
    assertThat(ip(literal)).isInstanceOf(Inet6Address.class);
    assertThat(PUBLIC.test(ip(literal))).as(form).isFalse();
  }

  @ParameterizedTest(name = "{0}: {1}")
  @CsvSource({
    "compatível, ::5db8:d822",
    "SIIT, ::ffff:0:5db8:d822",
    "NAT64, 64:ff9b::5db8:d822",
    "6to4, 2002:5db8:d822::",
    "Teredo, 2001:0:5db8:d822::34ff:8ef8"
  })
  void ipv6ThatEmbedsAPublicIpv4IsRefusedToo(String form, String literal) {
    assertThat(PUBLIC.test(ip(literal))).as(form).isFalse();
  }

  @Test
  void mappedIpv4KeptAsIpv6IsRefusedWithAnyIpv4() throws UnknownHostException {
    assertThat(mapped(127, 0, 0, 1)).isInstanceOf(Inet6Address.class);
    assertThat(PUBLIC.test(mapped(127, 0, 0, 1))).isFalse();
    assertThat(PUBLIC.test(mapped(169, 254, 169, 254))).isFalse();
    assertThat(PUBLIC.test(mapped(10, 0, 0, 1))).isFalse();
    assertThat(PUBLIC.test(mapped(93, 184, 216, 34))).isFalse();
  }

  // Loopback liberado

  @ParameterizedTest
  @ValueSource(strings = {"127.0.0.1", "127.255.255.254", "::1", "93.184.216.34"})
  void releasedLoopbackIsApproved(String literal) {
    assertThat(AddressPolicy.publicOrLoopback().test(ip(literal))).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "0.0.0.0",
        "10.0.0.1",
        "100.64.0.1",
        "169.254.0.1",
        "172.16.0.1",
        "192.168.0.1",
        "224.0.0.1",
        "::",
        "::7f00:1",
        "64:ff9b::7f00:1",
        "fd00::1",
        "fe80::1"
      })
  void releasedLoopbackKeepsTheOtherInternalRangesRefused(String literal) {
    assertThat(AddressPolicy.publicOrLoopback().test(ip(literal))).isFalse();
  }
}
