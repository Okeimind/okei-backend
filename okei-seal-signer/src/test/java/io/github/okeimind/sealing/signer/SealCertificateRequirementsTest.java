package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.devtools.SealCertificateCase;
import io.github.okeimind.devtools.SealCertificateCases;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Cada requisito recusa o seu caso da tabela do okei-devtools, e só ele. As validades partem do
 * relógio do sistema mais dez anos: quem olhasse o relógio errado recusaria todos.
 */
class SealCertificateRequirementsTest {

  private static final Instant AT = Instant.now().plus(Duration.ofDays(3650));

  static List<SealCertificateCase> cases() {
    return SealCertificateCases.at(AT);
  }

  private static Optional<String> unmet(SealCertificateCase item, boolean production) {
    return SealCertificateRequirements.unmet(
            item.chain().subList(0, 2), Optional.of(item.anchor()), production, AT)
        .map(Enum::name);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void eachCaseIsRefusedByItsRequirement(SealCertificateCase item) {
    Optional<String> broken = item.broken().map(Enum::name);

    assertThat(unmet(item, true)).isEqualTo(broken);
    assertThat(unmet(item, false))
        .isEqualTo(item.acceptedOutsideProduction() ? Optional.empty() : broken);
  }

  @Test
  void theTableHasTheSameRequirements() {
    assertThat(SealCertificateRequirements.values())
        .extracting(Enum::name)
        .containsExactlyInAnyOrder(
            List.of(SealCertificateCase.Requirement.values()).stream()
                .map(Enum::name)
                .toArray(String[]::new));
  }
}
