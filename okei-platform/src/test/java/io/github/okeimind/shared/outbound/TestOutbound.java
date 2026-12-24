package io.github.okeimind.shared.outbound;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.util.unit.DataSize;

/**
 * Monta os clientes de saída dos testes. Sem outra indicação, vale o que vale numa implantação: só
 * endereço público, só a porta 443 e os limites padrão. Nenhum teste consulta DNS nem abre conexão
 * para fora da máquina: quem precisa de um destino "público" troca a política ou a consulta.
 */
public final class TestOutbound {

  /** Nome de documentação que a consulta fixa resolve para um endereço público, sem tráfego. */
  public static final String PUBLIC_HOST = "tsa.example.com";

  private static final HostLookup FIXED =
      host -> {
        if (host.equals(PUBLIC_HOST)) {
          return List.of(address("93.184.216.34"));
        }
        throw new UnknownHostException("unknown");
      };

  private boolean localMode;
  private boolean loopback;
  private HostLookup lookup =
      host -> {
        throw new UnknownHostException("unknown");
      };
  private @Nullable Predicate<InetAddress> policy;
  private HostRule hosts = HostRule.any();
  private @Nullable SSLContext tls;
  private MeterRegistry registry = new SimpleMeterRegistry();
  private Set<Integer> ports = Set.of(443);
  private Duration attempt = Duration.ofSeconds(10);
  private Duration connect = Duration.ofSeconds(3);
  private int lookups = 32;
  private int connections = 128;
  private DataSize maxBody = DataSize.ofKilobytes(64);

  private TestOutbound() {}

  public static TestOutbound outsideLocalMode() {
    return new TestOutbound();
  }

  /** Modo local com o loopback liberado e a resolução do sistema. */
  public static TestOutbound localMode() {
    TestOutbound outbound = new TestOutbound();
    outbound.localMode = true;
    outbound.loopback = true;
    outbound.lookup = HostLookup.system();
    return outbound;
  }

  public TestOutbound withoutLoopback() {
    loopback = false;
    return this;
  }

  public TestOutbound lookup(HostLookup value) {
    lookup = value;
    return this;
  }

  /** Troca a política de endereços. */
  public TestOutbound policy(Predicate<InetAddress> value) {
    policy = value;
    return this;
  }

  /** Trata os endereços dados como públicos, sobre a política real. */
  public TestOutbound asPublic(InetAddress... addresses) {
    List<InetAddress> extra = List.of(addresses);
    return policy(address -> extra.contains(address) || AddressPolicy.publicOnly().test(address));
  }

  public TestOutbound hosts(HostRule value) {
    hosts = value;
    return this;
  }

  public TestOutbound tls(SSLContext value) {
    tls = value;
    return this;
  }

  public TestOutbound registry(MeterRegistry value) {
    registry = value;
    return this;
  }

  public TestOutbound ports(Integer... values) {
    ports = Arrays.stream(values).collect(Collectors.toSet());
    return this;
  }

  public TestOutbound attempt(Duration value) {
    attempt = value;
    return this;
  }

  public TestOutbound connect(Duration value) {
    connect = value;
    return this;
  }

  public TestOutbound capacity(int maxLookups, int maxConnections) {
    lookups = maxLookups;
    connections = maxConnections;
    return this;
  }

  public TestOutbound maxBody(DataSize value) {
    maxBody = value;
    return this;
  }

  public OutboundClients build() {
    OutboundProperties properties =
        new OutboundProperties(
            attempt,
            connect,
            lookups,
            connections,
            maxBody,
            DataSize.ofKilobytes(16),
            100,
            2048,
            ports,
            loopback);
    Predicate<InetAddress> addresses = policy;
    if (addresses == null) {
      addresses = loopback ? AddressPolicy.publicOrLoopback() : AddressPolicy.publicOnly();
    }
    return new OutboundClients(
        properties,
        // Sem os tetos da subida, para o teste dar folga ao prazo; eles são do OutboundConfigTest.
        new OutboundRules(ports, 2048, localMode, loopback),
        lookup,
        hosts,
        addresses,
        tls == null ? systemTls() : tls,
        registry);
  }

  private static SSLContext systemTls() {
    try {
      return SSLContext.getDefault();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Endereço a partir do literal, sem consulta de nomes. */
  public static InetAddress address(String literal) {
    return InetAddress.ofLiteral(literal);
  }

  /** Consulta fixa para as aplicações de teste que sobem com a TSA fora do modo local. */
  @TestConfiguration(proxyBeanMethods = false)
  public static class FixedLookup {
    @Bean
    HostLookup fixedHostLookup() {
      return FIXED;
    }
  }

  /** Como {@link FixedLookup}, para a aplicação montada à mão. */
  public static ApplicationContextInitializer<ConfigurableApplicationContext> fixedLookup() {
    return context ->
        ((GenericApplicationContext) context).registerBean(HostLookup.class, () -> FIXED);
  }
}
