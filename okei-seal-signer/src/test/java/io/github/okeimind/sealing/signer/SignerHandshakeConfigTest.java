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
  private static final String EVERY_ADDRESS =
      "Refusing to start: " + NETWORKS + " must not have a block with every address";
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
      strings = {"0.0.0.0/0", "::/0", "10.20.0.0/16,0.0.0.0/0", "10.0.0.1/0", "fd00::/64 ::/0"})
  void aBlockWithEveryAddressIsRefused(String value) {
    for (String environment : List.of("integration", "staging", "production")) {
      SignerRig rig = rig(environment);
      rig.properties.put(NETWORKS, value);

      assertThatThrownBy(rig::open)
          .isInstanceOf(StartupRefusedException.class)
          .hasMessage(EVERY_ADDRESS);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "10.20.0.0",
        "10.20.0.0/33",
        "10.20.0.1/16",
        "10.20.0/16",
        "300.0.0.0/8",
        "fd00::/129",
        "fd00::1/64",
        "::ffff:10.0.0.0/104",
        "::ffff:a00:0/104",
        "seal.interno/24",
        "10.20.0.0/16;10.30.0.0/16"
      })
  void aMalformedBlockIsRefusedWithoutTheValue(String value) {
    assertThatThrownBy(
            () -> SealNetworks.from(SignerProperties.of(Map.of(NETWORKS, value)), Deployment.OTHER))
        .isInstanceOf(StartupRefusedException.class)
        .hasMessage(INVALID);
  }

  @ParameterizedTest
  @CsvSource({
    "10.20.0.0, true",
    "10.20.255.255, true",
    "10.21.0.0, false",
    "10.19.255.255, false",
    "192.0.2.127, true",
    "192.0.2.128, false",
    "fd00:1::9, true",
    "fd00:2::9, false",
    "::a14:1, false"
  })
  void anAddressBelongsToTheBlocksByItsPrefix(String address, boolean inside) {
    SealNetworks networks =
        SealNetworks.from(
            SignerProperties.of(Map.of(NETWORKS, "10.20.0.0/16, 192.0.2.0/25 fd00:1::/32")),
            Deployment.OTHER);

    assertThat(networks.contains(InetAddress.ofLiteral(address))).isEqualTo(inside);
  }

  @ParameterizedTest
  @CsvSource({"4, 4", "5, 4"})
  void theReserveIsPartOfTheHandshakes(String reserved, String total) {
    SignerRig rig = rig("test");
    rig.properties.put("okei.signer.reserved-handshakes", reserved);
    rig.properties.put("okei.signer.max-handshakes", total);

    assertThatThrownBy(rig::open)
        .hasMessage(
            "Refusing to start: okei.signer.reserved-handshakes must be below"
                + " okei.signer.max-handshakes");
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
