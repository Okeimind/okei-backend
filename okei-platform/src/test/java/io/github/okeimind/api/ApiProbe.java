package io.github.okeimind.api;

import io.github.okeimind.api.limits.RequestBodyLimitConfiguration;
import io.github.okeimind.iam.ApiKeyAuthenticator;
import io.github.okeimind.iam.AuthenticationResult;
import io.github.okeimind.iam.RequestActor;
import io.github.okeimind.iam.TestActors;
import io.github.okeimind.tenancy.TenantScope;
import jakarta.servlet.Filter;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * Apoio dos testes de teto de corpo e de erros pela {@code /v1} real, sem banco: um autenticador de
 * teste que aceita uma chave gerada nesta execução e conta as chamadas, o controller {@link
 * ApiProbeController} e um contador dos bytes que a aplicação lê do corpo, posto antes do filtro do
 * teto.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(ApiProbeController.class)
public class ApiProbe {

  /** {@code Authorization} aceito, gerado a cada execução. */
  public static final String VALID = "Bearer ak_" + "live_" + hex(16) + "." + hex(32);

  /** {@code Authorization} recusado como credencial revogada. */
  public static final String REVOKED = "Bearer ak_" + "live_" + hex(16) + "." + hex(32);

  /** {@code Authorization} de outro ambiente. */
  public static final String OTHER_ENVIRONMENT = "Bearer ak_" + "test_" + hex(16) + "." + hex(32);

  /** Chamadas ao autenticador. */
  public static final AtomicInteger AUTHENTICATIONS = new AtomicInteger();

  /** Bytes do corpo lidos pela aplicação na última requisição. */
  public static final AtomicLong BYTES_READ = new AtomicLong();

  /** Último corpo que chegou ao controller. */
  public static final AtomicReference<@Nullable Object> RECEIVED = new AtomicReference<>();

  /** Zera os contadores. */
  public static void reset() {
    AUTHENTICATIONS.set(0);
    BYTES_READ.set(0);
    RECEIVED.set(null);
  }

  @Bean
  ApiKeyAuthenticator probeAuthenticator() {
    RequestActor actor =
        TestActors.of(
            UUID.randomUUID(),
            TenantScope.account("production", UUID.randomUUID(), UUID.randomUUID()),
            null,
            Set.of("envelopes:read", "envelopes:write"));
    return (values, target) -> {
      AUTHENTICATIONS.incrementAndGet();
      return values.equals(List.of(VALID))
          ? new AuthenticationResult.Authenticated(actor)
          : AuthenticationResult.Refusal.UNAUTHENTICATED;
    };
  }

  /** Conta os bytes que a aplicação lê do corpo, antes do filtro do teto. */
  @Bean
  FilterRegistrationBean<Filter> bodyBytesCounter() {
    FilterRegistrationBean<Filter> registration =
        new FilterRegistrationBean<>((request, response, chain) -> {
          BYTES_READ.set(0);
          chain.doFilter(new CountingRequest((HttpServletRequest) request), response);
        });
    registration.addUrlPatterns("/v1/*");
    registration.setOrder(RequestBodyLimitConfiguration.ORDER - 5);
    return registration;
  }

  private static String hex(int bytes) {
    byte[] random = new byte[bytes];
    new SecureRandom().nextBytes(random);
    return HexFormat.of().formatHex(random);
  }

  private static final class CountingRequest extends HttpServletRequestWrapper {

    private CountingRequest(HttpServletRequest request) {
      super(request);
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
      ServletInputStream source = super.getInputStream();
      return new ServletInputStream() {
        @Override
        public int read() throws IOException {
          int value = source.read();
          if (value >= 0) {
            BYTES_READ.incrementAndGet();
          }
          return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
          int read = source.read(buffer, offset, length);
          if (read > 0) {
            BYTES_READ.addAndGet(read);
          }
          return read;
        }

        @Override
        public boolean isFinished() {
          return source.isFinished();
        }

        @Override
        public boolean isReady() {
          return source.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
          source.setReadListener(listener);
        }
      };
    }
  }
}
