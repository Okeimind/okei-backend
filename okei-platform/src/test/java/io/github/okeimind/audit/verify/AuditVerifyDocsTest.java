package io.github.okeimind.audit.verify;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do guia {@code docs/dev/audit-verify.md}, na seção certa, sem fixar a frase: os
 * modos, o que o modo só com o banco não cobre, os motivos, os sinais, os parâmetros, quem roda a
 * verificação com qual conexão e o README e o guia da trilha apontando para ele. As listas
 * esperadas ficam fixas aqui.
 */
class AuditVerifyDocsTest {

  private static String guide;
  private static String audit;
  private static String readme;

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = Files.readString(root.resolve("docs/dev/audit-verify.md"), StandardCharsets.UTF_8);
    audit = Files.readString(root.resolve("docs/dev/audit.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
  }

  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void modesAndWhatTheDatabaseOnlyModeDoesNotCover() {
    assertThat(section(guide, "Modos"))
        .contains("`ChainVerifier`", "`AuditVerifier`", "`DATABASE_ONLY`", "WORM")
        .contains("`RESTAMPED_CHECKPOINT`", "`DELETED_LAST_CHECKPOINTS`")
        .contains("stamp_signature_checked", "`STAMP_FROM_ANOTHER_KEY`", "conjunto fechado")
        .doesNotContain("stamp_not_covered");
    assertThat(section(guide, "O que cada modo cobre"))
        .contains("`RESTAMPED_CHECKPOINT`", "`DELETED_LAST_CHECKPOINTS`", "4 minutos")
        .contains(
            "`STAMP_FROM_ANOTHER_KEY`",
            "outra chave",
            "checkpointsRedoneWithAStampFromAnotherKeyPassInThisMode")
        .contains("deletedLastCheckpointPassesInThisModeWithItsEventsUnanchored");
  }

  @Test
  void everyReasonAndSignalIsDescribed() {
    String reasons = section(guide, "Motivos do relatório");
    for (String reason :
        List.of(
            "SEQ_GAP",
            "PREV_HASH_MISMATCH",
            "HASH_MISMATCH",
            "HEAD_MISMATCH",
            "CHECKPOINT_MISSING",
            "CHECKPOINT_HASH_MISMATCH",
            "PREV_CHECKPOINT_MISMATCH",
            "LEAF_SET_INVALID",
            "ROOT_MISMATCH",
            "STAMP_INVALID",
            "STAMP_DIGEST_MISMATCH",
            "STAMP_TIME_MISMATCH",
            "GEN_TIME_OUT_OF_ORDER",
            "INCLUSION_PROOF_INVALID",
            "ANCHORED_EVENT_MISSING",
            "ANCHORED_HEAD_MISMATCH",
            "LEAF_FROM_OTHER_ENVIRONMENT")) {
      assertThat(reasons).contains("`" + reason + "`");
    }
    assertThat(reasons).contains("`anchor_gap`", "`retroactive_event`", "não reprovam");
    assertThat(reasons).contains("`organization_id`", "`account_id`", "`payload`");
    assertThat(reasons)
        .contains("O id do escopo de conta é o id da conta")
        .contains("O log não leva id de escopo");
  }

  @Test
  void parametersAreNamedWithTheirDefaults() {
    assertThat(section(guide, "Parâmetros"))
        .contains("`okei.audit.verify.max-stamp-delay`", "`maxStampDelay`", "`5m`")
        .contains("`okei.audit.verify.gap-limit`", "`gapLimit`", "`75m`")
        .contains("`okei.audit.verify.gen-time-resolution`", "`okei.audit.verify.clock-skew`")
        .contains("`okei.audit.verify.time-limit`", "`okei.audit.verify.query-timeout`")
        .contains("`okei.audit.verify.page-size`", "`okei.audit.verify.max-listed-findings`");
    assertThat(section(guide, "Regras de tempo"))
        .contains("distância absoluta", "nos dois sentidos", "resolução", "diferença de relógio");
  }

  @Test
  void readingRunsOnTheCallersReadOnlyConnectionWithoutAnyNewRole() {
    assertThat(section(guide, "Leitura e papel"))
        .contains("não é bean", "somente leitura", "`CONNECTION_NOT_READ_ONLY`")
        .contains("`WITH HOLD`", "conexão administrativa", "contexto da conta")
        .contains(
            "`REPEATABLE READ`", "`SERIALIZABLE`", "`CONNECTION_WITHOUT_SNAPSHOT`", "`lastSeq` 0")
        .contains("`BYPASSRLS`", "papel de leitura de auditoria", "`42501`")
        .contains("regra transitiva");
    assertThat(section(guide, "Como o perito roda"))
        .contains("conexão administrativa", "`REPEATABLE READ`", "export da WORM", "TrustStore");
  }

  @Test
  void readmeAndTheTrailGuidePointToThisGuide() {
    assertThat(readme).contains("docs/dev/audit-verify.md", "okei.audit.verify");
    assertThat(audit).contains("docs/dev/audit-verify.md");
  }
}
