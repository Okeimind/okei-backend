package io.github.okeimind.privacy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * O guia {@code docs/dev/keystore.md} descreve a destruição, a união, o verificador, a reescrita
 * diária e a janela da chave destruída. Os termos-chave ficam fixos aqui.
 */
class KeystoreDocsTest {

  private static String guide() throws Exception {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return Files.readString(
        module.toAbsolutePath().getParent().resolve("docs/dev/keystore.md"),
        StandardCharsets.UTF_8);
  }

  @Test
  void guideCarriesTheKeyTermsOfTheDestructionAndItsWindow() throws Exception {
    assertThat(guide())
        .contains("8 dias", "WAL", "Decrypt", "reescrita", "união", "tombstones/", "60 s");
  }

  @Test
  void guideDescribesTheStepsTheRefusalTheAlertsAndTheMaintainerRole() throws Exception {
    assertThat(guide())
        .contains(
            "destroy_signer_key",
            "DestructionInTransactionException",
            "KeyDestructionPendingException",
            "destroyed_key_present",
            "key_destruction_incomplete",
            "anchor_extra_version",
            "keystore_rewrite_overdue",
            "okei.keystore.rewrite.duration",
            "ks_maintainer",
            "MAINTAIN",
            "retention",
            "data_subject",
            "controller")
        .doesNotContain("`SELECT`, `INSERT` e `DELETE` em `signer_key`");
  }

  /** Uma linha por propriedade, com o padrão e os limites, e o que a recusa não cobre. */
  @Test
  void guideDescribesTheLimitsOfTheSchedules() throws Exception {
    assertThat(guide())
        .contains(
            "| `okei.keystore.rewrite.cron` | `0 */15 * * * *` | 1 h |",
            "| `okei.privacy.destruction-verifier.cron` | `0 30 3 * * *` | 1 dia |",
            "| `okei.keystore.rewrite.retry-interval` | 15 min | 1 min | 1 h |",
            "| `okei.keystore.rewrite.lock-timeout` | 500 ms | 1 ms | 5 s |",
            "Fora do modo local, o `worker` não sobe com um destes `cron` desligado (`-`)",
            "No modo local as quatro são livres",
            "nos 366 dias seguintes à subida",
            "no futuro, gravado com o relógio adiantado, conta como prazo vencido",
            "A recusa cobre a configuração e não o controle parado por outra causa");
  }

  /** Os instantes de conclusão, o que cada um diz e o valor depois da subida. */
  @Test
  void guideDescribesTheLastSuccessOfEachControl() throws Exception {
    assertThat(guide())
        .contains(
            "| `okei.keystore.rewrite.last.success` |",
            "| `okei.keystore.rewrite.round.last.success` |",
            "| `okei.keystore.wal.cycle.last.success` |",
            "`okei.privacy.destruction.verifier.last.success`",
            "security_control_stale",
            "mostra o instante da partição mais antiga",
            "A série não existe enquanto nenhum ciclo concluiu")
        .doesNotContain("(0 se nunca concluiu)");
  }

  @Test
  void guideDescribesThePartitionsTheRewriteByPartitionAndItsCeiling() throws Exception {
    assertThat(guide())
        .contains(
            "16 partições",
            "uma partição por vez",
            "lock_timeout",
            "STATISTICS 0",
            "teto",
            "5 s",
            "24 h",
            "8 dias",
            "signer_key_p00",
            "signer_key_p15",
            "signer_key_rewrite",
            "keystore_partition_unprotected",
            "okei.keystore.partition.unprotected",
            "keystore_rewrite_slow",
            "force_custom_plan",
            "okei.keystore.rewrite.retry-interval",
            "keystore_app_plan_unprotected",
            "57014",
            "attacl",
            "extra_grants",
            "subpartition",
            "pg_partition_tree",
            "dependent_view",
            "app_functions",
            "WITH GRANT OPTION",
            "fsync",
            "KeystoreRewriteLoadIT");
  }

  /**
   * A verificação de gatilhos, das funções {@code SECURITY DEFINER} de todos os esquemas e do corpo
   * da {@code destroy_signer_key}, o que continua fora dela, e as duas lacunas conhecidas: o ajuste
   * de plano que o próprio {@code ks_app} tira e a partição desanexada. O texto antigo, que dava o
   * corpo da função como não lido, não volta.
   */
  @Test
  void guideDescribesTheTriggerTheDefinerFunctionsAndTheDestroyFunctionChecks() throws Exception {
    assertThat(guide())
        .contains(
            "pg_trigger",
            "gatilho",
            "SECURITY DEFINER",
            "destroy_signer_key",
            "hash",
            "search_path",
            "plan_cache_mode",
            "DETACH",
            "`trigger`",
            "`destroy_function`",
            "maintenance_run",
            "tgisinternal",
            "16384",
            "prosecdef",
            "proconfig",
            "KeystoreMigrationIT",
            "na rodada seguinte, não no momento",
            "fixa o `search_path` em `pg_catalog, pg_temp`",
            "pg_rewrite",
            "regra",
            "`rule`",
            "`maintainer_functions`",
            "secret_column_statistics")
        .doesNotContain("o corpo da função não é lido");
  }

  /**
   * O ciclo de WAL: batimento, troca e {@code CHECKPOINT}, a fórmula de K, o estado, os grants, o
   * alerta, o custo e os prazos do primário e do standby. O texto antigo, que dava o {@code pg_wal}
   * como sem prazo e o job como inexistente, não volta.
   */
  @Test
  void guideDescribesTheWalCycleAndTheDeadlinesOfThePrimaryAndTheStandby() throws Exception {
    assertThat(guide())
        .contains(
            "ciclo de WAL",
            "pg_switch_wal",
            "CHECKPOINT",
            "wal_cycle",
            "24 h",
            "48 h",
            "batimento",
            "pg_ls_waldir",
            "pg_checkpoint",
            "pending_since",
            "beat",
            "max_wal_size",
            "wal_keep_size",
            "wal_segment_size",
            "keystore_wal_cycle_overdue",
            "K = 18",
            "288 MB",
            "pg_read_server_files",
            "prazo do standby não tem teste automatizado",
            "provedor")
        .doesNotContain(
            "O `pg_wal` ativo não tem prazo hoje", "Esse job ainda não existe neste código");
  }

  /** Os instantes da maintenance_run pelo relógio do banco: gatilho, contagens e conferência. */
  @Test
  void guideDescribesTheDatabaseTimeOfTheMaintenanceRun() throws Exception {
    assertThat(guide())
        .contains(
            "maintenance_run_database_time",
            "statement_timestamp()",
            "`requests` e `completions`",
            "MR001",
            "MR002",
            "ALREADY_COMPLETED",
            "calculado no banco",
            "a gravação seguinte o corrige",
            "`database_time_function`")
        .doesNotContain("`SELECT`, `INSERT` e `UPDATE` na `maintenance_run`");
  }

  /** O corte da trava das duas tarefas, o pior tempo de cada uma e a repetição tolerada. */
  @Test
  void guideDescribesTheLimitOfTheLockOfItsTasks() throws Exception {
    assertThat(guide())
        .contains(
            "(`keystore-rewrite`)",
            "(`destruction-verifier`)",
            "`okei.scheduler.lock.clock.anomaly`",
            "de teto 30 minutos cada",
            "uma tentativa única para 1 minuto depois do novo prazo",
            "O pior tempo sem rodar depois de corrigido o relógio",
            "é de 31 minutos nas duas tarefas",
            "se repete a cada 15 minutos até haver uma conclusão nova",
            "a reescrita disputa a trava de cada partição")
        .doesNotContain("48 horas");
  }
}
