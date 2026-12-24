package io.github.okeimind.sealing.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** O OID e as origens são contrato entre quem emite e quem confere, fixos por literal. */
class TestCertificateMarkerTest {

  @Test
  void oidIsTheReservedUuidUnderTheUuidArc() {
    assertThat(TestCertificateMarker.OID).isEqualTo("2.25.129685407192893312866876761888538411758");
    UUID uuid = UUID.fromString("6190803b-64ee-4fd1-a343-be04c736c2ee");
    assertThat(TestCertificateMarker.OID)
        .isEqualTo("2.25." + new BigInteger(uuid.toString().replace("-", ""), 16));
  }

  @Test
  void originsAreAClosedList() {
    assertThat(
            Arrays.stream(TestCertificateMarker.Origin.values())
                .map(TestCertificateMarker.Origin::id))
        .containsExactly("okei-devtools", "okei-integration", "okei-sandbox");
  }
}
