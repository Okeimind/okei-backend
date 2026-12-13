package io.github.okeimind.testing;

import com.github.dockerjava.api.command.InspectContainerResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.wait.strategy.WaitStrategy;
import org.testcontainers.containers.wait.strategy.WaitStrategyTarget;

/**
 * Estratégia de espera que delega a outra e, quando a subida falha, lança a falha com o diagnóstico
 * do {@link ContainerDiagnostics}. A asserção dos testes não muda: o diagnóstico só enriquece a
 * falha de subida.
 */
final class DiagnosingWaitStrategy implements WaitStrategy {

  private final WaitStrategy delegate;
  private Duration timeout = ContainerStartup.DEFAULT_TIMEOUT;

  DiagnosingWaitStrategy(WaitStrategy delegate) {
    this.delegate = delegate;
  }

  @Override
  public void waitUntilReady(WaitStrategyTarget target) {
    long start = System.nanoTime();
    try {
      delegate.waitUntilReady(target);
    } catch (RuntimeException e) {
      Duration waited = Duration.ofNanos(System.nanoTime() - start);
      throw new ContainerStartupException(diagnose(target, waited), e);
    }
  }

  @Override
  public WaitStrategy withStartupTimeout(Duration startupTimeout) {
    this.timeout = startupTimeout;
    delegate.withStartupTimeout(startupTimeout);
    return this;
  }

  private String diagnose(WaitStrategyTarget target, Duration waited) {
    InspectContainerResponse info = null;
    try {
      info = target.getCurrentContainerInfo();
    } catch (RuntimeException e) {
      // O estado fica como indisponível no diagnóstico.
    }
    return ContainerDiagnostics.describe(
        info == null ? "unknown image" : String.valueOf(info.getConfig().getImage()),
        state(info),
        timeout,
        waited,
        runningContainers(),
        environment(info),
        logs(target));
  }

  private static String state(InspectContainerResponse info) {
    if (info == null || info.getState() == null) {
      return "unavailable";
    }
    InspectContainerResponse.ContainerState state = info.getState();
    String health = state.getHealth() == null ? "none" : state.getHealth().getStatus();
    return "status=%s, running=%s, exit code=%s, OOM killed=%s, health=%s"
        .formatted(
            state.getStatus(),
            state.getRunning(),
            state.getExitCodeLong(),
            state.getOOMKilled(),
            health);
  }

  private static int runningContainers() {
    try {
      return DockerClientFactory.instance().client().listContainersCmd().exec().size();
    } catch (RuntimeException e) {
      return -1;
    }
  }

  private static Map<String, String> environment(InspectContainerResponse info) {
    Map<String, String> environment = new LinkedHashMap<>();
    if (info == null || info.getConfig() == null || info.getConfig().getEnv() == null) {
      return environment;
    }
    Arrays.stream(info.getConfig().getEnv())
        .filter(entry -> entry.indexOf('=') > 0)
        .forEach(entry -> {
          int equals = entry.indexOf('=');
          environment.put(entry.substring(0, equals), entry.substring(equals + 1));
        });
    return environment;
  }

  private static String logs(WaitStrategyTarget target) {
    try {
      return target.getLogs();
    } catch (RuntimeException e) {
      return "";
    }
  }
}
