package archfixtures.statepurity.envelopes.state;

import archfixtures.statepurity.shared.DomainError;
import java.util.Map;
import java.util.Set;

public class PureMachine {

  private final Map<String, Set<String>> table = Map.of("a", Set.of("b"));

  public void require(String from, String to) {
    if (!table.getOrDefault(from, Set.of()).contains(to)) {
      throw new DomainError("invalid");
    }
  }
}
