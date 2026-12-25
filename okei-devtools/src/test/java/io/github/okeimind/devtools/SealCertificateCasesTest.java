package io.github.okeimind.devtools;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.devtools.SealCertificateCase.Requirement;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A tabela tem todos os requisitos, e cada certificado é o que o nome do caso diz. */
class SealCertificateCasesTest {

  private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");
  private static List<SealCertificateCase> cases;

  @BeforeAll
  static void issue() {
    cases = SealCertificateCases.at(NOW);
  }

  private static SealCertificateCase named(String name) {
    return cases.stream().filter(item -> item.name().equals(name)).findFirst().orElseThrow();
  }

  @Test
  void everyRequirementHasACaseAndTheControlsPass() {
    assertThat(cases).extracting(SealCertificateCase::name).doesNotHaveDuplicates();
    for (Requirement requirement : Requirement.values()) {
      assertThat(cases).anyMatch(item -> item.broken().equals(Optional.of(requirement)));
    }
    assertThat(cases.stream().filter(SealCertificateCase::acceptedInProduction)).hasSize(4);
    assertThat(cases.stream().filter(SealCertificateCase::acceptedOutsideProduction)).hasSize(10);
  }

  @Test
  void eachChainIsSignedFromTheAnchorDown() throws Exception {
    for (SealCertificateCase item : cases) {
      List<X509Certificate> chain = item.chain();
      assertThat(chain).hasSize(3).first().isEqualTo(item.seal().certificate());
      chain.get(0).verify(chain.get(1).getPublicKey());
      chain.get(1).verify(chain.get(2).getPublicKey());
      item.anchor().verify(item.anchor().getPublicKey());
    }
  }

  @Test
  void theControlsHaveTheKeyUsageOfTheProfile() {
    boolean[] minimal =
        named("RSA 2048, SHA-256 e só digitalSignature").chain().get(0).getKeyUsage();
    assertThat(minimal).containsExactly(bits(0));
    boolean[] full = named("perfil completo da ICP-Brasil").chain().get(0).getKeyUsage();
    assertThat(full).containsExactly(bits(0, 1, 2));
    assertThat(named("sem keyUsage").chain().get(0).getKeyUsage()).isNull();
    assertThat(named("keyUsage sem digitalSignature").chain().get(0).getKeyUsage())
        .containsExactly(bits(1, 2));
  }

  private static boolean[] bits(int... set) {
    boolean[] usage = new boolean[9];
    Arrays.stream(set).forEach(bit -> usage[bit] = true);
    return usage;
  }

  @Test
  void theCaseShowsOnlyItsName() {
    assertThat(named("chave EC")).hasToString("chave EC");
  }
}
