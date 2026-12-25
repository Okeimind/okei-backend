package io.github.okeimind;

import io.github.okeimind.shared.LocalEnvironmentGuard;
import io.github.okeimind.shared.TimestampPort;
import io.github.okeimind.shared.WormCompliance;
import io.github.okeimind.shared.WormEnvironment;
import io.github.okeimind.shared.WormPort;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

/**
 * Recusa a subida do {@code worker} fora do modo local sem o que a âncora e a destruição de chaves
 * precisam, sem a conferência dos gatilhos do banco principal, com o bucket da WORM de um dos dois
 * ambientes fora do modo compliance, ou com o agendamento de um controle periódico de segurança
 * fora dos limites.
 *
 * <p>Os beans da âncora e das lápides só nascem com a {@link WormPort}, a {@link TimestampPort}, o
 * banco e o laço de tarefas recorrentes. Sem qualquer um deles, o {@code worker} subiria gravando
 * trilha sem âncora ou destruindo chave sem a lápide na WORM. A conferência olha a presença de cada
 * bean, sem depender do motivo da falta: configuração ausente ou classe tirada por {@code
 * spring.autoconfigure.exclude}. A mensagem nomeia o que falta, sem valor.
 *
 * <p>Com a porta, confere a configuração de bloqueio do bucket de {@code production} e de {@code
 * sandbox} ({@link WormPort#bucketLock}): basta um fora do modo compliance, ou com retenção padrão
 * menor que {@code okei.worm.minimum-retention}, para a subida ser recusada, com o ambiente na
 * mensagem. No modo local, o modo simulado do adaptador local vale, e a porta e os beans podem
 * faltar.
 *
 * <p>Os limites dos agendamentos ({@link SecurityScheduleLimits}) são conferidos antes de qualquer
 * bean da aplicação existir, para que a recusa saia com o nome da propriedade e o limite, e não com
 * o erro da classe que lê o valor, que o traz na mensagem. O resto roda depois de todos os
 * singletons criados, antes de qualquer tarefa agendada começar.
 */
final class WorkerStartupCheck implements BeanFactoryPostProcessor, SmartInitializingSingleton {

  /** Bucket da WORM do provedor em cada ambiente. */
  static final List<String> BUCKET_PROPERTIES =
      List.of("okei.worm.provider.production.bucket", "okei.worm.provider.sandbox.bucket");

  /**
   * Beans da âncora, das lápides e da conferência dos gatilhos, pelo nome da classe: a raiz da
   * aplicação não depende dos pacotes internos dos módulos. Um nome que não existe conta como bean
   * que falta.
   */
  static final List<String> REQUIRED_BEANS =
      List.of(
          "io.github.okeimind.audit.anchor.AnchorJob",
          "io.github.okeimind.audit.anchor.AnchorConferenceJob",
          "io.github.okeimind.privacy.KeyDestruction",
          "io.github.okeimind.privacy.TombstoneUnion",
          "io.github.okeimind.privacy.DestructionVerifier",
          "io.github.okeimind.privacy.internal.keys.KeyMaintenanceSchedules",
          "io.github.okeimind.ops.internal.guard.MainTriggerGuardJob");

  private final ListableBeanFactory beans;
  private final Environment environment;

  WorkerStartupCheck(ListableBeanFactory beans, Environment environment) {
    this.beans = Objects.requireNonNull(beans, "beans");
    this.environment = Objects.requireNonNull(environment, "environment");
  }

  @Override
  public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
    if (!LocalEnvironmentGuard.isLocalMode(environment)) {
      SecurityScheduleLimits.require(environment, () -> beanFactory.getBean(Clock.class));
    }
  }

  @Override
  public void afterSingletonsInstantiated() {
    boolean localMode = LocalEnvironmentGuard.isLocalMode(environment);
    WormPort port = beans.getBeanProvider(WormPort.class).getIfAvailable();
    if (port == null) {
      if (localMode) {
        return;
      }
      throw new IllegalStateException(missingPort());
    }
    if (!localMode && beans.getBeanNamesForType(TimestampPort.class).length == 0) {
      throw missingBeans(List.of("TimestampPort"));
    }
    requireComplianceMode(port);
    if (!localMode) {
      List<String> missing = REQUIRED_BEANS.stream().filter(name -> !hasBean(name)).toList();
      if (!missing.isEmpty()) {
        throw missingBeans(missing.stream().map(ClassUtils::getShortName).toList());
      }
    }
  }

  private void requireComplianceMode(WormPort port) {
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

  private boolean hasBean(String className) {
    try {
      Class<?> type = ClassUtils.forName(className, getClass().getClassLoader());
      return beans.getBeanNamesForType(type).length > 0;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  private static IllegalStateException missingBeans(List<String> names) {
    return new IllegalStateException(
        "Refusing to start: the worker profile needs "
            + String.join(", ", names)
            + " outside the local mode. Check the main database, okei.jobs.enabled and"
            + " spring.autoconfigure.exclude. The audit anchor, the key destruction and the check of"
            + " the main database triggers cannot be turned off.");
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
