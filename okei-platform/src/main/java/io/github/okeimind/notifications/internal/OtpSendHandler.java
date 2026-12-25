package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.Accepted;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationContentSource;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.notifications.NotificationRejectedException;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationStatus;
import io.github.okeimind.notifications.NotificationType;
import io.github.okeimind.notifications.NotificationUnavailableException;
import io.github.okeimind.notifications.PreparedNotification;
import io.github.okeimind.notifications.RecordedNotification;
import io.github.okeimind.notifications.internal.NotificationMetrics.Result;
import io.github.okeimind.notifications.internal.NotificationRepository.DuplicateMessageException;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.ops.PhasedJobHandler;
import io.github.okeimind.shared.UuidV7Generator;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Envio do código de uso único, em três fases: a fonte monta a mensagem na primeira, a porta a
 * entrega na segunda, sem transação nem conexão, e a terceira grava a notificação com o aceite ou a
 * recusa, na mesma transação em que a fonte grava o que acompanha o resultado.
 *
 * <p>Provedor indisponível repete o job e não grava notificação. A mensagem nunca vai por outro
 * canal. O log traz o id da notificação, o canal, o tipo, o estado, o adaptador e a classe da
 * falha.
 */
final class OtpSendHandler
    implements PhasedJobHandler<PreparedNotification, OtpSendHandler.SendResult> {

  static final String TYPE = "notifications.send_otp";

  private static final Logger LOG = LoggerFactory.getLogger(OtpSendHandler.class);

  private static final Duration APPLY_DEADLINE = Duration.ofSeconds(5);

  private final Map<NotificationChannel, NotificationPort> ports =
      new EnumMap<>(NotificationChannel.class);
  private final NotificationContentSource source;
  private final NotificationRepository notifications;
  private final NotificationMetrics metrics;
  private final UuidV7Generator ids;
  private final Clock clock;

  OtpSendHandler(
      Collection<NotificationPort> ports,
      NotificationContentSource source,
      NotificationRepository notifications,
      NotificationMetrics metrics,
      UuidV7Generator ids,
      Clock clock) {
    for (NotificationPort port : ports) {
      if (this.ports.put(port.channel(), port) != null) {
        throw new IllegalStateException(
            "two notification ports for channel " + port.channel().value());
      }
    }
    for (NotificationChannel channel : NotificationChannel.values()) {
      if (!this.ports.containsKey(channel)) {
        throw new IllegalStateException("no notification port for channel " + channel.value());
      }
    }
    if (source.type() != NotificationType.OTP || source.maxAttempts() < 1) {
      throw new IllegalStateException(
          "the content source must send the one-time code, with at least one attempt");
    }
    this.source = source;
    this.notifications = notifications;
    this.metrics = metrics;
    this.ids = ids;
    this.clock = clock;
  }

  /**
   * Resposta do provedor. Sem identificador, a mensagem foi recusada em definitivo.
   *
   * @param provider adaptador que respondeu
   * @param providerMessageId identificador da mensagem no provedor
   */
  record SendResult(NotificationProvider provider, @Nullable String providerMessageId) {

    @Override
    public String toString() {
      return "SendResult[accepted=" + (providerMessageId != null) + "]";
    }
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public EphemeralValue<PreparedNotification> prepare(Job job) {
    if (job.attempt() > source.maxAttempts()) {
      throw new PermanentJobFailureException(new SendAttemptsExhaustedException());
    }
    return EphemeralValue.of(source.prepare(job));
  }

  @Override
  public SendResult call(Job job, EphemeralValue<PreparedNotification> value) {
    NotificationRequest request = value.get().request();
    NotificationPort port = ports.get(request.channel());
    try {
      Accepted accepted = port.send(request);
      metrics.count(request.channel(), Result.ACCEPTED);
      return new SendResult(port.provider(), accepted.providerMessageId());
    } catch (NotificationRejectedException e) {
      metrics.count(request.channel(), Result.REJECTED);
      return new SendResult(port.provider(), null);
    } catch (NotificationUnavailableException e) {
      metrics.count(request.channel(), Result.UNAVAILABLE);
      LOG.warn(
          "notification not sent: channel {}, type {}, provider {}: {}",
          request.channel().value(),
          request.type().value(),
          port.provider().value(),
          e.getClass().getName());
      throw e;
    }
  }

  @Override
  public void apply(Job job, EphemeralValue<PreparedNotification> value, SendResult result) {
    PreparedNotification prepared = value.get();
    NotificationRequest request = prepared.request();
    var notification =
        new RecordedNotification(
            ids.next(),
            prepared.signerId(),
            request.channel(),
            request.type(),
            request.destination().masked(),
            result.providerMessageId() == null
                ? NotificationStatus.FAILED
                : NotificationStatus.SENT,
            clock.instant());
    try {
      notifications.insert(
          job.tenant(), notification, result.provider(), result.providerMessageId());
    } catch (DuplicateMessageException e) {
      // A mensagem já saiu: repetir o job mandaria outra.
      throw new PermanentJobFailureException(e);
    }
    source.recorded(job, notification);
    LOG.info(
        "notification {}: channel {}, type {}, status {}, provider {}",
        notification.id(),
        request.channel().value(),
        request.type().value(),
        notification.status().value(),
        result.provider().value());
  }

  @Override
  public Duration callDeadline() {
    return ports.values().stream()
        .map(NotificationPort::deadline)
        .max(Duration::compareTo)
        .orElseThrow();
  }

  @Override
  public Duration applyDeadline() {
    return APPLY_DEADLINE;
  }

  /** O envio passou do limite de tentativas da fonte. */
  static final class SendAttemptsExhaustedException extends RuntimeException {

    SendAttemptsExhaustedException() {
      super(null, null, false, true);
    }
  }
}
