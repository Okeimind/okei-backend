package io.github.okeimind.audit.anchor;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Termos-chave do guia {@code docs/dev/anchor.md}, na seção certa, sem fixar a frase: o job por
 * ambiente, a periodicidade, a ordem WORM antes do banco, o anterior lido da WORM, a parada
 * persistente e o reconhecimento, os alertas e as métricas, o job fora da fila, a conferência
 * parcial depois de regravar, o que a simulação não prova e os riscos aceitos. As listas esperadas
 * ficam fixas aqui.
 */
class AnchorDocsTest {

  private static String guide;
  private static String readme;
  private static String audit;

  @BeforeAll
  static void readGuides() throws IOException {
    Path root =
        Path.of(System.getProperty("basedir", System.getProperty("user.dir")))
            .toAbsolutePath()
            .getParent();
    guide = Files.readString(root.resolve("docs/dev/anchor.md"), StandardCharsets.UTF_8);
    readme = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8);
    audit = Files.readString(root.resolve("docs/dev/audit.md"), StandardCharsets.UTF_8);
  }

  private static String section(String document, String heading) {
    int start = document.indexOf("\n## " + heading + "\n");
    assertThat(start).as("section " + heading).isNotNegative();
    int end = document.indexOf("\n## ", start + 4);
    return end < 0 ? document.substring(start) : document.substring(start, end);
  }

  @Test
  void jobPerEnvironmentWithTheTwoBootstrapFunctions() {
    assertThat(section(guide, "Job por ambiente"))
        .contains("`production`", "`sandbox`", "`checkpoints/{ambiente}/`", "`worker`")
        .contains("`@SchedulerLock`", "`list_advanced_heads(p_environment)`")
        .contains("`event_hash_at(p_environment, p_scope_type[], p_scope_id[], p_seq[])`")
        .contains("10.000", "`AT006`", "`42501`");
  }

  /** Fora do modo local, o worker não sobe sem a WORM nem sem a TSA, e nada desliga a âncora. */
  @Test
  void outsideTheLocalModeTheWorkerDoesNotStartWithoutBothPorts() {
    String job = section(guide, "Job por ambiente");
    assertThat(job)
        .contains("Fora do modo local, o `worker` não sobe sem as duas portas")
        .contains("`okei.worm.provider.production.bucket`", "`okei.worm.provider.sandbox.bucket`")
        .contains("sem trazer valor", "Não há propriedade que desligue a âncora nem as lápides");
    assertThat(guide).doesNotContain("o `worker` sobe sem o job; até haver o adaptador");
  }

  @Test
  void fullVerificationAgainstTheWorm() {
    assertThat(section(guide, "Verificação completa contra a WORM"))
        .contains("`checkpoints/{ambiente}/`", "nos dois sentidos", "versão mais antiga")
        .contains(
            "`WORM_KEY_MISSING`",
            "`CHECKPOINT_MISSING_IN_DATABASE`",
            "`CHECKPOINT_DIFFERS_FROM_WORM`",
            "`CHECKPOINT_MISSING_IN_WORM`",
            "`WORM_EXTRA_VERSION`",
            "`WORM_NOT_COMPLIANT`",
            "`STAMP_UNTRUSTED_TSA`",
            "`STAMP_INVALID_SIGNATURE`",
            "`STAMP_INVALID_TSA_CERTIFICATE`")
        .contains("`StoredTimestampCheck`", "sem rede", "`WITH_WORM`")
        .contains(
            "`stamp_signature_checked: true`", "sem `not_covered`", "`STAMP_FROM_ANOTHER_KEY`")
        .contains("TSA de teste", "`production`", "revogação");
  }

  @Test
  void dailyConference() {
    assertThat(section(guide, "Conferência diária"))
        .contains("`audit-anchor-conference`", "`okei.audit.anchor.conference-interval`")
        .contains(
            "`anchor_extra_version`",
            "`anchor_divergence`",
            "`anchor_gap`",
            "`worm_not_compliant`",
            "`checkpoint_differs`",
            "`database_ahead`")
        .contains(
            "desde a conferência anterior", "1 h 15 min", "só no ambiente", "Não chama a TSA");
  }

  /** A regra da marca e o que só a verificação completa ou uma instância nova percebem. */
  @Test
  void markOfTheDailyConferenceAndWhatItDoesNotSee() {
    assertThat(section(guide, "Conferência diária"))
        .contains("marca", "sem divergência de conteúdo", "reconhecer")
        .contains(
            "linha de checkpoint apagada",
            "chave segue na WORM",
            "só a verificação completa",
            "`CHECKPOINT_MISSING_IN_DATABASE`")
        .contains("abaixo da marca", "instância nova");
  }

  @Test
  void complianceModeAtStartAndOnRead() {
    assertThat(section(guide, "Modo compliance"))
        .contains("`retention(chave, versão)`", "`bucketLock(WormEnvironment)`")
        .contains("`okei.worm.minimum-retention`", "`WormStartupCheck`")
        .contains(
            "`no_object_lock`",
            "`governance_mode`",
            "`short_retention`",
            "`simulated_outside_local_mode`")
        .contains("`production`", "`sandbox`", "`SIMULATED`", "`LocalEnvironmentGuard`");
  }

  @Test
  void periodicityWithAdvancedHeadsAndTheHeartbeat() {
    assertThat(section(guide, "Periodicidade"))
        .contains("5 minutos", "1 hora", "batimento", "`SHA-256(\"\")`", "288")
        .contains(
            "`okei.audit.anchor.interval`",
            "`okei.audit.anchor.lock-at-most-for`",
            "`okei.audit.anchor.worm-timeout`",
            "`okei.tsa.connect-timeout`",
            "`okei.tsa.read-timeout`");
  }

  @Test
  void checkpointHeaderStampAndObject() {
    assertThat(section(guide, "Checkpoint"))
        .contains("`environment`", "`prev_checkpoint_hash`", "`checkpoint_hash = SHA-256(JCS(")
        .contains("tsa_token", "Base64", "20 dígitos", "openssl ts -verify", "Verification: OK");
  }

  @Test
  void wormBeforeTheDatabaseAndTheJobOutsideTheQueue() {
    assertThat(section(guide, "Ordem: WORM antes do banco"))
        .contains("só se a chave não existir", "escrita condicional", "`KEY_TAKEN`")
        .contains("`TimestampUnavailableException`", "`InvalidTimestampException`")
        .contains("não passa pela fila de jobs", "três fases", "`JobRunner`")
        .contains("Nenhuma transação do banco fica aberta");
  }

  @Test
  void previousFromTheWormAndThePartialCheck() {
    assertThat(section(guide, "O anterior vem da WORM"))
        .contains(
            "`anchor_restored_from_worm`",
            "`anchor_divergence`",
            "`anchor_extra_version`",
            "versão mais antiga")
        .contains("parcial", "`HASH_MISMATCH`", "`ANCHORED_HEAD_MISMATCH`", "verificação completa");
  }

  @Test
  void persistentHaltAndHowItIsAcknowledged() {
    String halt = section(guide, "Parada persistente");
    assertThat(halt)
        .contains("`audit_anchor_halt`", "`audit_anchor_halt_ack`", "operador", "runbook")
        .contains("outra instância", "reinício", "não para o outro", "parada nova")
        .contains("duas paradas pendentes", "reconhece todas as paradas pendentes")
        .contains(
            "`checkpoint_differs`",
            "`checkpoints_missing`",
            "`database_ahead`",
            "`restored_leaf_mismatch`",
            "`extra_version`",
            "`worm_object_invalid`");
    assertThat(section(guide, "Tabelas e papéis"))
        .contains("`audit_checkpoint_immutable`", "`AT005`", "o dono desliga o gatilho");
  }

  @Test
  void alertsAndMetrics() {
    assertThat(section(guide, "Alertas e métricas"))
        .contains("`okei.anchor.alerts`", "`okei.anchor.halted`", "`alert`", "`environment`")
        .contains(
            "`anchor_gap`",
            "`anchor_divergence`",
            "`anchor_extra_version`",
            "`anchor_restored_from_worm`")
        .contains("nunca o objeto, o carimbo, os escopos, a chave da WORM");
  }

  @Test
  void whatTheSimulationDoesNotProveAndTheAcceptedRisks() {
    assertThat(section(guide, "O que a simulação não prova"))
        .contains("diretório", "quem tem o sistema de arquivos", "escrita condicional do provedor")
        .contains("modo compliance", "`.okei-local/worm`", "`docker compose down -v`")
        .contains("a retenção de cada versão", "duplo da `WormPort`", "staging");
    assertThat(section(guide, "Riscos aceitos"))
        .contains("Janela sem âncora", "5 minutos", "Origem do evento", "Interrupção da âncora")
        .contains("quem controla o provedor da WORM e a conta");
    assertThat(guide).doesNotContain("chegam depois");
  }

  @Test
  void readmeAndTheTrailGuidePointToTheGuide() {
    assertThat(readme).contains("docs/dev/anchor.md", "V15__anchor_checkpoint_job.sql");
    assertThat(audit).contains("docs/dev/anchor.md");
  }
}
