package io.github.okeimind.idempotency;

import io.github.okeimind.idempotency.internal.LockKeyDerivation;
import io.github.okeimind.shared.MutableClock;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * Beans só de teste da idempotência: relógio simulado, repositório e leitor do widget, travas de
 * teste, derivação da trava trocável e o registro dos comandos SQL enviados ao banco.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(IdempotencyTestController.class)
class IdempotencyTestConfiguration {

  @Bean
  @Primary
  MutableClock testClock() {
    return new MutableClock(IdempotencyTestDatabase.START, ZoneOffset.UTC);
  }

  @Bean
  WidgetRepository widgetRepository(DataSource dataSource) {
    return new WidgetRepository(dataSource);
  }

  @Bean
  ReplayReader widgetReplayReader(WidgetRepository widgets) {
    return IdempotencyTestController.replayReader(widgets);
  }

  @Bean
  TestHolds testHolds() {
    return new TestHolds();
  }

  @Bean
  static BeanPostProcessor idempotencyTestWrappers() {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof LockKeyDerivation derivation && !(bean instanceof SwitchableLockKeys)) {
          return new SwitchableLockKeys(derivation);
        }
        if (bean instanceof DataSource dataSource && !(bean instanceof RecordingDataSource)) {
          return new RecordingDataSource(dataSource);
        }
        return bean;
      }
    };
  }

  /** {@code DataSource} que registra o texto de todo comando SQL preparado. */
  static final class RecordingDataSource extends DelegatingDataSource {

    private final List<String> statements = new ArrayList<>();

    RecordingDataSource(DataSource target) {
      super(target);
    }

    List<String> statements() {
      synchronized (statements) {
        return List.copyOf(statements);
      }
    }

    void clear() {
      synchronized (statements) {
        statements.clear();
      }
    }

    @Override
    public Connection getConnection() throws SQLException {
      return wrap(super.getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
      return wrap(super.getConnection(username, password));
    }

    private Connection wrap(Connection connection) {
      InvocationHandler handler =
          (proxy, method, args) -> {
            if ((method.getName().equals("prepareStatement")
                    || method.getName().equals("prepareCall"))
                && args != null
                && args.length > 0) {
              synchronized (statements) {
                statements.add(String.valueOf(args[0]));
              }
            }
            return invoke(method, connection, args);
          };
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, handler);
    }

    private static @Nullable Object invoke(
        java.lang.reflect.Method method, Object target, Object @Nullable [] args) throws Throwable {
      try {
        return method.invoke(target, args);
      } catch (InvocationTargetException error) {
        throw error.getCause();
      }
    }
  }
}
