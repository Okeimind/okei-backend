package io.github.okeimind.api.json;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller só de teste, em {@code /test/strict-body}, com um DTO que tem campo de texto, número,
 * booleano, objeto aninhado e lista. Guarda o último DTO recebido, para o teste conferir que o
 * corpo recusado não chega ao método.
 */
@TestComponent
@RestController
class StrictBodyTestController {

  static final AtomicReference<@Nullable Draft> RECEIVED = new AtomicReference<>();

  record Draft(
      @Nullable String name,
      @Nullable Integer count,
      @Nullable Boolean active,
      @Nullable Nested nested,
      @Nullable List<Item> items) {}

  record Nested(@Nullable String label) {}

  record Item(@Nullable String label) {}

  /** Corpo só de números: inteiro em objeto, primitivo, longo, em lista e aninhado. */
  record Numbers(
      @Nullable Integer count,
      int prim,
      @Nullable Long big,
      @Nullable List<Integer> list,
      @Nullable Amount nested) {}

  record Amount(@Nullable Integer amount) {}

  /** Mapas e valor sem tipo, com chaves que o cliente escolhe. */
  record Keyed(
      @Nullable Map<String, Color> colors,
      @Nullable Map<String, Integer> amounts,
      @Nullable Map<String, Item> byKey,
      @Nullable Map<String, List<Integer>> lists,
      @Nullable Map<String, Map<String, Integer>> grid,
      @Nullable List<Map<String, Integer>> rows,
      @Nullable Map<Integer, String> byNumber,
      @Nullable Object free,
      @Nullable String name) {}

  enum Color {
    RED,
    BLUE
  }

  @PostMapping("/test/strict-body/keyed")
  Keyed keyed(@RequestBody Keyed keyed) {
    return keyed;
  }

  static final AtomicReference<@Nullable Numbers> NUMBERS = new AtomicReference<>();

  @PostMapping("/test/strict-body/numbers")
  Numbers numbers(@RequestBody Numbers numbers) {
    NUMBERS.set(numbers);
    return numbers;
  }

  @PostMapping("/test/strict-body/drafts")
  Draft create(@RequestBody Draft draft) {
    RECEIVED.set(draft);
    return draft;
  }
}
