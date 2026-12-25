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
        .contains("TLS 1.2 ou 1.3", "própria AC do canal", "segunda conferência")
        .contains("pelo menos 2048 bits", "SHA-1", "validade da AC do canal");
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
        .contains("decisão externa")
        .contains("selo com chave RSA", "SHA-1", "`digitalSignature`")
        .contains("RSA abaixo da âncora com menos de 2048 bits", "pode ter chave de curva")
        .contains("DOC-ICP-04, versão 8.3", "`nonRepudiation` é permitido e não é exigido")
        .contains("`SealCertificateCases`");
  }

  @Test
  void operationalValuesAndTheLocalModeOnly() {
    String configuration = section(guide, "Configuração");
    for (OperationalLimits.Setting setting : OperationalLimits.Setting.values()) {
      assertThat(configuration)
          .contains(
              "| `%s` | %d | %d |"
                  .formatted(setting.property, setting.defaultValue, setting.ceiling));
    }
    assertThat(guide.substring(0, guide.indexOf("\n## "))).contains("só sobe no modo local");
  }

  @Test
  void threadsThatTheConnectionLimitsAskFor() {
    int handshakes = OperationalLimits.Setting.MAX_HANDSHAKES.defaultValue;
    int connections = OperationalLimits.Setting.MAX_CONNECTIONS.defaultValue;
    assertThat(section(guide, "Configuração"))
        .contains("até " + (handshakes + 2 * connections) + " além")
        .contains(handshakes + " dos handshakes", connections + " das conexões autenticadas")
        .contains("sai com código 1", "`accept_loop_ended`", "`class_loading_failed`")
        .contains("chave, certificados e registro descartáveis", "um descritor de arquivo");
  }

  @Test
  void whoCanHoldTheProcess() {
    String section = section(guide, "Quem pode ocupar o processo");
    assertThat(section)
        .contains("A rede só abre a porta do `seal-signer` para o `seal`")
        .contains("`okei.signer.seal-networks`", "`/16` em IPv4 e `/48` em IPv6")
        .contains("quatro blocos desse tamanho", "contam uma vez")
        .contains("32 no total", "Oito delas ficam reservadas", "a cada 60 s");
    assertThat(section)
        .contains("no máximo 4 vagas, ou 8 se estiver nesses blocos", "cada `/64`")
        .contains("no máximo 8 instâncias do `seal` por endereço de saída");
    for (HandshakeRefusal reason : HandshakeRefusal.values()) {
      assertThat(section).contains("| `" + reason + "` |");
    }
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
