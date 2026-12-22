package io.github.okeimind.api.paging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.okeimind.api.paging.ListingDeclaration.FilterDeclaration;
import io.github.okeimind.api.paging.MemoryRows.Row;
import io.github.okeimind.shared.DomainException;
import io.github.okeimind.shared.FieldViolation;
import io.github.okeimind.shared.MutableClock;
import io.github.okeimind.shared.UuidV7Generator;
import io.github.okeimind.tenancy.TenantScope;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Paginação pelo componente, sem servidor: o {@code limit} com todas as formas recusadas e as
 * fronteiras; a travessia completa sobre uma fonte em memória com a ordem do banco, com instantes
 * iguais, páginas de vários tamanhos e inserções entre uma página e outra; o corte da última página
 * e o pedido de {@code limit + 1} linhas; e o limite declarado da estabilidade, a linha confirmada
 * depois de a página passar do seu instante.
 */
class PagingAndFiltersTest {

  /** Páginas depois das quais a fonte recebe linhas novas; depois disso a travessia termina. */
  private static final int INSERTION_ROUNDS = 12;

  private static final Instant START = Instant.parse("2026-12-01T10:00:00.123456Z");

  private static final ListingDeclaration LISTING =
      new ListingDeclaration(
          "test_items",
          Direction.NEWEST_FIRST,
          List.of(FilterDeclaration.exact("external_reference", 255)),
          false);

  private final Paging paging = new Paging(TestCursorKeys.bytesOf(TestCursorKeys.generated()));
  private final TenantScope scope =
      TenantScope.account("production", UUID.randomUUID(), UUID.randomUUID());
  private final MutableClock clock = new MutableClock(START, ZoneOffset.UTC);
  private final UuidV7Generator ids = new UuidV7Generator(clock);
  private final MemoryRows rows = new MemoryRows();

  @BeforeEach
  void clear() {
    rows.clear();
  }

  // limit

  @Test
  void absentLimitIsTwenty() {
    assertThat(paging.read(null, LISTING, scope).limit()).isEqualTo(Paging.DEFAULT_LIMIT);
    assertThat(paging.read("", LISTING, scope).limit()).isEqualTo(20);
    assertThat(paging.read("external_reference=r", LISTING, scope).limit()).isEqualTo(20);
  }

  @ParameterizedTest
  @CsvSource({"1,1", "2,2", "20,20", "99,99", "100,100", "0100,100", "001,1", "%31%30%30,100"})
  void limitWithinTheRangeIsKept(String text, int expected) {
    PageRequest page = paging.read("limit=" + text, LISTING, scope);

    assertThat(page.limit()).isEqualTo(expected);
    assertThat(page.fetchSize()).isEqualTo(expected + 1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "000", "101", "0101", "1000", "1000000", "99999999999999999999999"})
  void limitOutOfTheRangeIsRefusedWithoutAdjusting(String text) {
    assertValidation("limit=" + text, new FieldViolation("limit", "out_of_range"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "limit=",
        "limit",
        "limit=-1",
        "limit=-0",
        "limit=%2D5",
        "limit=%2B5",
        "limit=+5",
        "limit=%205",
        "limit=5%20",
        "limit=%095",
        "limit=0x10",
        "limit=1A",
        "limit=1.5",
        "limit=1%2C5",
        "limit=1e2",
        "limit=%D9%A1",
        "limit=%EF%BC%95",
        "limit=%ZZ",
        "limit=%C3"
      })
  void limitThatIsNotADecimalNumberIsRefused(String query) {
    assertValidation(query, new FieldViolation("limit", "invalid_format"));
  }

  @Test
  void repeatedLimitIsRefusedWithoutTakingTheFirstOrTheLast() {
    for (String query : List.of("limit=1&limit=2", "limit=5&limit=5", "limit=1&%6Cimit=2")) {
      assertThatThrownBy(() -> paging.read(query, LISTING, scope))
          .isInstanceOfSatisfying(
              DomainException.class,
              refused -> {
                assertThat(refused.status().httpStatus()).isEqualTo(400);
                assertThat(refused.code()).isEqualTo("bad_request");
                assertThat(refused.fields())
                    .containsExactly(new FieldViolation("limit", "duplicate_parameter"));
              });
    }
  }

  @Test
  void invalidLimitAndInvalidFilterComeInTheSame422() {
    assertValidation(
        "limit=0&external_reference=" + "r".repeat(256),
        new FieldViolation("limit", "out_of_range"),
        new FieldViolation("external_reference", "too_long"));
  }

  @Test
  void filterAtItsMaximumLengthIsAcceptedAndOneAboveIsRefused() {
    String atMaximum = "é".repeat(255);
    PageRequest page =
        paging.read(
            "external_reference="
                + java.net.URLEncoder.encode(atMaximum, java.nio.charset.StandardCharsets.UTF_8),
            LISTING,
            scope);

    assertThat(page.filter("external_reference")).contains(atMaximum);
    assertValidation(
        "external_reference=" + "a".repeat(256),
        new FieldViolation("external_reference", "too_long"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "external_reference=",
        "external_reference",
        "external_reference=a%00b",
        "external_reference=%E0%A4"
      })
  void emptyNulOrMalformedFilterValueIsRefused(String query) {
    assertValidation(query, new FieldViolation("external_reference", "invalid_format"));
  }

  // Ordem e estabilidade

  @Test
  void twoHundredFiftyItemsInPagesOfOneHundredNeitherRepeatNorSkip() {
    List<Row> inserted = insert(250, Duration.ofMillis(3));

    List<List<Row>> pages = traverse(100, page -> {});

    assertThat(pages).extracting(List::size).containsExactly(100, 100, 50);
    assertThat(flatten(pages)).containsExactlyElementsOf(newestFirst(inserted));
    assertThat(rows.requested()).containsOnly(101);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 7, 100})
  void oneHundredItemsWithTheSameInstantFollowTheIdOrder(int limit) {
    List<Row> inserted = insert(100, Duration.ZERO);

    List<Row> seen = flatten(traverse(limit, page -> {}));

    assertThat(seen).containsExactlyElementsOf(newestFirst(inserted));
    assertThat(seen).extracting(Row::createdAt).containsOnly(START);
  }

  @Test
  void idsAcrossTheSignBoundaryFollowTheUnsignedOrderOfTheDatabase() {
    List<Row> inserted = new ArrayList<>();
    for (UUID id : SignedIds.ACROSS_THE_SIGN) {
      Row row = new Row(START, id, "r");
      rows.insert(row);
      inserted.add(row);
    }

    List<Row> seen = flatten(traverse(1, page -> {}));

    assertThat(seen).containsExactlyElementsOf(newestFirst(inserted));
    List<UUID> signed = new ArrayList<>(SignedIds.ACROSS_THE_SIGN);
    signed.sort(java.util.Comparator.reverseOrder());
    assertThat(seen).extracting(Row::id).as("a ordem do Java difere").isNotEqualTo(signed);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 7, 100})
  void insertionsBetweenPagesNeitherRepeatNorSkipTheItemsThatExistedAtTheStart(int limit) {
    List<Row> before = insert(250, Duration.ofMillis(1));
    Instant first = START;
    Instant last = before.getLast().createdAt();
    List<Row> during = new ArrayList<>();
    int[] round = {0};

    List<Row> seen =
        flatten(
            traverse(
                limit,
                page -> {
                  round[0]++;
                  if (round[0] > INSERTION_ROUNDS) {
                    return;
                  }
                  // Mais nova que tudo, igual a um instante já lido, no meio e mais antiga que
                  // tudo: o relógio da aplicação dá o instante, e a fonte recebe a linha antes da
                  // página seguinte.
                  Instant[] instants = {
                    last.plusSeconds(round[0]),
                    page.isEmpty() ? first : page.getLast().createdAt(),
                    first.plusMillis(125),
                    first.minusSeconds(round[0])
                  };
                  for (Instant at : instants) {
                    Row row = new Row(at, ids.next(), "r");
                    rows.insert(row);
                    during.add(row);
                  }
                }));

    assertThat(seen).doesNotHaveDuplicates();
    assertThat(seen).containsAll(before);
    Set<Row> seenSet = new HashSet<>(seen);
    for (Row row : during) {
      assertThat(seen.stream().filter(row::equals).count()).isLessThanOrEqualTo(1);
    }
    assertThat(seenSet).hasSize(seen.size());
    List<Row> seenBefore = seen.stream().filter(before::contains).toList();
    assertThat(seenBefore).containsExactlyElementsOf(newestFirst(before));
  }

  @Test
  void exactlyLimitItemsLeftEndsWithoutACursorAndLimitPlusOneBringsOne() {
    insert(10, Duration.ofSeconds(1));

    Page<Row> exact = page(null, 10);
    assertThat(exact.data()).hasSize(10);
    assertThat(exact.nextCursor()).isNull();

    rows.insert(new Row(START.minusSeconds(1), ids.next(), "r"));
    Page<Row> more = page(null, 10);
    assertThat(more.data()).hasSize(10);
    assertThat(more.nextCursor()).isNotNull();
    Page<Row> last = page(more.nextCursor(), 10);
    assertThat(last.data()).hasSize(1);
    assertThat(last.nextCursor()).isNull();
    assertThat(rows.requested()).containsOnly(11);
  }

  @Test
  void emptyListingHasNoCursor() {
    Page<Row> page = page(null, 20);

    assertThat(page.data()).isEmpty();
    assertThat(page.nextCursor()).isNull();
  }

  @Test
  void pageRefusesMoreRowsThanItAskedFor() {
    insert(5, Duration.ofSeconds(1));
    PageRequest request = paging.read("limit=2", LISTING, scope);

    assertThatThrownBy(() -> request.page(rows.all(), Row::position))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void changingTheLimitBetweenPagesKeepsTheCursorValid() {
    List<Row> inserted = insert(30, Duration.ofSeconds(1));

    Page<Row> first = page(null, 10);
    Page<Row> second = page(first.nextCursor(), 15);
    Page<Row> third = page(second.nextCursor(), 100);

    List<Row> seen = new ArrayList<>(first.data());
    seen.addAll(second.data());
    seen.addAll(third.data());
    assertThat(seen).containsExactlyElementsOf(newestFirst(inserted));
    assertThat(third.nextCursor()).isNull();
  }

  @Test
  void oldestFirstListingWalksTheOtherWay() {
    ListingDeclaration oldest =
        new ListingDeclaration("test_items", Direction.OLDEST_FIRST, LISTING.filters(), false);
    List<Row> inserted = insert(25, Duration.ZERO);

    List<Row> seen = new ArrayList<>();
    String cursor = null;
    do {
      PageRequest request =
          paging.read("limit=4" + (cursor == null ? "" : "&cursor=" + cursor), oldest, scope);
      Page<Row> page = request.page(rows.query(request), Row::position);
      seen.addAll(page.data());
      cursor = page.nextCursor();
    } while (cursor != null);

    assertThat(seen)
        .containsExactlyElementsOf(inserted.stream().sorted(MemoryRows.ASCENDING).toList());
  }

  /**
   * Limite declarado, não critério de aprovação: o {@code created_at} vem do relógio da aplicação
   * antes do {@code commit}, e uma transação pode confirmar depois de outra com instante maior.
   * Quando a página já passou do instante da linha, a linha confirmada depois não aparece nesta
   * travessia; aparece na próxima. O caso registra o comportamento atual, descrito no guia.
   */
  @Test
  void rowCommittedAfterThePagePassedItsInstantIsNotSeenInThatTraversal() {
    insert(20, Duration.ofSeconds(1));
    Instant lateInstant = START.plusMillis(15_500);

    Page<Row> first = page(null, 10);
    assertThat(first.data().getLast().createdAt()).isEqualTo(START.plusSeconds(10));
    // A linha recebeu o instante antes da página, mas só confirma agora, mais nova que o cursor.
    Row late = new Row(lateInstant, ids.next(), "r");
    rows.insert(late);
    Page<Row> second = page(first.nextCursor(), 10);

    assertThat(first.data()).doesNotContain(late);
    assertThat(second.data()).doesNotContain(late);
    assertThat(flatten(traverse(100, page -> {}))).contains(late);
  }

  // Apoio

  private void assertValidation(String query, FieldViolation... expected) {
    assertThatThrownBy(() -> paging.read(query, LISTING, scope))
        .isInstanceOfSatisfying(
            DomainException.class,
            refused -> {
              assertThat(refused.status().httpStatus()).isEqualTo(422);
              assertThat(refused.code()).isEqualTo("validation_failed");
              assertThat(refused.fields()).containsExactly(expected);
            });
  }

  /** Linhas novas, com instantes a partir de {@code START} separados pelo passo. */
  private List<Row> insert(int count, Duration step) {
    List<Row> inserted = new ArrayList<>();
    clock.set(START);
    for (int i = 0; i < count; i++) {
      Row row = new Row(clock.instant(), ids.next(), "r");
      rows.insert(row);
      inserted.add(row);
      clock.advance(step);
    }
    return inserted;
  }

  private Page<Row> page(@Nullable String cursor, int limit) {
    String query = "limit=" + limit + (cursor == null ? "" : "&cursor=" + cursor);
    PageRequest request = paging.read(query, LISTING, scope);
    return request.page(rows.query(request), Row::position);
  }

  /** Percorre a listagem até o fim; depois de cada página, roda a ação com a página. */
  private List<List<Row>> traverse(int limit, Consumer<List<Row>> betweenPages) {
    List<List<Row>> pages = new ArrayList<>();
    String cursor = null;
    do {
      Page<Row> page = page(cursor, limit);
      pages.add(page.data());
      betweenPages.accept(page.data());
      cursor = page.nextCursor();
      assertThat(pages).as("travessia sem fim").hasSizeLessThan(2_000);
    } while (cursor != null);
    return pages;
  }

  private static List<Row> flatten(List<List<Row>> pages) {
    return pages.stream().flatMap(List::stream).toList();
  }

  private static List<Row> newestFirst(List<Row> rows) {
    return rows.stream().sorted(MemoryRows.ASCENDING.reversed()).toList();
  }
}
