package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.TimestampRejectedException;
import io.github.okeimind.shared.TimestampUnavailableException;
import io.github.okeimind.shared.TimestampUnavailableException.Reason;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.ResponseInfo;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import org.jspecify.annotations.Nullable;

/**
 * Cliente HTTP da TSA, sobre o {@link HttpClient} do JDK. Seguro para uso concorrente.
 *
 * <p>Regras: o pedido vai só à URL configurada do ambiente; redirecionamento nunca é seguido e vira
 * indisponibilidade; o cabeçalho {@code Authorization} só vai por {@code https}; a conexão tem o
 * prazo {@code connectTimeout} e a resposta inteira, depois disso, o prazo {@code readTimeout},
 * mesmo que a TSA mande um byte de cada vez; a leitura é cortada assim que passa de {@code
 * maxResponseSize}, sem ler o resto. Toda falha vira {@link TimestampUnavailableException} ou
 * {@link TimestampRejectedException}, sem causa e sem o texto da resposta.
 */
final class TsaHttpClient implements AutoCloseable {

  static final String TIMESTAMP_QUERY = "application/timestamp-query";

  private final HttpClient client;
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
      Clock clock) {
    this.client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(connectTimeout)
            .sslContext(sslContext)
            .build();
    this.connectTimeout = connectTimeout;
    this.readTimeout = readTimeout;
    this.maxResponseSize = maxResponseSize;
    this.maxRetryAfter = maxRetryAfter;
    this.clock = clock;
  }

  /** Envia o pedido de carimbo e devolve o corpo da resposta 2xx. */
  byte[] post(TsaEndpoint endpoint, byte[] timestampQuery) {
    TimestampEnvironment environment = endpoint.environment();
    HttpRequest.Builder request =
        HttpRequest.newBuilder(endpoint.url())
            .timeout(readTimeout.plus(connectTimeout))
            .header("Content-Type", TIMESTAMP_QUERY)
            .POST(HttpRequest.BodyPublishers.ofByteArray(timestampQuery));
    String authorization = endpoint.authorization();
    if (authorization != null && endpoint.https()) {
      request.header("Authorization", authorization);
    }
    CompletableFuture<HttpResponse<byte[]>> future =
        client.sendAsync(request.build(), this::bodySubscriber);
    HttpResponse<byte[]> response;
    try {
      response = future.get(connectTimeout.plus(readTimeout).toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new TimestampUnavailableException(environment, Reason.READ_TIMEOUT);
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new TimestampUnavailableException(environment, Reason.CONNECTION_FAILED);
    } catch (ExecutionException e) {
      throw new TimestampUnavailableException(environment, classify(e.getCause()));
    }
    return handle(environment, response);
  }

  private byte[] handle(TimestampEnvironment environment, HttpResponse<byte[]> response) {
    int status = response.statusCode();
    if (status >= 200 && status < 300) {
      return response.body();
    }
    if (status >= 300 && status < 400) {
      throw new TimestampUnavailableException(environment, Reason.REDIRECT);
    }
    if (status == 429 || status == 503) {
      throw new TimestampUnavailableException(
          environment,
          Reason.HTTP_STATUS,
          retryAfter(response.headers().firstValue("Retry-After").orElse(null)));
    }
    if (status >= 400 && status < 500) {
      throw new TimestampRejectedException(
          environment, TimestampRejectedException.Reason.HTTP_STATUS);
    }
    throw new TimestampUnavailableException(environment, Reason.HTTP_STATUS);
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

  private static Reason classify(@Nullable Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ResponseTooLargeException) {
        return Reason.RESPONSE_TOO_LARGE;
      }
      if (cause instanceof HttpConnectTimeoutException) {
        return Reason.CONNECT_TIMEOUT;
      }
      if (cause instanceof HttpTimeoutException) {
        return Reason.READ_TIMEOUT;
      }
      if (cause instanceof ConnectException) {
        return Reason.CONNECTION_FAILED;
      }
    }
    return Reason.CONNECTION_FAILED;
  }

  private BodySubscriber<byte[]> bodySubscriber(ResponseInfo info) {
    int status = info.statusCode();
    if (status < 200 || status >= 300) {
      // O corpo de erro não interessa: lê no máximo o limite e descarta.
      return new LimitedBodySubscriber(maxResponseSize, true);
    }
    long declared = info.headers().firstValueAsLong("Content-Length").orElse(-1);
    if (declared > maxResponseSize) {
      return new LimitedBodySubscriber(-1, false);
    }
    return new LimitedBodySubscriber(maxResponseSize, false);
  }

  @Override
  public void close() {
    client.close();
  }

  /** Corpo maior que o limite. Só circula dentro deste cliente. */
  static final class ResponseTooLargeException extends IOException {
    private static final long serialVersionUID = 1L;

    ResponseTooLargeException() {
      super("response too large");
    }
  }

  /**
   * Junta o corpo até o limite. Com limite negativo, cancela logo na inscrição. No modo de
   * descarte, o corpo de erro é lido até o limite e jogado fora.
   */
  private static final class LimitedBodySubscriber implements BodySubscriber<byte[]> {

    private final long limit;
    private final boolean discard;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private long received;
    private Flow.@Nullable Subscription subscription;

    LimitedBodySubscriber(long limit, boolean discard) {
      this.limit = limit;
      this.discard = discard;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return result;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      if (limit < 0) {
        subscription.cancel();
        result.completeExceptionally(new ResponseTooLargeException());
        return;
      }
      subscription.request(1);
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
      Flow.Subscription current = subscription;
      if (current == null || result.isDone()) {
        return;
      }
      for (ByteBuffer buffer : buffers) {
        received += buffer.remaining();
        if (received > limit) {
          current.cancel();
          if (discard) {
            result.complete(new byte[0]);
          } else {
            result.completeExceptionally(new ResponseTooLargeException());
          }
          return;
        }
        if (!discard) {
          byte[] chunk = new byte[buffer.remaining()];
          buffer.get(chunk);
          body.writeBytes(chunk);
        }
      }
      current.request(1);
    }

    @Override
    public void onError(Throwable failure) {
      result.completeExceptionally(failure);
    }

    @Override
    public void onComplete() {
      result.complete(discard ? new byte[0] : body.toByteArray());
    }
  }
}
