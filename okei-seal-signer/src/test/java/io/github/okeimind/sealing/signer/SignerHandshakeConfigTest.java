package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Os blocos do {@code seal} e as vagas de handshake que a subida aceita. */
class SignerHandshakeConfigTest {

  private static final String NETWORKS = "okei.signer.seal-networks";
  private static final String TOO_LARGE =
      "Refusing to start: "
          + NETWORKS
          + " must not have a block larger than /16 in IPv4 or /48 in IPv6";
  private static final String TOO_MANY =
      "Refusing to start: "
          + NETWORKS
          + " must add up to at most four /16 in IPv4 and four /48 in IPv6";
  private static final String INVALID =
      "Refusing to start: " + NETWORKS + " must have only IP blocks, as address/prefix";

  @TempDir Path temp;

  /** Uma instância que sobe em {@code environment}, antes de o teste mexer nos blocos. */
  private SignerRig rig(String environment) {
    String origin = environment.equals("integration") ? "okei-integration" : "okei-sandbox";
    if (List.of("local", "test").contains(environment)) {
      return new SignerRig(SealEnvironment.SANDBOX, temp);
    }
    SignerRig rig =
        new SignerRig(SealEnvironment.SANDBOX, temp, SignerRig.seal(TestCa.Marker.of(origin)));
    rig.properties.put("okei.environment", environment);
    rig.properties.remove("okei.signer.profiles");
    rig.certificates(
        "okei.signer.anchors.production-file",
        TestCa.root("Outra raiz", TestCa.Marker.NONE).certificate());
    return rig;
  }

  @ParameterizedTest
  @ValueSource(strings = {"integration", "staging", "production"})
  void theBlocksAreRequiredOutsideTheLocalMode(String environment) {
    SignerRig rig = rig(environment);
    assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();

    rig.properties.remove(NETWORKS);
    assertThatThrownBy(rig::open)
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage("Refusing to start: " + NETWORKS + " is required");

    rig.properties.put(NETWORKS, " ");
    assertThatThrownBy(rig::open).hasMessage("Refusing to start: " + NETWORKS + " is required");
  }

  @ParameterizedTest
  @ValueSource(strings = {"local", "test"})
  void theLocalModeStartsWithoutThem(String environment) {
    SignerRig rig = rig(environment);
    rig.properties.put("okei.environment", environment);
    rig.properties.remove(NETWORKS);

    assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "0.0.0.0/0",
        "::/0",
        "10.20.0.0/16,0.0.0.0/0",
        "10.0.0.1/0",
        "fd00::/64 ::/0",
        "0.0.0.0/1,128.0.0.0/1",
        "::/1 8000::/1",
        "10.20.0.0/15",
        "fd00::/47",
        "::ffff:0:0/96",
        "::ffff:10.20.0.0/111",
        "::ffff:10.20.0.0/16"
      })
  void aBlockLargerThanTheLimitIsRefused(String value) {
    for (String environment : List.of("integration", "staging", "production")) {
      SignerRig rig = rig(environment);
      rig.properties.put(NETWORKS, value);

      assertThatThrownBy(rig::open)
          .isInstanceOf(StartupRefusedException.class)
          .hasMessage(TOO_LARGE);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "10.0.0.0/16 10.1.0.0/16 10.2.0.0/16 10.3.0.0/16 10.4.0.0/32",
        "10.0.0.0/16 10.1.0.0/16 10.2.0.0/16 10.3.0.0/17 10.3.128.0/17 192.0.2.0/24",
        "10.0.0.0/16 10.1.0.0/16 10.2.0.0/16 10.3.0.0/16 ::ffff:10.4.0.0/112",
        "fd00::/48 fd00:0:1::/48 fd00:0:2::/48 fd00:0:3::/48 fd00:0:4::/128"
      })
  void blocksThatAddUpToMoreThanTheLimitAreRefused(String value) {
    for (String environment : List.of("local", "staging")) {
      SignerRig rig = rig(environment);
      rig.properties.put(NETWORKS, value);

      assertThatThrownBy(rig::open)
          .isInstanceOf(StartupRefusedException.class)
          .hasMessage(TOO_MANY);
    }
  }

  /** O limite exato em cada família; repetidos e sobrepostos contam uma vez. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "10.0.0.0/16 10.1.0.0/16 10.2.0.0/16 10.3.0.0/16"
            + " fd00::/48 fd00:0:1::/48 fd00:0:2::/48 fd00:0:3::/48",
        "10.0.0.0/16 10.0.0.0/16 10.0.0.0/16 10.0.0.0/16 10.0.0.0/16",
        "10.0.0.0/16 10.1.0.0/16 10.2.0.0/16 10.3.0.0/16 10.3.7.0/24 10.3.7.9/32",
        "10.3.7.0/24 10.0.0.0/16 10.1.0.0/16 10.2.0.0/16 10.3.0.0/16",
        "10.0.0.0/16 10.1.0.0/16 10.2.0.0/16 10.3.0.0/16 ::ffff:10.0.0.0/112 ::ffff:a03:700/120",
        "fd00::/48 fd00:0:1::/48 fd00:0:2::/48 fd00:0:3::/48 fd00:0:3:1::/64 fd00::/48"
      })
  void blocksWithinTheLimitAreAccepted(String value) {
    SignerRig rig = rig("staging");
    rig.properties.put(NETWORKS, value);

    assertThatCode(() -> rig.open().close()).doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "10.20.0.0",
        "10.20.0.0/33",
        "10.20.0.1/16",
        "10.20.0/16",
        "300.0.0.0/16",
        "167772160/16",
        "fd00::/129",
        "fd00::1/64",
        "::ffff:10.20.0.1/112",
        "::ffff:a14:0/129",
        "::ffff:10.20.0.0.0/112",
        "::ffff:300.0.0.0/112",
        "seal.interno/24",
        "10.20.0.0/16;10.30.0.0/16"
      })
  void aMalformedBlockIsRefusedWithoutTheValue(String value) {
    assertThatThrownBy(
            () -> SealNetworks.from(SignerProperties.of(Map.of(NETWORKS, value)), Deployment.OTHER))
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage(INVALID);
  }

  /** Como sobra de {@code ${A},${B}} com variáveis vazias: não conta como lista sem blocos. */
  @ParameterizedTest
  @ValueSource(
      strings = {",", ",,", " , ", "10.20.0.0/16,", ",10.20.0.0/16", "10.20.0.0/16,,fd00::/64"})
  void anEmptyItemIsRefused(String value) {
    for (String environment : List.of("local", "staging", "production")) {
      SignerRig rig = rig(environment);
      rig.properties.put(NETWORKS, value);

      assertThatThrownBy(rig::open).isInstanceOf(StartupRefusedException.class).hasMessage(INVALID);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "10.20.0.0, true",
    "10.20.255.255, true",
    "10.21.0.0, false",
    "10.19.255.255, false",
    "192.0.2.127, true",
    "192.0.2.128, false",
    "198.51.100.7, true",
    "198.51.101.7, false",
    "203.0.113.200, true",
    "203.0.113.10, false",
    "fd00:1::9, true",
    "fd00:2::9, false",
    "::a14:1, false"
  })
  void anAddressBelongsToTheBlocksByItsPrefix(String address, boolean inside) {
    SealNetworks networks =
        SealNetworks.from(
            SignerProperties.of(
                Map.of(
                    NETWORKS,
                    "10.20.0.0/16, 192.0.2.0/25 fd00:1::/48"
                        + " ::ffff:198.51.100.0/120 ::ffff:cb00:7180/121")),
            Deployment.OTHER);

    assertThat(networks.contains(InetAddress.ofLiteral(address))).isEqualTo(inside);
  }

  @Test
  void anIpv4MappedSourceIsTheIpv4() throws Exception {
    SealNetworks networks =
        SealNetworks.from(
            SignerProperties.of(Map.of(NETWORKS, "10.20.0.0/16 ::/64")), Deployment.OTHER);

    assertThat(networks.contains(SourceAddresses.mapped("10.20.0.7"))).isTrue();
    // O bloco IPv6 que tem a faixa dos mapeados não vale para IPv4.
    assertThat(networks.contains(SourceAddresses.mapped("192.0.2.7"))).isFalse();
    assertThat(networks.contains(InetAddress.ofLiteral("192.0.2.7"))).isFalse();
    assertThat(networks.contains(InetAddress.ofLiteral("::7"))).isTrue();
  }

  @ParameterizedTest
  @CsvSource({"4, 4", "5, 4"})
  void theReserveIsPartOfTheHandshakes(String reserved, String total) {
    SignerRig rig = rig("test");
    rig.properties.put("okei.signer.reserved-handshakes", reserved);
    rig.properties.put("okei.signer.max-handshakes-per-seal-address", "1");
    rig.properties.put("okei.signer.max-handshakes", total);

    assertThatThrownBy(rig::open)
        .hasMessage(
            "Refusing to start: okei.signer.reserved-handshakes must be below"
                + " okei.signer.max-handshakes");
  }

  @ParameterizedTest
  @CsvSource({"9, 8", "8, 7"})
  void oneAddressOfTheSealFitsInTheReserve(String perAddress, String reserved) {
    for (String environment : List.of("test", "staging")) {
      SignerRig rig = rig(environment);
      rig.properties.put("okei.signer.max-handshakes-per-seal-address", perAddress);
      rig.properties.put("okei.signer.reserved-handshakes", reserved);

      assertThatThrownBy(rig::open)
          .isInstanceOf(StartupRefusedException.class)
          .hasMessage(
              "Refusing to start: okei.signer.max-handshakes-per-seal-address must not be above"
                  + " okei.signer.reserved-handshakes");
    }
  }

  @Test
  void theReserveHasACeiling() {
    SignerRig rig = rig("staging");
    rig.properties.put("okei.signer.max-handshakes", "256");
    rig.properties.put("okei.signer.reserved-handshakes", "65");

    assertThatThrownBy(rig::open)
        .hasMessage(
            "Refusing to start: okei.signer.reserved-handshakes is above the ceiling of 64");
  }
}
