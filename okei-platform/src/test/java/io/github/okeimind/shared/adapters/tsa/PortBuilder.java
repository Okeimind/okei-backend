package io.github.okeimind.shared.adapters.tsa;

import io.github.okeimind.shared.TimestampEnvironment;
import io.github.okeimind.shared.outbound.HostLookup;
import io.github.okeimind.shared.outbound.OutboundClients;
import io.github.okeimind.shared.outbound.TestOutbound;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.springframework.util.unit.DataSize;

/** Monta a porta dos testes, no ambiente de teste e com o TLS das espiãs. */
final class PortBuilder {

  private final Clock clock;
  private TsaProperties.@Nullable Endpoint production;
  private TsaProperties.@Nullable Endpoint sandbox;
  private Duration maxSkew = Duration.ofMinutes(5);
  private Duration connectTimeout = Duration.ofSeconds(5);
  private Duration readTimeout = Duration.ofSeconds(10);
  private int lookups = 32;
  private int connections = 128;
  private DataSize maxResponseSize = DataSize.ofKilobytes(256);
  private Duration maxRetryAfter = Duration.ofMinutes(10);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private boolean localOrTest = true;
  private HostLookup resolver = HostLookup.system();
  private @Nullable Predicate<InetAddress> approvedAddress;

  private PortBuilder(Clock clock) {
    this.clock = clock;
  }

  static PortBuilder with(Clock clock) {
    return new PortBuilder(clock);
  }

  static TsaProperties.Endpoint endpoint(URI url, String... anchors) {
    return new TsaProperties.Endpoint(url.toString(), List.of(anchors), null, null, null);
  }

  static TsaProperties.Endpoint withCredentials(
      URI url, String username, String password, String anchor) {
    return new TsaProperties.Endpoint(url.toString(), List.of(anchor), username, password, null);
  }

  PortBuilder environment(TimestampEnvironment environment, TsaProperties.Endpoint endpoint) {
    if (environment == TimestampEnvironment.PRODUCTION) {
      production = endpoint;
    } else {
      sandbox = endpoint;
    }
    return this;
  }

  PortBuilder production(URI url, String anchor) {
    return environment(TimestampEnvironment.PRODUCTION, endpoint(url, anchor));
  }

  PortBuilder sandbox(URI url, String anchor) {
    return environment(TimestampEnvironment.SANDBOX, endpoint(url, anchor));
  }

  PortBuilder maxSkew(Duration value) {
    maxSkew = value;
    return this;
  }

  PortBuilder capacity(int maxLookups, int maxConnections) {
    lookups = maxLookups;
    connections = maxConnections;
    return this;
  }

  PortBuilder connectTimeout(Duration value) {
    connectTimeout = value;
    return this;
  }

  PortBuilder readTimeout(Duration value) {
    readTimeout = value;
    return this;
  }

  PortBuilder maxResponseSize(DataSize value) {
    maxResponseSize = value;
    return this;
  }

  PortBuilder maxRetryAfter(Duration value) {
    maxRetryAfter = value;
    return this;
  }

  /** Liga a guarda de fora de local e teste: só https e endereço público. */
  PortBuilder outsideLocalAndTest() {
    localOrTest = false;
    return this;
  }

  PortBuilder resolver(HostLookup value) {
    resolver = value;
    return this;
  }

  PortBuilder approvedAddress(Predicate<InetAddress> value) {
    approvedAddress = value;
    return this;
  }

  SimpleMeterRegistry registry() {
    return registry;
  }

  TsaProperties properties() {
    return new TsaProperties(
        maxSkew,
        connectTimeout,
        readTimeout,
        lookups,
        connections,
        maxResponseSize,
        maxRetryAfter,
        production,
        sandbox);
  }

  TsaTimestampAdapter build() {
    return TsaTimestampAdapter.create(properties(), clock, registry, outbound());
  }

  OutboundClients outbound() {
    TestOutbound outbound =
        localOrTest ? TestOutbound.localMode() : TestOutbound.outsideLocalMode();
    if (approvedAddress != null) {
      outbound.policy(approvedAddress);
    }
    return outbound.lookup(resolver).tls(TestTls.get().client).build();
  }
}
