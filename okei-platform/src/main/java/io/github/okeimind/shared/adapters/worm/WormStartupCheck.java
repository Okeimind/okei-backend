package io.github.okeimind.shared.adapters.worm;

import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormPort;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.env.Environment;

/**
 * Recusa a subida do {@code worker} fora do modo local sem {@link WormPort} ou com o bucket de um
 * dos dois ambientes fora do modo compliance.
 *
 * <p>Sem a porta, o {@code worker} subiria sem o job da âncora e sem a destruição de chaves, que só
 * nascem com ela: gravaria trilha sem âncora e destruiria chave sem a lápide na WORM. Não há
 * propriedade que desligue a âncora nem as lápides. A mensagem nomeia as propriedades do bucket de
 * cada ambiente que faltam, sem valor.
 *
 * <p>Com a porta, confere a configuração de bloqueio do bucket de {@code production} e de {@code
 * sandbox} ({@link WormPort#bucketLock}): basta um fora do modo compliance, ou com retenção padrão
 * menor que {@code okei.worm.minimum-retention}, para a subida ser recusada, com o ambiente na
 * mensagem. No modo local, o modo simulado do adaptador local vale e a porta pode faltar.
 *
 * <p>Roda depois de todos os singletons criados, antes de qualquer tarefa agendada começar.
 */
final class WormStartupCheck implements SmartInitializingSingleton {

  /** Bucket da WORM do provedor em cada ambiente. */
  static final List<String> BUCKET_PROPERTIES =
      List.of("okei.worm.provider.production.bucket", "okei.worm.provider.sandbox.bucket");

  private final ObjectProvider<WormPort> worm;
  private final Environment environment;

  WormStartupCheck(ObjectProvider<WormPort> worm, Environment environment) {
    this.worm = Objects.requireNonNull(worm, "worm");
    this.environment = Objects.requireNonNull(environment, "environment");
  }

  @Override
  public void afterSingletonsInstantiated() {
    boolean localMode = LocalEnvironmentGuard.isLocalMode(environment);
    WormPort port = worm.getIfAvailable();
    if (port == null) {
      if (localMode) {
        return;
      }
      throw new IllegalStateException(missingPort());
    }
    WormCompliance compliance = WormCompliance.from(environment);
    for (WormEnvironment bucket : WormEnvironment.values()) {
      Optional<WormCompliance.BucketProblem> problem =
          compliance.bucketProblem(port.bucketLock(bucket));
      if (problem.isPresent()) {
        throw new IllegalStateException(
            "Refusing to start: the WORM bucket of the "
                + bucket.value()
                + " environment is not locked in compliance mode with the minimum retention ("
                + problem.get().value()
                + "). The worker checks the buckets of both environments.");
      }
    }
  }

  private String missingPort() {
    List<String> missing = new ArrayList<>();
    for (String property : BUCKET_PROPERTIES) {
      String value = environment.getProperty(property);
      if (value == null || value.isBlank()) {
        missing.add(property);
      }
    }
    String detail =
        missing.isEmpty()
            ? "okei.worm.provider is set, but no WormPort adapter is available"
            : "configure " + String.join(" and ", missing);
    return "Refusing to start: the worker profile needs a WormPort outside the local mode ("
        + detail
        + "). Neither the audit anchor nor the key destruction can be turned off.";
  }
}
