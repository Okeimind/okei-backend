package io.github.okeimind.shared.outbound;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/** Consulta de nomes da saída. É um bean só nos papéis com egress; os testes a trocam. */
@FunctionalInterface
public interface HostLookup {

  /** Todos os endereços do nome, na ordem de uso. */
  List<InetAddress> resolve(String host) throws UnknownHostException;

  /** A resolução do sistema. */
  static HostLookup system() {
    return host -> List.of(InetAddress.getAllByName(host));
  }
}
