package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.TimestampUnavailableException.Reason;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.jspecify.annotations.Nullable;

/**
 * Cliente HTTP da TSA, sobre o Apache HttpClient 5 (o mesmo que o DSS traz). Seguro para uso
 * concorrente.
 *
 * <p>Regras: o pedido vai só à URL configurada do ambiente; o nome é resolvido a cada conexão pelo
 * {@link GuardedDnsResolver}, que devolve só endereços aprovados, e a conexão usa exatamente esses
 * endereços, com a verificação TLS contra o nome da URL; redirecionamento nunca é seguido e vira
 * indisponibilidade; o cabeçalho {@code Authorization} só vai por {@code https}; a conexão tem o
 * prazo {@code connectTimeout} e a troca inteira, o prazo {@code connectTimeout + readTimeout},
 * mesmo que a TSA mande um byte de cada vez; a leitura é cortada assim que passa de {@code
 * maxResponseSize}, sem ler o resto. Sem retry automático e sem proxy das propriedades do sistema.
 * Toda falha vira {@link TimestampUnavailableException} ou {@link TimestampRejectedException}, sem
 * causa e sem o texto da resposta.
 */
final class TsaHttpClient implements AutoCloseable {

  static final String TIMESTAMP_QUERY = "application/timestamp-query";

  /** Conexões por TSA: cobre as chamadas simultâneas de uma instância sem fila no pool. */
  private static final int MAX_CONNECTIONS = 64;

  private final CloseableHttpClient client;
  private final ScheduledExecutorService deadlines;
  private final Duration connectTimeout;
  private final Duration readTimeout;
  private final int maxResponseSize;
  private final Duration maxRetryAfter;
  private final Clock clock;

  TsaHttpClient(
      SSLContext sslContext,
      Duration connectTimeout,
      Duration readTimeout,
      int maxResponseSize,
      Duration maxRetryAfter,
      Clock clock,
      DnsResolver dnsResolver) {
    this.client =
        HttpClients.custom()
            .setConnectionManager(
                PoolingHttpClientConnectionManagerBuilder.create()
                    .setDnsResolver(dnsResolver)
                    .setTlsSocketStrategy(new DefaultClientTlsStrategy(sslContext))
                    .setDefaultConnectionConfig(
                        ConnectionConfig.custom()
                            .setConnectTimeout(Timeout.of(connectTimeout))
                            .setSocketTimeout(Timeout.of(readTimeout))
                            .build())
                    .setMaxConnPerRoute(MAX_CONNECTIONS)
                    .setMaxConnTotal(MAX_CONNECTIONS * 2)
                    .build())
            .setDefaultRequestConfig(
                RequestConfig.custom()
                    .setConnectionRequestTimeout(Timeout.of(connectTimeout))
                    .setResponseTimeout(Timeout.of(readTimeout))
                    .build())
            .disableRedirectHandling()
            .disableAutomaticRetries()
            .disableCookieManagement()
            .disableAuthCaching()
            .disableContentCompression()
            .build();
    this.deadlines =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("tsa-deadline").factory());
    this.connectTimeout = connectTimeout;
    this.readTimeout = readTimeout;
    this.maxResponseSize = maxResponseSize;
    this.maxRetryAfter = maxRetryAfter;
    this.clock = clock;
  }

  /** Envia o pedido de carimbo e devolve o corpo da resposta 2xx. */
  byte[] post(TsaEndpoint endpoint, byte[] timestampQuery) {
    TimestampEnvironment environment = endpoint.environment();
    HttpPost post = new HttpPost(endpoint.url());
    post.setEntity(new ByteArrayEntity(timestampQuery, ContentType.create(TIMESTAMP_QUERY)));
    String authorization = endpoint.authorization();
    if (authorization != null && endpoint.https()) {
      post.setHeader("Authorization", authorization);
    }
    AtomicBoolean expired = new AtomicBoolean();
    ScheduledFuture<?> deadline =
        deadlines.schedule(
            () -> {
              expired.set(true);
              post.cancel();
            },
            connectTimeout.plus(readTimeout).toMillis(),
            TimeUnit.MILLISECONDS);
    try (ClassicHttpResponse response = client.executeOpen(null, post, null)) {
      return handle(environment, post, response);
    } catch (IOException e) {
      if (expired.get()) {
        throw new TimestampUnavailableException(environment, Reason.READ_TIMEOUT);
      }
      throw new TimestampUnavailableException(environment, classify(e));
    } finally {
      deadline.cancel(false);
    }
  }

  private byte[] handle(
      TimestampEnvironment environment, HttpPost post, ClassicHttpResponse response)
      throws IOException {
    int status = response.getCode();
    if (status < 200 || status >= 300) {
      // O corpo de erro não interessa: a conexão é descartada sem lê-lo.
      post.cancel();
      throw failure(environment, status, response.getFirstHeader("Retry-After"));
    }
    HttpEntity entity = response.getEntity();
    if (entity == null) {
      return new byte[0];
    }
    if (entity.getContentLength() > maxResponseSize) {
      post.cancel();
      throw new TimestampUnavailableException(environment, Reason.RESPONSE_TOO_LARGE);
    }
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    byte[] buffer = new byte[8192];
    try (InputStream in = entity.getContent()) {
      int read;
      while ((read = in.read(buffer)) >= 0) {
        if (body.size() + read > maxResponseSize) {
          post.cancel();
          throw new TimestampUnavailableException(environment, Reason.RESPONSE_TOO_LARGE);
        }
        body.write(buffer, 0, read);
      }
    }
    return body.toByteArray();
  }

  private RuntimeException failure(
      TimestampEnvironment environment, int status, @Nullable Header retryAfter) {
    if (status >= 300 && status < 400) {
      return new TimestampUnavailableException(environment, Reason.REDIRECT);
    }
    if (status == 429 || status == 503) {
      return new TimestampUnavailableException(
          environment,
          Reason.HTTP_STATUS,
          retryAfter(retryAfter == null ? null : retryAfter.getValue()));
    }
    if (status >= 400 && status < 500) {
      return new TimestampRejectedException(
          environment, TimestampRejectedException.Reason.HTTP_STATUS);
    }
    return new TimestampUnavailableException(environment, Reason.HTTP_STATUS);
  }

  /**
   * {@code Retry-After} em segundos ou em data HTTP, contada a partir do relógio da aplicação e
   * limitada ao teto. Valor inválido, vencido ou zero não vira espera.
   */
  @Nullable Duration retryAfter(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String text = value.strip();
    Duration wait;
    if (text.matches("[0-9]{1,10}")) {
      wait = Duration.ofSeconds(Long.parseLong(text));
    } else {
      try {
        Instant at = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        wait = Duration.between(clock.instant(), at);
      } catch (DateTimeParseException e) {
        return null;
      }
    }
    if (wait.isNegative() || wait.isZero()) {
      return null;
    }
    return wait.compareTo(maxRetryAfter) > 0 ? maxRetryAfter : wait;
  }

  private static Reason classify(IOException failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof GuardedDnsResolver.BlockedAddressException) {
        return Reason.BLOCKED_ADDRESS;
      }
      if (cause instanceof ConnectTimeoutException) {
        return Reason.CONNECT_TIMEOUT;
      }
      if (cause instanceof SocketTimeoutException) {
        return Reason.READ_TIMEOUT;
      }
      if (cause instanceof ConnectException) {
        return Reason.CONNECTION_FAILED;
      }
    }
    return Reason.CONNECTION_FAILED;
  }

  @Override
  public void close() {
    deadlines.shutdownNow();
    try {
      client.close();
    } catch (IOException e) {
      // nada a fazer no encerramento
    }
  }
}
