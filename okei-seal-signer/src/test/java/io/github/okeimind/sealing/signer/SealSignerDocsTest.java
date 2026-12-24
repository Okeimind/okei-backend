package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do guia {@code docs/dev/seal-signer.md}, na seção certa, sem fixar a frase. Os
 * números e nomes estão aqui por literal ou vêm do código.
 */
class SealSignerDocsTest {

  private static String guide;
  private static String readme;

  @BeforeAll
  static void readDocuments() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = Files.readString(root.resolve("docs/dev/seal-signer.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
  }

  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void requestAndResponseLayout() {
    assertThat(section(guide, "Pedido e resposta"))
        .contains("sempre de " + SignRequestCodec.LENGTH + " bytes", "67 bytes")
        .contains("| 0 | 1 | Versão | `1` |", "| 1 | 1 | Algoritmo | `1`")
        .contains("| 2 | 1 | Ambiente | `0`: `sandbox`; `1`: `production` |")
        .contains("| 3 | 16 | `document_id` |", "| 19 | 16 | `job_id` |", "| 35 | 32 | Digest |")
        .contains("de 1 a " + SignResponse.MAX_SIGNATURE_LENGTH, "| `2` |", "| `3` |");
  }

  @Test
  void whatCrossesTheBoundaryAndWhatNeverDoes() {
    assertThat(section(guide, "O que atravessa a fronteira")).contains("o pedido e a resposta");
    assertThat(section(guide, "O que nunca atravessa"))
        .contains("PDF", "Nome", "dado pessoal", "Identificador de tenant")
        .contains("A chave de selo, o PKCS#12 e a senha");
  }

  @Test
  void howEachSideAuthenticatesTheOther() {
    assertThat(section(guide, "Autenticação dos dois lados"))
        .contains("`urn:okei:role:seal:{ambiente}`", "`urn:okei:role:seal-signer:{ambiente}`")
        .contains("TLS 1.2 ou 1.3", "própria AC do canal", "segunda conferência");
  }

  @Test
  void whereTheKeyLivesAndWhoOpensIt() {
    assertThat(section(guide, "Onde a chave fica"))
        .contains("AES-256-GCM", "uma vez, na subida", "KMS", "zerados")
        .contains("não é gravada em disco nem em log");
  }

  @Test
  void orderAndLogObject() {
    String order = section(guide, "Ordem de cada pedido");
    assertThat(order).containsSubsequence("1. Conferir", "2. Registrar", "3. Assinar");
    String object = section(guide, "Objeto do registro");
    assertThat(object).contains("`signer/{ambiente}/{AAAA-MM-DD}/{id}`", "UUIDv7", "RFC 8785");
    for (String field :
        new String[] {
          "algorithm", "certificate_serial", "certificate_sha256", "digest", "document_id",
          "environment", "job_id", "received_at", "request_id", "version"
        }) {
      assertThat(object).contains("`" + field + "`");
    }
  }

  @Test
  void whatTheLocalSimulationDoesNotProve() {
    assertThat(section(guide, "O que a simulação local não prova"))
        .contains("decifrar a chave de dados", "escreve no prefixo `signer/`", "provedor");
  }

  @Test
  void testAndProductionCertificates() {
    assertThat(section(guide, "Certificado de teste e de produção"))
        .contains("2.25.129685407192893312866876761888538411758", "não crítica")
        .contains("| `local`, `test` | `okei-devtools` | `okei-devtools` |")
        .contains("| `integration` | `okei-integration` | `okei-integration` |")
        .contains("| Outro | Nenhum certificado com a extensão | `okei-sandbox` |")
        .contains("decisão externa");
  }

  @Test
  void operationalValuesAndTheLocalModeOnly() {
    assertThat(section(guide, "Configuração"))
        .contains("| `okei.signer.read-timeout-ms` | 5000 | 30000 |")
        .contains("| `okei.signer.log-timeout-ms` | 5000 | 30000 |")
        .contains("| `okei.signer.max-connections` | 32 | 256 |");
    assertThat(guide.substring(0, guide.indexOf("\n## "))).contains("só sobe no modo local");
  }

  @Test
  void threadsThatTheConnectionLimitAsksFor() {
    int connections = OperationalLimits.DEFAULT_CONNECTIONS;
    assertThat(section(guide, "Configuração"))
        .contains("`max-connections` em " + connections, "até " + 2 * connections + " além")
        .contains("sai com código 1");
  }

  @Test
  void noPlanningIdentifierNorStoryName() {
    assertThat(guide)
        .doesNotContainPattern(Pattern.compile("\\b(FR|NFR|ADR|DP|ARCH|OKEI|EP)-[0-9]"))
        .doesNotContainPattern(Pattern.compile("\\bR[0-9]{2,3}-[0-9]"))
        .doesNotContainPattern(Pattern.compile("(?i)\\bstor(y|ies)\\b"));
  }

  @Test
  void readmePointsToTheGuide() {
    assertThat(section(readme, "Processo seal-signer")).contains("`docs/dev/seal-signer.md`");
  }
}
