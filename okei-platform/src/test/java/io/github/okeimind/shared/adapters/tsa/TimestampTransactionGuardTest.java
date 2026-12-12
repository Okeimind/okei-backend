package io.github.okeimind.shared.adapters.tsa;

import static io.github.okeimind.shared.TimestampEnvironment.PRODUCTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.TimestampCalledInTransactionException;
import io.github.okeimind.shared.TimestampResult;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nenhuma chamada à TSA com transação do banco aberta: com transação ativa na thread, a porta
 * recusa antes de abrir conexão e a espiã não recebe nada. Fora de transação, e num método {@code
 * NOT_SUPPORTED} chamado de dentro de uma transação, a chamada passa.
 */
class TimestampTransactionGuardTest {

  private static final MutableClock CLOCK = new MutableClock(TsaTestPki.START, ZoneOffset.UTC);

  private static SpyTsa spy;
  private static TsaTimestampAdapter port;
  private static AnnotationConfigApplicationContext context;

  @BeforeAll
  static void start() {
    TsaTestPki fixtures = TsaTestPki.get();
    spy = SpyTsa.http(TimestampAttackIT.valid(fixtures.production));
    port =
        PortBuilder.with(CLOCK)
            .production(spy.uri(), fixtures.anchorOf(fixtures.production))
            .build();
    context = new AnnotationConfigApplicationContext(Wiring.class);
  }

  @AfterAll
  static void stop() {
    context.close();
    port.close();
    spy.close();
  }

  @BeforeEach
  void clear() {
    spy.clear();
  }

  @Test
  void callOutsideATransactionPasses() {
    assertThat(stamp()).isNotNull();
    assertThat(spy.received()).hasSize(1);
  }

  @Test
  void callInsideADeclarativeTransactionIsRefusedBeforeTheNetwork() {
    Callers callers = context.getBean(Callers.class);
    assertThatThrownBy(callers::insideTransaction)
        .isInstanceOf(TimestampCalledInTransactionException.class)
        .satisfies(
            e -> assertThat(((TimestampCalledInTransactionException) e).retryable()).isFalse());
    assertThat(spy.received()).isEmpty();
  }

  @Test
  void callInsideAProgrammaticTransactionIsRefusedBeforeTheNetwork() {
    TransactionTemplate transactions =
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    assertThatThrownBy(() -> transactions.execute(status -> stamp()))
        .isInstanceOf(TimestampCalledInTransactionException.class);
    assertThat(spy.received()).isEmpty();
  }

  @Test
  void notSupportedMethodPassesEvenWhenCalledFromATransaction() {
    Callers callers = context.getBean(Callers.class);
    assertThat(callers.withoutTransaction()).isNotNull();
    assertThat(context.getBean(Outer.class).transactionThenNotSupported()).isNotNull();
    assertThat(spy.received()).hasSize(2);
  }

  private static TimestampResult stamp() {
    return port.timestamp(PRODUCTION, "SHA-256", TimestampAttackIT.digest("transação"));
  }

  @Configuration
  @EnableTransactionManagement
  static class Wiring {
    @Bean
    PlatformTransactionManager transactionManager() {
      return new NoOpTransactionManager();
    }

    @Bean
    Callers callers() {
      return new Callers();
    }

    @Bean
    Outer outer(Callers callers) {
      return new Outer(callers);
    }
  }

  static class Callers {
    @Transactional
    public TimestampResult insideTransaction() {
      return stamp();
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public TimestampResult withoutTransaction() {
      return stamp();
    }
  }

  static class Outer {
    private final Callers callers;

    Outer(Callers callers) {
      this.callers = callers;
    }

    @Transactional
    public TimestampResult transactionThenNotSupported() {
      return callers.withoutTransaction();
    }
  }

  /**
   * Gerenciador de transação sem banco: marca a transação ativa na thread, junta-se a uma existente
   * e a suspende para {@code NOT_SUPPORTED}, como o gerenciador do JDBC.
   */
  static final class NoOpTransactionManager extends AbstractPlatformTransactionManager {

    private static final ThreadLocal<Boolean> ACTIVE = ThreadLocal.withInitial(() -> false);

    /** Estado da transação da thread no momento em que foi pedida. */
    private static final class Handle {
      final boolean existing = ACTIVE.get();
    }

    @Override
    protected Object doGetTransaction() {
      return new Handle();
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
      return ((Handle) transaction).existing;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      ACTIVE.set(true);
    }

    @Override
    protected Object doSuspend(Object transaction) {
      ACTIVE.set(false);
      return Boolean.TRUE;
    }

    @Override
    protected void doResume(Object transaction, Object suspendedResources) {
      ACTIVE.set(true);
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {}

    @Override
    protected void doRollback(DefaultTransactionStatus status) {}

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
      ACTIVE.set(false);
    }
  }
}
