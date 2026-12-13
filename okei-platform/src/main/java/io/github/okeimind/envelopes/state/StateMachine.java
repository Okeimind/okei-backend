package io.github.okeimind.envelopes.state;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Tabela de transições de uma máquina de estado. Um par está na tabela ou é recusado; o mesmo
 * estado de origem e destino não é transição.
 *
 * @param <S> enumeração dos estados
 */
public final class StateMachine<S extends Enum<S>> {

  private final String name;
  private final Class<S> type;
  private final Map<S, Set<S>> transitions;

  StateMachine(String name, Class<S> type, Map<S, Set<S>> table) {
    this.name = Objects.requireNonNull(name, "name");
    this.type = Objects.requireNonNull(type, "type");
    Map<S, Set<S>> copy = new EnumMap<>(type);
    for (S state : type.getEnumConstants()) {
      Set<S> targets = table.get(state);
      copy.put(
          state,
          Collections.unmodifiableSet(
              targets == null || targets.isEmpty()
                  ? EnumSet.noneOf(type)
                  : EnumSet.copyOf(targets)));
    }
    this.transitions = Collections.unmodifiableMap(copy);
  }

  /** Nome da máquina, igual ao nome da tabela do banco. */
  public String name() {
    return name;
  }

  /** Enumeração dos estados. */
  public Class<S> type() {
    return type;
  }

  /** Se a tabela tem a transição de {@code from} para {@code to}. */
  public boolean allows(S from, S to) {
    return transitions
        .get(Objects.requireNonNull(from, "from"))
        .contains(Objects.requireNonNull(to, "to"));
  }

  /**
   * Confere a transição antes da gravação.
   *
   * @throws InvalidStateTransitionException se a tabela não tem a transição
   */
  public void requireAllowed(S from, S to) {
    if (!allows(from, to)) {
      throw new InvalidStateTransitionException(name, from.name(), to.name());
    }
  }

  /** Destinos permitidos a partir de {@code from}; vazio no estado terminal. */
  public Set<S> targets(S from) {
    return transitions.get(Objects.requireNonNull(from, "from"));
  }

  /** Estado sem saída. */
  public boolean isTerminal(S state) {
    return targets(state).isEmpty();
  }
}
