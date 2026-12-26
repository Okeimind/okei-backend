package archfixtures.testservers;

import io.github.okeimind.shared.TestEnvironments;
import java.util.Map;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** Iscas: aplicações montadas no código, cada uma com a porta escrita de um jeito. */
public class BuilderWithoutAddress {

  void argument(SpringApplicationBuilder builder, int port) {
    builder.run("--server.port=" + port);
  }

  void property(SpringApplicationBuilder builder) {
    builder.properties("server.port=0").run();
  }

  void map(SpringApplicationBuilder builder) {
    builder.properties(Map.of("server.port", "0")).run();
  }

  void onlyOneOfTwo(SpringApplicationBuilder builder) {
    builder.properties("server.port=0", TestEnvironments.LOOPBACK_ONLY).run();
    builder.properties("server.port=0").run();
  }

  /** Controle: esta tem o endereço. */
  void withAddress(SpringApplicationBuilder builder) {
    builder.properties("server.port=0", TestEnvironments.LOOPBACK_ONLY).run();
  }
}
