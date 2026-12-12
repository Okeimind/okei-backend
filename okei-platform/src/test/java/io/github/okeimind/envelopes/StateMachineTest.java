package io.github.okeimind.envelopes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.envelopes.state.DocumentStatus;
import io.github.okeimind.envelopes.state.EnvelopeCascade;
import io.github.okeimind.envelopes.state.EnvelopeStatus;
import io.github.okeimind.envelopes.state.InvalidStateTransitionException;
import io.github.okeimind.envelopes.state.SignerStatus;
import io.github.okeimind.envelopes.state.SigningLinkStatus;
import io.github.okeimind.envelopes.state.StateMachine;
import io.github.okeimind.envelopes.state.StateMachines;
import io.github.okeimind.shared.ErrorStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * As quatro máquinas de estado contra a tabela de transições escrita aqui, par a par: cada origem
 * com cada destino, inclusive o mesmo estado, aceito só quando está na tabela.
 */
class StateMachineTest {

  /** Transições permitidas, por máquina, como "origem destino". Lista fixa. */
  static final List<String> ENVELOPE =
      List.of(
          "in_progress concluding",
          "in_progress refused",
          "in_progress expired",
          "in_progress canceled",
          "concluding completed");

  static final List<String> DOCUMENT =
      List.of("pending sealing", "pending no_final", "sealing completed");

  static final List<String> SIGNER =
      List.of(
          "pending viewed",
          "pending signed",
          "pending refused",
          "pending canceled",
          "viewed signed",
          "viewed refused",
          "viewed canceled");

  static final List<String> SIGNING_LINK =
      List.of(
          "active blocked",
          "active replaced",
          "active read_only",
          "active inactive",
          "blocked active",
          "blocked replaced",
          "blocked inactive",
          "read_only inactive");

  static Stream<Arguments> everyPair() {
    List<Arguments> pairs = new ArrayList<>();
    pairs(pairs, StateMachines.ENVELOPE, EnvelopeStatus.values(), ENVELOPE);
    pairs(pairs, StateMachines.DOCUMENT, DocumentStatus.values(), DOCUMENT);
    pairs(pairs, StateMachines.SIGNER, SignerStatus.values(), SIGNER);
    pairs(pairs, StateMachines.SIGNING_LINK, SigningLinkStatus.values(), SIGNING_LINK);
    return pairs.stream();
  }

  private static <S extends Enum<S>> void pairs(
      List<Arguments> pairs, StateMachine<S> machine, S[] states, List<String> allowed) {
    for (S from : states) {
      for (S to : states) {
        String pair = value(from) + " " + value(to);
        pairs.add(
            Arguments.of(machine.name() + " " + pair, machine, from, to, allowed.contains(pair)));
      }
    }
  }

  @ParameterizedTest(name = "{0}: {4}")
  @MethodSource("everyPair")
  <S extends Enum<S>> void everyPairFollowsTheFixedTable(
      String description, StateMachine<S> machine, S from, S to, boolean allowed) {
    assertThat(machine.allows(from, to)).isEqualTo(allowed);
    if (allowed) {
      machine.requireAllowed(from, to);
    } else {
      assertThatThrownBy(() -> machine.requireAllowed(from, to))
          .isInstanceOfSatisfying(
              InvalidStateTransitionException.class,
              error -> {
                assertThat(error.getMessage()).isEqualTo("Transição de estado inválida.");
                assertThat(error.code()).isEqualTo("invalid_state_transition");
                assertThat(error.status()).isEqualTo(ErrorStatus.CONFLICT);
                assertThat(error.machine()).isEqualTo(machine.name());
                assertThat(error.from()).isEqualTo(from.name());
                assertThat(error.to()).isEqualTo(to.name());
              });
    }
  }

  @Test
  void theMatrixCoversEveryPairOfEveryMachine() {
    int states = 6 * 6 + 4 * 4 + 5 * 5 + 5 * 5;
    assertThat(everyPair()).hasSize(states);
    assertThat(everyPair().filter(arguments -> (boolean) arguments.get()[4]))
        .hasSize(ENVELOPE.size() + DOCUMENT.size() + SIGNER.size() + SIGNING_LINK.size());
  }

  @Test
  void terminalStatesHaveNoExit() {
    assertThat(terminals(StateMachines.ENVELOPE, EnvelopeStatus.values()))
        .containsExactly(
            EnvelopeStatus.COMPLETED,
            EnvelopeStatus.REFUSED,
            EnvelopeStatus.EXPIRED,
            EnvelopeStatus.CANCELED);
    assertThat(terminals(StateMachines.DOCUMENT, DocumentStatus.values()))
        .containsExactly(DocumentStatus.COMPLETED, DocumentStatus.NO_FINAL);
    assertThat(terminals(StateMachines.SIGNER, SignerStatus.values()))
        .containsExactly(SignerStatus.SIGNED, SignerStatus.REFUSED, SignerStatus.CANCELED);
    assertThat(terminals(StateMachines.SIGNING_LINK, SigningLinkStatus.values()))
        .containsExactly(SigningLinkStatus.REPLACED, SigningLinkStatus.INACTIVE);
  }

  @Test
  void concludingAcceptsNeitherCancelNorExpiration() {
    assertThat(StateMachines.ENVELOPE.targets(EnvelopeStatus.CONCLUDING))
        .containsExactly(EnvelopeStatus.COMPLETED);
    assertThat(StateMachines.ENVELOPE.allows(EnvelopeStatus.CONCLUDING, EnvelopeStatus.CANCELED))
        .isFalse();
    assertThat(StateMachines.ENVELOPE.allows(EnvelopeStatus.CONCLUDING, EnvelopeStatus.EXPIRED))
        .isFalse();
  }

  @Test
  void endingWithoutConclusionCancelsUnsignedSignersAndLeavesDocumentsWithoutFinal() {
    for (EnvelopeStatus ending :
        List.of(EnvelopeStatus.REFUSED, EnvelopeStatus.EXPIRED, EnvelopeStatus.CANCELED)) {
      EnvelopeCascade cascade = StateMachines.cascadeOf(ending).orElseThrow();
      assertThat(cascade.signersFrom())
          .containsExactlyInAnyOrder(SignerStatus.PENDING, SignerStatus.VIEWED);
      assertThat(cascade.signerTarget()).isEqualTo(SignerStatus.CANCELED);
      assertThat(cascade.documentsFrom()).containsExactly(DocumentStatus.PENDING);
      assertThat(cascade.documentTarget()).isEqualTo(DocumentStatus.NO_FINAL);
      for (SignerStatus from : cascade.signersFrom()) {
        assertThat(StateMachines.SIGNER.allows(from, cascade.signerTarget())).isTrue();
      }
      for (DocumentStatus from : cascade.documentsFrom()) {
        assertThat(StateMachines.DOCUMENT.allows(from, cascade.documentTarget())).isTrue();
      }
    }
    for (EnvelopeStatus other :
        List.of(EnvelopeStatus.IN_PROGRESS, EnvelopeStatus.CONCLUDING, EnvelopeStatus.COMPLETED)) {
      assertThat(StateMachines.cascadeOf(other)).isEmpty();
    }
  }

  @Test
  void tablesCannotBeChangedFromOutside() {
    Set<EnvelopeStatus> targets = StateMachines.ENVELOPE.targets(EnvelopeStatus.IN_PROGRESS);
    assertThatThrownBy(() -> targets.add(EnvelopeStatus.COMPLETED))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  private static <S extends Enum<S>> List<S> terminals(StateMachine<S> machine, S[] states) {
    return Stream.of(states).filter(machine::isTerminal).toList();
  }

  private static String value(Enum<?> state) {
    return switch (state) {
      case EnvelopeStatus status -> status.value();
      case DocumentStatus status -> status.value();
      case SignerStatus status -> status.value();
      case SigningLinkStatus status -> status.value();
      default -> throw new IllegalArgumentException();
    };
  }
}
