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
}
