package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.DestructionVerifier;
import io.github.okeimind.shared.ControlRuns;
import io.github.okeimind.shared.ControlRuns.Control;
import java.time.Duration;
import java.time.Instant;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Tarefas do keystore no {@code worker}, uma execução por rodada no cluster (ShedLock): as rodadas
 * de 15 em 15 minutos da reescrita da {@code signer_key}, que reescreve cada partição uma vez por
 * dia, tenta de novo a que falhou e faz o ciclo de WAL ao fim da rodada, e o verificador de
 * destruição, diário. A primeira verificação depois da subida sai pelo tempo que falta desde a
 * última conclusão gravada, por {@link #verifyDestructionsAtStartup}. Os horários são UTC e mudam
 * por {@code okei.keystore.rewrite.cron} e {@code okei.privacy.destruction-verifier.cron}. A classe
 * não é final porque o ShedLock a envolve num proxy.
 */
public class KeyMaintenanceSchedules {

  static final String VERIFIER_CRON = "okei.privacy.destruction-verifier.cron";
  static final String DEFAULT_VERIFIER_CRON = "0 30 3 * * *";

  /** Teto do intervalo entre duas verificações, o mesmo que a subida cobra do {@code cron}. */
  static final Duration LARGEST_VERIFIER_GAP = Duration.ofDays(1);

  private static final String VERIFIER_LOCK = "destruction-verifier";
  private static final String VERIFIER_LOCK_AT_MOST_FOR = "PT30M";

  private static final Logger LOG = LoggerFactory.getLogger(KeyMaintenanceSchedules.class);

  private final KeystoreRewrite rewrite;
  private final @Nullable DestructionVerifier verifier;
  private final @Nullable ControlRuns runs;

  /**
   * @param runs conclusões gravadas; nulo só junto com o {@code verifier}
   */
  public KeyMaintenanceSchedules(
      KeystoreRewrite rewrite, @Nullable DestructionVerifier verifier, @Nullable ControlRuns runs) {
    this.rewrite = rewrite;
    this.verifier = verifier;
    this.runs = runs;
  }

  @Scheduled(cron = "${okei.keystore.rewrite.cron:0 */15 * * * *}", zone = "UTC")
  @SchedulerLock(name = "keystore-rewrite", lockAtMostFor = "PT30M")
  public void rewriteSignerKeys() {
    rewrite.run();
  }

  @Scheduled(cron = "${" + VERIFIER_CRON + ":" + DEFAULT_VERIFIER_CRON + "}", zone = "UTC")
  @SchedulerLock(name = VERIFIER_LOCK, lockAtMostFor = VERIFIER_LOCK_AT_MOST_FOR)
  public void verifyDestructions() {
    verifyAsScheduled();
  }

  /**
   * A primeira verificação depois da subida, com a mesma trava da agendada. Se outra instância
   * concluiu depois de {@code known}, a conclusão que motivou esta rodada, não faz nada.
   */
  @SchedulerLock(name = VERIFIER_LOCK, lockAtMostFor = VERIFIER_LOCK_AT_MOST_FOR)
  public void verifyDestructionsAtStartup(@Nullable Instant known) {
    if (runs != null
        && !runs.concludedAfter(Control.DESTRUCTION_VERIFIER, ControlRuns.ALL, known)) {
      verifyAsScheduled();
    }
  }

  /** Verifica e grava a conclusão, depois da última leitura das fontes. */
  private void verifyAsScheduled() {
    if (verifier == null || runs == null) {
      return;
    }
    try {
      verifier.verify();
      verifier.concluded(runs.concluded(Control.DESTRUCTION_VERIFIER, ControlRuns.ALL));
    } catch (RuntimeException e) {
      // Só a classe: a próxima rodada tenta de novo.
      LOG.error("key destruction verifier failed: {}", e.getClass().getName());
    }
  }
}
