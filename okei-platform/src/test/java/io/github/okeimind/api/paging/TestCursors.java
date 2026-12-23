package io.github.okeimind.api.paging;

import io.github.okeimind.tenancy.TenantScope;
import java.util.List;
import java.util.Map;

/**
 * Cursor montado pelo teste com a chave que ele mesmo gerou, para os ataques que só quem tem a
 * chave faria: um cursor válido para um dono com a posição de uma linha de outro dono.
 */
public final class TestCursors {

  private TestCursors() {}

  /** Cursor da posição, ligado ao dono, à listagem e aos filtros dados. */
  public static String mint(
      String key,
      TenantScope owner,
      ListingDeclaration listing,
      Map<String, List<String>> filters,
      PagePosition position) {
    return new CursorCodec(TestCursorKeys.bytesOf(key))
        .encode(position, CursorBinding.of(owner, listing, listing.direction(), filters));
  }
}
