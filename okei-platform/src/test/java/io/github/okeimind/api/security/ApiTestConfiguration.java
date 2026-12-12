package io.github.okeimind.api.security;

import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.tenancy.internal.DeclaredScope;
import jakarta.servlet.Filter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Beans só de teste da API: relógio simulado, conta-alvo lida do caminho, repositório da isca,
 * contador de chamadas ao autenticador, registro dos comandos SQL e a sonda do contexto da
 * requisição.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(ApiTestController.class)
public class ApiTestConfiguration {

  /** Caminho de teste que leva a conta-alvo: {@code /v1/test/on-behalf/{conta}/...}. */
  /** Conta-alvo que faz a fonte lançar exceção dentro do filtro de chave. */
  static final String EXPLODE = "explode";

  private static final Pattern ON_BEHALF = Pattern.compile("^/v1/test/on-behalf/([^/]*)(?:/.*)?$");

  @Bean
  @Primary
  MutableClock testClock() {
    return new MutableClock(ApiFixtures.START, ZoneOffset.UTC);
  }

  @Bean
  TargetAccountSource pathTargetAccountSource() {
    return request -> {
      Matcher matcher = ON_BEHALF.matcher(request.getRequestURI());
      if (!matcher.matches()) {
        return null;
      }
      if (matcher.group(1).startsWith(EXPLODE)) {
        // Exceção dentro do filtro de chave, com a chave na mensagem, para a varredura de log.
        throw new IllegalStateException(
            "target lookup failed for "
                + request.getRequestURI()
                + " with "
                + request.getHeader("Authorization"));
      }
      return matcher.group(1);
    };
  }

  @Bean
  ApiBaitRepository apiBaitRepository(DataSource dataSource) {
    return new ApiBaitRepository(dataSource);
  }

  @Bean
  ContextProbe contextProbe() {
    return new ContextProbe();
  }

  @Bean
  FilterRegistrationBean<Filter> contextProbeFilter(ContextProbe probe) {
    Filter filter =
        (request, response, chain) -> {
          probe.record("before", Thread.currentThread().getName());
          try {
            chain.doFilter(request, response);
          } finally {
            probe.record("after", Thread.currentThread().getName());
          }
        };
    FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
    return registration;
  }

  @Bean
  static BeanPostProcessor countingAndRecording() {
    return new BeanPostProcessor() {
      @Override
      public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof ApiKeyAuthenticator authenticator
            && !(bean instanceof CountingAuthenticator)) {
          return new CountingAuthenticator(authenticator);
        }
        if (bean instanceof DataSource dataSource && !(bean instanceof RecordingDataSource)) {
          return new RecordingDataSource(dataSource);
        }
        return bean;
      }
    };
  }

  /** Autenticador que conta as chamadas e repassa ao de produção. */
  public static final class CountingAuthenticator implements ApiKeyAuthenticator {

    private final ApiKeyAuthenticator delegate;
    private final AtomicInteger calls = new AtomicInteger();

    CountingAuthenticator(ApiKeyAuthenticator delegate) {
      this.delegate = delegate;
    }

    @Override
    public AuthenticationResult authenticate(
        List<@Nullable String> authorizationValues, @Nullable String targetAccount) {
      calls.incrementAndGet();
      return delegate.authenticate(authorizationValues, targetAccount);
    }

    public int calls() {
      return calls.get();
    }

    public ApiKeyAuthenticator delegate() {
      return delegate;
    }
  }

  /** {@code DataSource} que registra o texto de todo comando SQL enviado ao banco. */
  public static final class RecordingDataSource extends DelegatingDataSource {

    private final List<String> statements = new ArrayList<>();

    RecordingDataSource(DataSource target) {
      super(target);
    }

    public List<String> statements() {
      synchronized (statements) {
        return List.copyOf(statements);
      }
    }

    public void clear() {
      synchronized (statements) {
        statements.clear();
      }
    }

    private void add(Object sql) {
      synchronized (statements) {
        statements.add(String.valueOf(sql));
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
            String name = method.getName();
            if ((name.equals("prepareStatement") || name.equals("prepareCall"))
                && args != null
                && args.length > 0) {
              add(args[0]);
            }
            Object result = invoke(method, connection, args);
            if (result instanceof Statement statement && name.equals("createStatement")) {
              return wrapStatement(statement);
            }
            return result;
          };
      return (Connection)
          Proxy.newProxyInstance(
              Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, handler);
    }

    private Statement wrapStatement(Statement statement) {
      InvocationHandler handler =
          (proxy, method, args) -> {
            if (method.getName().startsWith("execute") && args != null && args.length > 0) {
              add(args[0]);
            }
            return invoke(method, statement, args);
          };
      return (Statement)
          Proxy.newProxyInstance(
              Statement.class.getClassLoader(), new Class<?>[] {Statement.class}, handler);
    }

    private static @Nullable Object invoke(Method method, Object target, Object @Nullable [] args)
        throws Throwable {
      try {
        return method.invoke(target, args);
      } catch (InvocationTargetException error) {
        throw error.getCause();
      }
    }
  }

  /**
   * Sonda fora da cadeia de segurança: antes e depois de cada requisição, registra a thread, se há
   * autenticação no {@code SecurityContextHolder} e se há escopo de tenant declarado.
   */
  public static final class ContextProbe {

    private final List<String> records = new ArrayList<>();

    void record(String moment, String thread) {
      boolean authenticated = SecurityContextHolder.getContext().getAuthentication() != null;
      boolean declared = DeclaredScope.current().isPresent();
      synchronized (records) {
        records.add(
            moment + " " + thread + " authenticated=" + authenticated + " declared=" + declared);
      }
    }

    public List<String> records() {
      synchronized (records) {
        return List.copyOf(records);
      }
    }

    public void clear() {
      synchronized (records) {
        records.clear();
      }
    }
  }
}
