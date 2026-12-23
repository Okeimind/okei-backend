package io.github.okeimind.shared;

import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Configuração de bloqueio de objeto do bucket de um ambiente, como o provedor reporta.
 *
 * @param mode modo da retenção padrão do bucket; {@link WormLockMode#NONE} sem bloqueio de objeto
 *     ligado
 * @param defaultRetention retenção padrão de cada versão gravada; nula sem retenção padrão ou no
 *     modo simulado
 */
public record WormBucketLock(WormLockMode mode, @Nullable Duration defaultRetention) {

  public WormBucketLock {
    Objects.requireNonNull(mode, "mode");
  }
}
