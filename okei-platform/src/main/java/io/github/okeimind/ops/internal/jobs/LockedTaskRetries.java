package io.github.okeimind.ops.internal.jobs;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

/**
 * A tentativa única de uma tarefa que encontrou a trava cortada. Roda uma vez o método
 * {@code @Scheduled} da tarefa, achado pelo nome da trava, pelo bean e no agendador do Spring: a
 * trava vale para ela, e o agendamento normal não muda.
 *
 * <p>Enquanto a tentativa de uma tarefa espera ou roda, outra não é agendada para ela, nem que a
 * própria tentativa encontre a trava no futuro de novo. Assim ela não se repete em laço.
 *
 * <p>A parada descarta a tentativa que espera. O agendador cancela logo as tarefas periódicas, mas
 * só descarta as adiadas no fim; por isso a que vence no meio da parada confere o contexto e não
 * começa. A que a parada interrompe, ou não deixa agendar, não é uma falha e não sai como erro.
 */
final class LockedTaskRetries implements SchedulerLocks.Retries {

  /** Só as tarefas da aplicação têm trava; as classes das bibliotecas ficam fora da busca. */
  private static final String OWN_CLASSES = "io.github.okeimind.";

  private static final Logger LOG = LoggerFactory.getLogger(LockedTaskRetries.class);

  private final ConfigurableApplicationContext context;
  private final Set<String> pending = ConcurrentHashMap.newKeySet();

  LockedTaskRetries(ConfigurableApplicationContext context) {
    this.context = context;
  }

  @Override
  public void schedule(String task, Duration delay) {
    if (!pending.add(task)) {
      return;
    }
    try {
      Runnable method = scheduledMethod(task).orElseThrow();
      TaskScheduler scheduler = context.getBean(TaskScheduler.class);
      // A hora do próprio agendador: ele conta a espera a partir dela
      scheduler.schedule(() -> run(task, method), scheduler.getClock().instant().plus(delay));
      LOG.info("scheduler lock retry scheduled: task={}", task);
    } catch (RuntimeException e) {
      pending.remove(task);
      failed(task, e);
    }
  }

  private void run(String task, Runnable method) {
    try {
      if (context.isClosed()) {
        endedByTheShutdown(task);
        return;
      }
      method.run();
    } catch (RuntimeException e) {
      failed(task, e);
    } finally {
      pending.remove(task);
    }
  }

  /** Só a classe: a mensagem pode trazer detalhe do banco ou da WORM. */
  private void failed(String task, RuntimeException e) {
    // O contexto se marca como fechado antes de interromper as tarefas
    if (context.isClosed()) {
      endedByTheShutdown(task);
      return;
    }
    LOG.error("scheduler lock retry failed: task={} failure={}", task, e.getClass().getName());
  }

  private static void endedByTheShutdown(String task) {
    LOG.info("scheduler lock retry ended by the shutdown: task={}", task);
  }

  private Optional<Runnable> scheduledMethod(String task) {
    for (String name : context.getBeanNamesForType(Object.class, false, false)) {
      Class<?> type = context.getType(name, false);
      if (type == null || !type.getName().startsWith(OWN_CLASSES)) {
        continue;
      }
      ReflectionUtils.MethodFilter ofTheTask = method -> isScheduled(method, task);
      for (Method method :
          MethodIntrospector.selectMethods(ClassUtils.getUserClass(type), ofTheTask)) {
        Object bean = context.getBean(name);
        return Optional.of(
            new ScheduledMethodRunnable(
                bean, AopUtils.selectInvocableMethod(method, bean.getClass())));
      }
    }
    return Optional.empty();
  }

  private static boolean isScheduled(Method method, String task) {
    SchedulerLock lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock.class);
    return lock != null
        && lock.name().equals(task)
        && AnnotatedElementUtils.hasAnnotation(method, Scheduled.class);
  }
}
