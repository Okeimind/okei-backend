package io.github.okeimind.testing;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports.Binding;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import org.testcontainers.core.CreateContainerCmdModifier;

/**
 * Publica as portas de todo contêiner dos testes só em {@code 127.0.0.1}, cada uma numa porta livre
 * nesse endereço. O Testcontainers carrega esta classe pelo {@code ServiceLoader} e a chama a cada
 * criação de contêiner, com a lista final de portas, inclusive na do Ryuk.
 *
 * <p>Sem isso, o Docker publica em todas as interfaces e pode escolher uma porta que outro programa
 * já ocupa em {@code 127.0.0.1}. No macOS os dois convivem, e quem responde ao teste é o outro. A
 * porta é escolhida aqui, e não pelo Docker, porque no Docker Desktop ele roda numa máquina virtual
 * e não vê as portas ocupadas do computador.
 *
 * <p>A porta fica solta entre a escolha e a abertura pelo Docker. Se outro programa a tomar nesse
 * intervalo, o contêiner não sobe, e o {@link TakenPortRetry} tenta com outra. O Ryuk não tem nova
 * tentativa: nele, a porta tomada reprova o teste.
 */
public final class LoopbackPorts implements CreateContainerCmdModifier {

  static final String ADDRESS = "127.0.0.1";

  @Override
  public CreateContainerCmd modify(CreateContainerCmd command) {
    HostConfig host = command.getHostConfig();
    if (host != null && host.getPortBindings() != null) {
      host.withPortBindings(onLoopback(host.getPortBindings().getBindings().keySet()));
    }
    return command;
  }

  /** As portas ficam abertas até a última ser escolhida, para nenhuma se repetir. */
  private static List<PortBinding> onLoopback(Iterable<ExposedPort> exposed) {
    List<PortBinding> bindings = new ArrayList<>();
    List<ServerSocket> held = new ArrayList<>();
    try {
      for (ExposedPort port : exposed) {
        ServerSocket socket = new ServerSocket();
        held.add(socket);
        socket.setReuseAddress(false);
        socket.bind(new InetSocketAddress(ADDRESS, 0));
        bindings.add(new PortBinding(Binding.bindIpAndPort(ADDRESS, socket.getLocalPort()), port));
      }
      return bindings;
    } catch (IOException e) {
      throw new UncheckedIOException("no free port on " + ADDRESS + " for the container", e);
    } finally {
      held.forEach(LoopbackPorts::close);
    }
  }

  private static void close(ServerSocket socket) {
    try {
      socket.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
