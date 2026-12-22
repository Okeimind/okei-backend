package io.github.okeimind.privacy.internal.keys;

import io.github.okeimind.privacy.DestructionVerifier;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Tarefas do keystore no {@code worker}, uma execução por rodada no cluster (ShedLock): as rodadas
 * de 15 em 15 minutos da reescrita da {@code signer_key}, que reescreve cada partição uma vez por
 * dia, tenta de novo a que falhou e faz o ciclo de WAL ao fim da rodada, e o verificador de
 * destruição, diário. Os horários são UTC e mudam por {@code okei.keystore.rewrite.cron} e {@code
 * okei.privacy.destruction-verifier.cron}. A classe não é final porque o ShedLock a envolve num
 * proxy.
 */
public class KeyMaintenanceSchedules {

  private static final Logger LOG = LoggerFactory.getLogger(KeyMaintenanceSchedules.class);

  private final KeystoreRewrite rewrite;
  private final @Nullable DestructionVerifier verifier;

  public KeyMaintenanceSchedules(KeystoreRewrite rewrite, @Nullable DestructionVerifier verifier) {
    this.rewrite = rewrite;
    this.verifier = verifier;
  }

  @Scheduled(cron = "${okei.keystore.rewrite.cron:0 */15 * * * *}", zone = "UTC")
  @SchedulerLock(name = "keystore-rewrite", lockAtMostFor = "PT30M")
  public void rewriteSignerKeys() {
    rewrite.run();
  }

  @Scheduled(cron = "${okei.privacy.destruction-verifier.cron:0 30 3 * * *}", zone = "UTC")
  @SchedulerLock(name = "destruction-verifier", lockAtMostFor = "PT30M")
  public void verifyDestructions() {
    if (verifier == null) {
      return;
    }
    try {
      verifier.verify();
    } catch (RuntimeException e) {
      // Só a classe: a próxima rodada tenta de novo.
      LOG.error("key destruction verifier failed: {}", e.getClass().getName());
    }
  }
}
