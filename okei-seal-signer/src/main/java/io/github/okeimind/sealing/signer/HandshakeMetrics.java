package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import java.lang.management.ManagementFactory;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import javax.management.JMException;
import javax.management.ObjectName;

/**
 * Contadores no JMX da JVM, um por ambiente e motivo. Os dois rótulos são de lista fechada: nenhum
 * depende do que veio pela rede.
 */
final class HandshakeMetrics {

  private static final Map<SealEnvironment, Map<HandshakeRefusal, LongAdder>> COUNTERS = register();

  private HandshakeMetrics() {}

  static LongAdder counter(SealEnvironment environment, HandshakeRefusal reason) {
    return COUNTERS.get(environment).get(reason);
  }

  private static Map<SealEnvironment, Map<HandshakeRefusal, LongAdder>> register() {
    Map<SealEnvironment, Map<HandshakeRefusal, LongAdder>> counters =
        new EnumMap<>(SealEnvironment.class);
    for (SealEnvironment environment : SealEnvironment.values()) {
      Map<HandshakeRefusal, LongAdder> reasons = new EnumMap<>(HandshakeRefusal.class);
      for (HandshakeRefusal reason : HandshakeRefusal.values()) {
        LongAdder counter = new LongAdder();
        RefusedHandshakesMXBean bean = counter::sum;
        try {
          ManagementFactory.getPlatformMBeanServer().registerMBean(bean, name(environment, reason));
        } catch (JMException e) {
          throw new IllegalStateException("the handshake counters could not be registered");
        }
        reasons.put(reason, counter);
      }
      counters.put(environment, reasons);
    }
    return counters;
  }

  private static ObjectName name(SealEnvironment environment, HandshakeRefusal reason)
      throws JMException {
    return new ObjectName(
        SignerEvents.LOGGER_NAME
            + ":type=RefusedHandshakes,environment="
            + environment.id()
            + ",reason="
            + reason);
  }
}
