package io.github.okeimind.api.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Teto de aninhamento da leitura estrita. O parser só recusa o nível de cima do teto depois que a
 * leitura desceu uma chamada recursiva por nível, então o teto vale só se a leitura no teto couber
 * na pilha da thread que atende a requisição. A pilha padrão de uma thread é de 1 MiB no Linux
 * x86_64 e de 2 MiB no macOS aarch64; o teste lê numa thread de 512 KiB, para reprovar igual nas
 * duas plataformas e deixar a outra metade da pilha para a cadeia de filtros.
 */
class StrictJsonNestingTest {

  /** Metade da pilha padrão de uma thread no Linux x86_64. */
  private static final long HALF_OF_THE_LINUX_STACK = 512L * 1024;

  private static final StrictJson STRICT = StrictJson.of(JsonMapper.builder().build(), 262_144, 20);

  private static final JavaType MAP =
      STRICT.mapper().getTypeFactory().constructMapType(Map.class, String.class, Object.class);

  @Test
  void theParserCarriesTheCeiling() {
    assertThat(STRICT.streamReadConstraints().getMaxNestingDepth())
        .isEqualTo(StrictJson.MAX_NESTING_DEPTH);
  }

  @Test
  void bodyAtTheCeilingIsReadWithinHalfOfTheLinuxThreadStack() {
    for (String body : bodies(StrictJson.MAX_NESTING_DEPTH)) {
      Throwable failure = readOnASmallStack(body);

      assertThat(failure).as("reading %s levels", StrictJson.MAX_NESTING_DEPTH).isNull();
    }
  }

  @Test
  void oneLevelAboveTheCeilingIsRefusedByTheParser() {
    for (String body : bodies(StrictJson.MAX_NESTING_DEPTH + 1)) {
      assertThatThrownBy(() -> read(body))
          .isInstanceOf(StreamConstraintsException.class)
          .hasMessageContaining("Document nesting depth (" + (StrictJson.MAX_NESTING_DEPTH + 1));
    }
  }

  /** A leitura do corpo já decodificado usa outro parser, com o mesmo teto. */
  @Test
  void ceilingAlsoHoldsWhenTheBodyIsReadAsText() {
    for (String body : bodies(StrictJson.MAX_NESTING_DEPTH)) {
      assertThat(STRICT.<Object>read(MAP, new StringReader(body))).isNotNull();
    }
    for (String body : bodies(StrictJson.MAX_NESTING_DEPTH + 1)) {
      assertThatThrownBy(() -> STRICT.read(MAP, new StringReader(body)))
          .isInstanceOf(StreamConstraintsException.class);
    }
  }

  /**
   * Corpos com {@code depth} níveis: só objetos, objeto com listas dentro e objetos e listas
   * alternados.
   */
  private static List<String> bodies(int depth) {
    String objects = "{\"a\":".repeat(depth) + "1" + "}".repeat(depth);
    String lists = "{\"a\":" + "[".repeat(depth - 1) + "1" + "]".repeat(depth - 1) + "}";
    StringBuilder open = new StringBuilder();
    StringBuilder close = new StringBuilder();
    for (int level = 0; level < depth; level++) {
      boolean object = level % 2 == 0;
      open.append(object ? "{\"a\":" : "[");
      close.insert(0, object ? "}" : "]");
    }
    String alternating = open + "1" + close;
    return List.of(objects, lists, alternating);
  }

  private static Object read(String body) {
    return STRICT.read(MAP, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
  }

  /** Lê o corpo numa thread com metade da pilha do Linux e devolve a falha, ou nulo. */
  private static Throwable readOnASmallStack(String body) {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread thread =
        new Thread(
            null,
            () -> {
              try {
                read(body);
              } catch (Throwable e) {
                failure.set(e);
              }
            },
            "strict-json-nesting",
            HALF_OF_THE_LINUX_STACK);
    thread.start();
    try {
      thread.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while reading", e);
    }
    return failure.get();
  }
}
