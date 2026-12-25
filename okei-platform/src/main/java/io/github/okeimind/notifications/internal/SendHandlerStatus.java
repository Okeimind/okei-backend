package io.github.okeimind.notifications.internal;

import io.github.okeimind.notifications.NotificationContentSource;
import io.github.okeimind.notifications.NotificationPort;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;

/**
 * Diz, na subida do papel que envia, se o tratador do envio existe. Sem ele os jobs do tipo ficam
 * pendentes na fila: sai um aviso com o tipo e o que falta, sem valor de propriedade, e o gauge
 * {@code okei.notifications.handler.registered}, sem rótulo, fica em 0. Com ele, fica em 1.
 */
final class SendHandlerStatus implements SmartInitializingSingleton {

  static final String REGISTERED = "okei.notifications.handler.registered";

  private static final Logger LOG = LoggerFactory.getLogger(SendHandlerStatus.class);

  private final ListableBeanFactory beans;
  private final MeterRegistry registry;

  SendHandlerStatus(ListableBeanFactory beans, MeterRegistry registry) {
    this.beans = beans;
    this.registry = registry;
  }

  @Override
  public void afterSingletonsInstantiated() {
    boolean registered = exists(OtpSendHandler.class);
    Gauge.builder(REGISTERED, () -> registered ? 1 : 0)
        .description("Tratador do envio de notificações registrado (1) ou ausente (0)")
        .register(registry);
    if (!registered) {
      LOG.warn(
          "no handler for job type {}, its jobs stay in the queue; missing: {}",
          OtpSendHandler.TYPE,
          String.join(", ", missing()));
    }
  }

  private List<String> missing() {
    List<String> missing = new ArrayList<>();
    if (!exists(NotificationPort.class)) {
      missing.add("notification port");
    }
    if (!exists(NotificationContentSource.class)) {
      missing.add("content source");
    }
    return missing.isEmpty() ? List.of("handler registration") : missing;
  }

  private boolean exists(Class<?> type) {
    return beans.getBeanNamesForType(type).length > 0;
  }
}
