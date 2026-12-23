package io.github.okeimind.api.security;

import static io.github.okeimind.api.security.ApiFixtures.PRODUCTION;
import static io.github.okeimind.api.security.ApiFixtures.SANDBOX;
import static io.github.okeimind.api.security.ApiFixtures.bearer;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.api.paging.Direction;
import io.github.okeimind.api.paging.ListingDeclaration;
import io.github.okeimind.api.paging.PagePosition;
import io.github.okeimind.api.paging.TestCursors;
import io.github.okeimind.tenancy.TenantScope;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;

/**
 * A paginação não enfraquece a RLS, pelo servidor real, com as credenciais reais e o papel {@code
 * app_api}. A conta X1 percorre a listagem inteira e não vê linha da irmã X2, da organização Y nem
 * do sandbox; a organização X em escopo {@code org} vê as linhas de X1 e X2 e de nenhuma outra. O
 * cursor de X2 usado por X1 recebe o mesmo 400 {@code invalid_cursor} do cursor adulterado, e o
 * cursor de produção usado no sandbox também.
 *
 * <p>Os dois controles são independentes. Com a chave do teste, um cursor válido para X1 com a
 * posição de uma linha de X2 passa pela ligação, e mesmo assim a RLS só devolve linhas de X1.
 */
@Import(PagedBaitTestConfiguration.class)
class PagingTenantIT extends ApiTestBase {

  private static final String PATH = "/v1/test/paged-baits";
  private static final ListingDeclaration LISTING =
      new ListingDeclaration(
          PagedBaitTestController.RESOURCE, Direction.NEWEST_FIRST, List.of(), true);
  private static final Instant AT = Instant.parse("2026-02-01T10:00:00.000001Z");

  private static final Map<String, UUID> X2_IDS = new LinkedHashMap<>();
  private static boolean inserted;

  @BeforeEach
  void insertRows() throws SQLException {
    synchronized (PagingTenantIT.class) {
      if (inserted) {
        return;
      }
      for (int i = 0; i < 15; i++) {
        Instant at = AT.plusSeconds(i);
        db.insertPagedBait(f.orgX, f.x1, PRODUCTION, at, "x1-" + i);
        X2_IDS.put("x2-" + i, db.insertPagedBait(f.orgX, f.x2, PRODUCTION, at, "x2-" + i));
        db.insertPagedBait(f.orgX, f.x3Sandbox, SANDBOX, at, "x3-" + i);
        db.insertPagedBait(f.orgY, f.y1, PRODUCTION, at, "y1-" + i);
      }
      inserted = true;
    }
  }

  @Test
  void accountWalksOnlyItsOwnRows() {
    List<String> labels = traverse(bearer(f.x1Key), "", 4);

    assertThat(labels).hasSize(15).allMatch(label -> label.startsWith("x1-"));
    assertThat(labels).first().isEqualTo("x1-14");
    assertThat(labels).last().isEqualTo("x1-0");
  }

  @Test
  void organizationScopeSeesItsAccountsAndNoOther() {
    List<String> labels = traverse(bearer(f.xOrgKey), "", 7);
    List<String> onBehalf = traverse(bearer(f.xOrgKey), "&account_id=" + f.x2, 4);
    List<String> sandbox = traverse(bearer(f.xOrgSandboxKey), "", 7);

    assertThat(labels)
        .hasSize(30)
        .allMatch(label -> label.startsWith("x1-") || label.startsWith("x2-"));
    assertThat(onBehalf).hasSize(15).allMatch(label -> label.startsWith("x2-"));
    assertThat(sandbox).hasSize(15).allMatch(label -> label.startsWith("x3-"));
  }

  @Test
  void cursorOfTheSiblingAccountOrOfTheOtherEnvironmentGetsTheTamperedResponse() {
    String siblingCursor = firstCursor(bearer(f.x2Key), "");
    String otherOrganizationCursor = firstCursor(bearer(f.y1Key), "");
    String productionCursor = firstCursor(bearer(f.xOrgKey), "");
    String ownCursor = firstCursor(bearer(f.x1Key), "");

    // O último caractere pode já ser "A"; o cursor adulterado precisa diferir do original.
    String tamperedCursor = ownCursor.substring(0, 75) + "A";
    if (tamperedCursor.equals(ownCursor)) {
      tamperedCursor = ownCursor.substring(0, 75) + "B";
    }
    HttpResponse<String> tampered = get(bearer(f.x1Key), tamperedCursor, "");
    HttpResponse<String> sibling = get(bearer(f.x1Key), siblingCursor, "");
    HttpResponse<String> otherOrganization = get(bearer(f.x1Key), otherOrganizationCursor, "");
    HttpResponse<String> inSandbox = get(bearer(f.xOrgSandboxKey), productionCursor, "");
    HttpResponse<String> onBehalf = get(bearer(f.xOrgKey), siblingCursor, "&account_id=" + f.x1);

    assertThat(ApiHttp.json(tampered).path("error").path("code").asString())
        .isEqualTo("invalid_cursor");
    for (HttpResponse<String> response : List.of(sibling, otherOrganization, inSandbox, onBehalf)) {
      assertThat(response.statusCode()).isEqualTo(400);
      assertThat(ApiHttp.bodyWithoutRequestId(response))
          .isEqualTo(ApiHttp.bodyWithoutRequestId(tampered));
      assertThat(ApiHttp.headersWithoutRequestId(response))
          .isEqualTo(ApiHttp.headersWithoutRequestId(tampered));
      assertThat(response.body())
          .doesNotContain(siblingCursor, productionCursor, otherOrganizationCursor);
    }
    assertThat(get(bearer(f.x1Key), ownCursor, "").statusCode()).as("controle").isEqualTo(200);
  }

  @Test
  void validCursorAtARowOfTheSiblingStillShowsOnlyTheOwnRows() {
    UUID siblingRow = X2_IDS.get("x2-10");
    String forged =
        TestCursors.mint(
            ApiTestDatabase.CURSOR_KEY,
            TenantScope.account(PRODUCTION, f.orgX, f.x1),
            LISTING,
            Map.of(),
            new PagePosition(AT.plusSeconds(10), siblingRow));

    List<String> labels = new ArrayList<>();
    String cursor = forged;
    do {
      HttpResponse<String> response = get(bearer(f.x1Key), cursor, "&limit=3");
      assertThat(response.statusCode()).isEqualTo(200);
      JsonNode page = ApiHttp.json(response);
      page.path("data").forEach(label -> labels.add(label.asString()));
      cursor = page.path("next_cursor").isNull() ? null : page.path("next_cursor").asString();
    } while (cursor != null);

    assertThat(labels).isNotEmpty().allMatch(label -> label.startsWith("x1-"));
    assertThat(labels).doesNotContain("x1-14", "x1-11");
  }

  private List<String> traverse(String authorization, String extra, int limit) {
    List<String> labels = new ArrayList<>();
    String cursor = null;
    do {
      HttpResponse<String> response = get(authorization, cursor, extra + "&limit=" + limit);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      JsonNode page = ApiHttp.json(response);
      assertThat(page.path("data").size()).isLessThanOrEqualTo(limit);
      page.path("data").forEach(label -> labels.add(label.asString()));
      cursor = page.path("next_cursor").isNull() ? null : page.path("next_cursor").asString();
      assertThat(labels).hasSizeLessThan(1_000);
    } while (cursor != null);
    return labels;
  }

  private String firstCursor(String authorization, String extra) {
    HttpResponse<String> response = get(authorization, null, extra + "&limit=2");
    assertThat(response.statusCode()).isEqualTo(200);
    return ApiHttp.json(response).path("next_cursor").asString();
  }

  private HttpResponse<String> get(String authorization, @Nullable String cursor, String extra) {
    String query = (cursor == null ? "" : "cursor=" + cursor) + extra;
    if (query.startsWith("&")) {
      query = query.substring(1);
    }
    return http.get(PATH + (query.isEmpty() ? "" : "?" + query), authorization);
  }
}
