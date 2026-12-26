package io.github.okeimind.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports.Binding;
import java.util.Arrays;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.ContainerLaunchException;
import org.testcontainers.core.CreateContainerCmdModifier;

/** Endereço e porta dos contêineres de teste, e a nova tentativa quando a porta foi tomada. */
class LoopbackPortsTest {

  @Test
  void everyPortOfAContainerIsPublishedOnlyOnLoopback() {
    List<ExposedPort> exposed =
        IntStream.rangeClosed(5432, 5436).mapToObj(ExposedPort::tcp).toList();
    HostConfig host =
        HostConfig.newHostConfig()
            .withPortBindings(
                exposed.stream().map(port -> new PortBinding(Binding.empty(), port)).toList());
    CreateContainerCmd command = mock(CreateContainerCmd.class);
    when(command.getHostConfig()).thenReturn(host);

    // Do mesmo jeito que o Testcontainers acha os modificadores.
    for (CreateContainerCmdModifier modifier :
        ServiceLoader.load(CreateContainerCmdModifier.class)) {
      assertThat(modifier.modify(command)).isSameAs(command);
    }

    assertThat(host.getPortBindings().getBindings()).containsOnlyKeys(exposed);
    List<Binding> published =
        host.getPortBindings().getBindings().values().stream().flatMap(Arrays::stream).toList();
    assertThat(published).extracting(Binding::getHostIp).containsOnly("127.0.0.1");
    assertThat(published)
        .extracting(binding -> Integer.parseInt(binding.getHostPortSpec()))
        .hasSize(5)
        .doesNotHaveDuplicates()
        .allMatch(port -> port > 0);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // Textos dados pelo Docker 29.7, com a identificação trocada.
        // Docker Desktop no macOS, porta ocupada por um programa do computador.
        "ports are not available: exposing port TCP 127.0.0.1:50000 -> 127.0.0.1:0:"
            + " listen tcp4 127.0.0.1:50000: bind: address already in use",
        // Porta ocupada na mesma máquina Linux em que o Docker roda, como no CI.
        "failed to set up container networking: driver failed programming external connectivity on"
            + " endpoint test: failed to bind host port 127.0.0.1:50000/tcp: address already in use",
        // Porta ocupada por outro contêiner.
        "failed to set up container networking: driver failed programming external connectivity on"
            + " endpoint test: Bind for 127.0.0.1:50000 failed: port is already allocated"
      })
  void aPortTakenByAnotherProgramIsTriedAgainWithALimit(String refusal) {
    AtomicInteger attempts = new AtomicInteger();

    TakenPortRetry.start(
        "test",
        () -> {
          if (attempts.incrementAndGet() < TakenPortRetry.ATTEMPTS) {
            throw notStarted(new InternalServerErrorException(refusal));
          }
        });
    assertThat(attempts).hasValue(3);

    attempts.set(0);
    assertThatThrownBy(() ->
            TakenPortRetry.start(
                "test",
                () -> {
                  attempts.incrementAndGet();
                  throw notStarted(new InternalServerErrorException(refusal));
                }))
        .isInstanceOf(ContainerStartupException.class)
        .hasMessage(
            "container test did not start: another program took its port on 127.0.0.1 in 3 attempts")
        .hasStackTraceContaining(refusal);
    assertThat(attempts).hasValue(3);
  }

  @Test
  void anyOtherStartFailureIsNotTriedAgain() {
    for (RuntimeException cause :
        List.of(
            new NotFoundException("No such image: test"),
            new InternalServerErrorException(
                "ports are not available: exposing port TCP 127.0.0.1:80 -> 127.0.0.1:0:"
                    + " listen tcp4 127.0.0.1:80: bind: permission denied"),
            new InternalServerErrorException(
                "failed to create task for container: exec: \"test\": not found"),
            // O texto veio do programa de dentro do contêiner, e não do Docker.
            new IllegalStateException("could not bind: address already in use"))) {
      AtomicInteger attempts = new AtomicInteger();
      RuntimeException failure = notStarted(cause);

      assertThatThrownBy(() ->
              TakenPortRetry.start(
                  "test",
                  () -> {
                    attempts.incrementAndGet();
                    throw failure;
                  }))
          .isSameAs(failure);
      assertThat(attempts).as(cause.getMessage()).hasValue(1);
    }
  }

  private static RuntimeException notStarted(RuntimeException cause) {
    return new ContainerLaunchException(
        "Container startup failed for image test",
        new ContainerLaunchException("Could not create/start container", cause));
  }
}
