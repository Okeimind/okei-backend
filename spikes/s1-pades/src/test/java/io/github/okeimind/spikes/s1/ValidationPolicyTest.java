package io.github.okeimind.spikes.s1;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Guarda da política de validação da plataforma: a diferença para a política padrão do DSS no
 * classpath se limita às restrições de alteração de PDF passadas de WARN para FAIL, na assinatura e
 * no carimbo. Trocar a versão do DSS ou editar o arquivo faz este teste falhar.
 */
class ValidationPolicyTest {

  @Test
  void platformPolicyDiffersFromTheDssDefaultOnlyInThePdfChangeConstraints() {
    List<String> platform = SpikePki.platformPolicy().lines().toList();
    List<String> standard = SpikePki.defaultPolicy().lines().toList();
    assertThat(platform).hasSameSizeAs(standard);

    List<String> changed = new ArrayList<>();
    for (int i = 0; i < standard.size(); i++) {
      if (!platform.get(i).equals(standard.get(i))) {
        assertThat(platform.get(i)).isEqualTo(standard.get(i).replace("\"WARN\"", "\"FAIL\""));
        changed.add(platform.get(i).strip());
      }
    }

    List<String> expected = new ArrayList<>();
    for (String constraint : SpikePki.FAILING_PDF_CONSTRAINTS) {
      expected.add("<" + constraint + " Level=\"FAIL\" />");
      expected.add("<" + constraint + " Level=\"FAIL\" />");
    }
    assertThat(changed).containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void failingConstraintsSitInTheSignatureAndTheTimestampSections() {
    String policy = SpikePki.platformPolicy();
    String signature =
        policy.substring(
            policy.indexOf("<SignatureConstraints>"), policy.indexOf("</SignatureConstraints>"));
    String timestamp =
        policy.substring(policy.indexOf("<Timestamp>"), policy.indexOf("</Timestamp>"));

    for (String constraint : SpikePki.FAILING_PDF_CONSTRAINTS) {
      String failing = "<" + constraint + " Level=\"FAIL\" />";
      assertThat(signature).contains(failing);
      assertThat(timestamp).contains(failing);
      assertThat(policy).doesNotContain("<" + constraint + " Level=\"WARN\" />");
    }
  }
}
