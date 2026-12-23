package io.github.okeimind.api.paging;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Uma página de listagem, no formato do contrato: {@code data} e {@code next_cursor}, nulo na
 * última página.
 *
 * @param data itens da página, na ordem da listagem
 * @param nextCursor cursor da página seguinte; nulo quando não há mais itens
 * @param <T> tipo do item
 */
public record Page<T>(
    List<T> data,
    @JsonProperty("next_cursor") @JsonInclude(JsonInclude.Include.ALWAYS)
        @Nullable String nextCursor) {

  public Page {
    data = List.copyOf(data);
  }

  /** A mesma página com cada item convertido, e o mesmo cursor. */
  public <R> Page<R> map(Function<? super T, ? extends R> mapper) {
    return new Page<>(data.stream().<R>map(mapper).toList(), nextCursor);
  }
}
