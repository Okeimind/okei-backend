package io.github.okeimind.notifications.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.okeimind.notifications.Accepted;
import io.github.okeimind.notifications.NotificationChannel;
import io.github.okeimind.notifications.NotificationContentSource;
import io.github.okeimind.notifications.NotificationPort;
import io.github.okeimind.notifications.NotificationProvider;
import io.github.okeimind.notifications.NotificationRejectedException;
import io.github.okeimind.notifications.NotificationRequest;
import io.github.okeimind.notifications.NotificationStatus;
import io.github.okeimind.notifications.NotificationTestData;
import io.github.okeimind.notifications.NotificationType;
import io.github.okeimind.notifications.NotificationUnavailableException;
import io.github.okeimind.notifications.PreparedNotification;
import io.github.okeimind.notifications.RecordedNotification;
import io.github.okeimind.notifications.internal.NotificationRepository.DuplicateMessageException;
import io.github.okeimind.notifications.internal.OtpSendHandler.SendResult;
import io.github.okeimind.ops.EphemeralValue;
import io.github.okeimind.ops.Job;
import io.github.okeimind.ops.JobPayload;
import io.github.okeimind.ops.JobTenant;
import io.github.okeimind.ops.PermanentJobFailureException;
import io.github.okeimind.shared.UuidV7Generator;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

/** As três fases do envio, com a porta, a fonte e o banco simulados. */
class OtpSendHandlerTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC);
  private static final int MAX_ATTEMPTS = 3;

  private final NotificationPort email = port(NotificationChannel.EMAIL, Duration.ofSeconds(7));
  private final NotificationPort sms = port(NotificationChannel.SMS, Duration.ofSeconds(9));
  private final NotificationContentSource source = mock(NotificationContentSource.class);
  private final NotificationRepository notifications = mock(NotificationRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private OtpSendHandler handler;

  @BeforeEach
  void create() {
    when(source.type()).thenReturn(NotificationType.OTP);
    when(source.maxAttempts()).thenReturn(MAX_ATTEMPTS);
    handler = handler(List.of(email, sms));
  }

  private OtpSendHandler handler(List<NotificationPort> ports) {
    return new OtpSendHandler(
        ports,
        source,
        notifications,
        new NotificationMetrics(registry),
        new UuidV7Generator(CLOCK),
        CLOCK);
  }

  private static NotificationPort port(NotificationChannel channel, Duration deadline) {
    NotificationPort port = mock(NotificationPort.class);
    when(port.channel()).thenReturn(channel);
    when(port.provider()).thenReturn(NotificationProvider.LOCAL_SINK);
    when(port.deadline()).thenReturn(deadline);
    return port;
  }

  private NotificationPort portOf(NotificationChannel channel) {
    return channel == NotificationChannel.EMAIL ? email : sms;
  }

  private NotificationPort otherThan(NotificationChannel channel) {
    return channel == NotificationChannel.EMAIL ? sms : email;
  }

  private static Job job(int attempt) {
    return new Job(
        UUID.randomUUID(),
        "notifications.send_otp",
        new JobTenant(UUID.randomUUID(), UUID.randomUUID(), "production"),
        JobPayload.empty(),
        attempt);
  }

  private static PreparedNotification prepared(NotificationChannel channel) {
    return new PreparedNotification(
        UUID.randomUUID(), NotificationTestData.to(channel, NotificationTestData.code()));
  }

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void acceptedMessageIsRecordedAsSentWithTheIdOfTheProvider(NotificationChannel channel) {
    Job job = job(1);
    PreparedNotification prepared = prepared(channel);
    when(source.prepare(job)).thenReturn(prepared);
    when(portOf(channel).send(prepared.request())).thenReturn(new Accepted("message-1"));

    EphemeralValue<PreparedNotification> value = handler.prepare(job);
    SendResult result = handler.call(job, value);
    verifyNoInteractions(notifications);
    handler.apply(job, value, result);

    RecordedNotification recorded =
        recorded(job, prepared, NotificationStatus.SENT, "message-1", channel);
    InOrder order = inOrder(notifications, source);
    order.verify(notifications).insert(any(), any(), any(), any());
    order.verify(source).recorded(job, recorded);
    assertThat(count(channel, "accepted")).isEqualTo(1);
    verify(otherThan(channel), never()).send(any());
  }

  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void refusedDestinationIsRecordedAsFailedAndTheJobEnds(NotificationChannel channel) {
    Job job = job(1);
    PreparedNotification prepared = prepared(channel);
    when(portOf(channel).send(prepared.request())).thenThrow(new NotificationRejectedException());
    EphemeralValue<PreparedNotification> value = EphemeralValue.of(prepared);

    handler.apply(job, value, handler.call(job, value));

    recorded(job, prepared, NotificationStatus.FAILED, null, channel);
    assertThat(count(channel, "rejected")).isEqualTo(1);
    verify(otherThan(channel), never()).send(any());
  }

  /** Nada é gravado, a exceção sobe para o job repetir, e o outro canal não recebe a mensagem. */
  @ParameterizedTest
  @EnumSource(NotificationChannel.class)
  void unavailableProviderRepeatsTheJobAndNeverUsesTheOtherChannel(NotificationChannel channel) {
    PreparedNotification prepared = prepared(channel);
    when(portOf(channel).send(prepared.request()))
        .thenThrow(new NotificationUnavailableException());

    assertThatThrownBy(() -> handler.call(job(1), EphemeralValue.of(prepared)))
        .isExactlyInstanceOf(NotificationUnavailableException.class);

    assertThat(count(channel, "unavailable")).isEqualTo(1);
    verifyNoInteractions(notifications);
    verify(source, never()).recorded(any(), any());
    verify(otherThan(channel), never()).send(any());
  }

  @Test
  void theLastAttemptPreparesAndTheNextOneFailsWithoutPreparing() {
    Job last = job(MAX_ATTEMPTS);
    when(source.prepare(last)).thenReturn(prepared(NotificationChannel.SMS));
    assertThat(handler.prepare(last)).isNotNull();

    Job beyond = job(MAX_ATTEMPTS + 1);
    assertThatThrownBy(() -> handler.prepare(beyond))
        .isInstanceOf(PermanentJobFailureException.class)
        .hasCauseExactlyInstanceOf(OtpSendHandler.SendAttemptsExhaustedException.class);
    verify(source, never()).prepare(beyond);
  }

  /** A mensagem já saiu: o job falha na hora, sem outro envio, e o identificador não aparece. */
  @Test
  void repeatedProviderIdFailsTheJobAtOnceWithoutTheId() {
    doThrow(new DuplicateMessageException()).when(notifications).insert(any(), any(), any(), any());
    EphemeralValue<PreparedNotification> value =
        EphemeralValue.of(prepared(NotificationChannel.EMAIL));
    var result = new SendResult(NotificationProvider.LOCAL_SINK, "sentinel-id");

    Throwable failure = catchThrowable(() -> handler.apply(job(1), value, result));

    assertThat(failure)
        .isInstanceOf(PermanentJobFailureException.class)
        .hasCauseExactlyInstanceOf(DuplicateMessageException.class)
        .hasMessageNotContaining("sentinel-id");
    assertThat(failure.getCause()).hasMessage(null).hasNoCause().hasNoSuppressedExceptions();
    verify(source, never()).recorded(any(), any());
  }

  @Test
  void theCallDeadlineIsTheLongestOfThePorts() {
    assertThat(handler.callDeadline()).isEqualTo(Duration.ofSeconds(9));
    assertThat(handler.applyDeadline()).isEqualTo(Duration.ofSeconds(5));
    assertThat(handler.type()).isEqualTo("notifications.send_otp");
  }

  @Test
  void twoPortsForAChannelOrNoneAreRefused() {
    assertThatThrownBy(() -> handler(List.of(email, sms, email)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("two notification ports for channel email");
    assertThatThrownBy(() -> handler(List.of(sms)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("no notification port for channel email");
  }

  @Test
  void theMetricHasOnlyTheTwoLabelsWithTheFixedValues() {
    assertThat(registry.getMeters())
        .extracting(Meter::getId)
        .allSatisfy(id -> assertThat(id.getName()).isEqualTo("okei.notifications.sent"))
        .extracting(id -> id.getTags().toString())
        .containsExactlyInAnyOrder(
            "[tag(channel=email), tag(result=accepted)]",
            "[tag(channel=email), tag(result=rejected)]",
            "[tag(channel=email), tag(result=unavailable)]",
            "[tag(channel=sms), tag(result=accepted)]",
            "[tag(channel=sms), tag(result=rejected)]",
            "[tag(channel=sms), tag(result=unavailable)]");
  }

  @Test
  void theValuesBetweenPhasesShowNothing() {
    PreparedNotification prepared = prepared(NotificationChannel.SMS);

    assertThat(prepared).hasToString("PreparedNotification[hidden]");
    assertThat(EphemeralValue.of(prepared)).hasToString("EphemeralValue[hidden]");
    assertThat(new SendResult(NotificationProvider.LOCAL_SINK, "sentinel-id"))
        .hasToString("SendResult[accepted=true]");
  }

  private RecordedNotification recorded(
      Job job,
      PreparedNotification prepared,
      NotificationStatus status,
      @org.jspecify.annotations.Nullable String messageId,
      NotificationChannel channel) {
    NotificationRequest request = prepared.request();
    ArgumentCaptor<RecordedNotification> row = ArgumentCaptor.forClass(RecordedNotification.class);
    verify(notifications)
        .insert(
            org.mockito.ArgumentMatchers.eq(job.tenant()),
            row.capture(),
            org.mockito.ArgumentMatchers.eq(NotificationProvider.LOCAL_SINK),
            org.mockito.ArgumentMatchers.eq(messageId));
    RecordedNotification notification = row.getValue();
    assertThat(notification.signerId()).isEqualTo(prepared.signerId());
    assertThat(notification.channel()).isEqualTo(channel);
    assertThat(notification.type()).isEqualTo(NotificationType.OTP);
    assertThat(notification.maskedDestination()).isEqualTo(request.destination().masked());
    assertThat(notification.status()).isEqualTo(status);
    assertThat(notification.statusAt()).isEqualTo(CLOCK.instant());
    assertThat(notification.toString())
        .doesNotContain(request.destination().masked(), request.destination().reveal());
    verify(source).recorded(job, notification);
    return notification;
  }

  private double count(NotificationChannel channel, String result) {
    return registry
        .get("okei.notifications.sent")
        .tags("channel", channel.value(), "result", result)
        .counter()
        .count();
  }
}
