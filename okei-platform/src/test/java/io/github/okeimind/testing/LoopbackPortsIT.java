package io.github.okeimind.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports.Binding;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.db.Pitr;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.channels.ServerSocketChannel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** O contêiner de teste diante de uma porta que outro programa já ocupa em {@code 127.0.0.1}. */
class LoopbackPortsIT {

  @Test
  void aTakenPortIsReplacedAndNothingIsPublishedOutsideLoopback() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    try (ServerSocketChannel other = otherProgram();
        PostgreSQLContainer postgres = Pitr.archiving(MigratedPostgres.newContainer())) {
      int taken = port(other);
      postgres.withCreateContainerCmdModifier(command -> {
        if (attempts.incrementAndGet() == 1) {
          force(command, taken);
        }
      });

      postgres.start();

      assertThat(attempts).hasValue(2);
      assertThat(postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)).isNotEqualTo(taken);
      try (Connection connection =
          DriverManager.getConnection(
              postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
        assertThat(connection.isValid(5)).isTrue();
      }
      assertThat(published(postgres.getContainerId()))
          .hasSize(1 + Pitr.RESTORE_PORTS.length)
          .containsOnly("127.0.0.1");
      assertThat(published(ryuk())).isNotEmpty().containsOnly("127.0.0.1");
    }
  }

  @Test
  void aPortTakenOnEveryAttemptFailsSayingSo() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    try (ServerSocketChannel other = otherProgram();
        PostgreSQLContainer postgres = MigratedPostgres.newContainer()) {
      int taken = port(other);
      postgres.withCreateContainerCmdModifier(command -> {
        attempts.incrementAndGet();
        force(command, taken);
      });

      assertThatThrownBy(postgres::start)
          .isInstanceOf(ContainerStartupException.class)
          .hasMessageContaining("another program took its port on 127.0.0.1 in 3 attempts");
      assertThat(attempts).hasValue(TakenPortRetry.ATTEMPTS);
    }
  }

  /** Soquete só IPv4, como o da maioria dos programas; o do Java aceita IPv6 e IPv4. */
  private static ServerSocketChannel otherProgram() throws IOException {
    return ServerSocketChannel.open(StandardProtocolFamily.INET)
        .bind(new InetSocketAddress("127.0.0.1", 0));
  }

  private static int port(ServerSocketChannel channel) throws IOException {
    return ((InetSocketAddress) channel.getLocalAddress()).getPort();
  }

  private static void force(CreateContainerCmd command, int port) {
    Binding[] bindings =
        command
            .getHostConfig()
            .getPortBindings()
            .getBindings()
            .get(ExposedPort.tcp(PostgreSQLContainer.POSTGRESQL_PORT));
    bindings[0] = Binding.bindIpAndPort(bindings[0].getHostIp(), port);
  }

  private static String ryuk() {
    String name = "/testcontainers-ryuk-" + DockerClientFactory.SESSION_ID;
    return containers().stream()
        .filter(container -> List.of(container.getNames()).contains(name))
        .findFirst()
        .orElseThrow()
        .getId();
  }

  /** Endereços em que o Docker diz publicar as portas do contêiner. */
  private static List<String> published(String id) {
    return containers().stream()
        .filter(container -> container.getId().equals(id))
        .flatMap(container -> Arrays.stream(container.getPorts()))
        .filter(port -> port.getPublicPort() != null)
        .map(ContainerPort::getIp)
        .toList();
  }

  private static List<Container> containers() {
    return DockerClientFactory.instance().client().listContainersCmd().exec();
  }
}
