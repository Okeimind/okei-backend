package io.github.okeimind.shared.pdf.gate;

import io.github.okeimind.shared.pdf.NameCleanup;
import java.time.Duration;
import java.util.function.Function;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;
import org.springframework.util.unit.DataSize;

/**
 * Configuração da porta, em {@code okei.pdf}. Fora do modo local toda propriedade é obrigatória, e
 * a recusa da subida diz o nome dela e a faixa, sem o valor.
 *
 * @param role papel do processo, que diz a heap de cada uso
 * @param maxMemory heap estimada que os valores de um arquivo podem ocupar
 * @param maxValues valores lidos por arquivo; limita o tempo de cada abertura
 * @param cleanup quando a memória dos nomes é limpa e quanto uma abertura espera por isso
 * @param openDocuments usos simultâneos da porta
 * @param reservedHeap heap que o papel precisa para todo o resto
 */
record PdfGateSettings(
    String role,
    DataSize maxMemory,
    int maxValues,
    NameCleanup cleanup,
    int openDocuments,
    DataSize reservedHeap) {

  static final String MAX_MEMORY = "okei.pdf.max-memory";
  static final String MAX_VALUES = "okei.pdf.max-values";
  static final String NAME_VOLUME = "okei.pdf.name-cleanup-volume";
  static final String LONGEST_WAIT = "okei.pdf.longest-wait";
  static final String OPEN_DOCUMENTS = "okei.pdf.open-documents";
  static final String RESERVED_HEAP = "okei.pdf.reserved-heap";

  /** Maior teto com que o pior arquivo de cada tipo abre no piso de heap abaixo. */
  private static final DataSize MOST_MEMORY = DataSize.ofMegabytes(160);

  /** Heap de cada uso no papel que só abre o documento. O pior aceito abre com 224 MiB. */
  private static final DataSize HEAP_PER_DOCUMENT = DataSize.ofMegabytes(256);

  /** Em {@code seal} e {@code validator}, que abrem também uma revisão. O pior abre com 352 MiB. */
  private static final DataSize HEAP_WITH_REVISION = DataSize.ofMegabytes(384);

  /** Os nomes que esperam a limpeza cabem na folga entre o pior arquivo medido e o reservado. */
  private static final DataSize MAX_NAME_VOLUME = DataSize.ofMegabytes(64);

  private static final Duration MAX_WAIT = Duration.ofSeconds(5);

  /**
   * Lê e confere as propriedades.
   *
   * @throws IllegalStateException se faltar uma fora do modo local, ou se estiver fora da faixa
   */
  static PdfGateSettings from(Environment environment, String role, boolean localMode) {
    Function<String, String> value =
        property -> {
          String text = environment.getProperty(property);
          if (text != null && !text.isBlank()) {
            return text.strip();
          }
          return localMode ? local(property) : "";
        };
    return new PdfGateSettings(
        role,
        DataSize.ofBytes(
            require(
                MAX_MEMORY,
                value,
                PdfGateSettings::bytes,
                DataSize.ofMegabytes(16).toBytes(),
                MOST_MEMORY.toBytes(),
                "a size from 16MB to 160MB")),
        (int)
            require(
                MAX_VALUES,
                value,
                Long::parseLong,
                10_000,
                10_000_000,
                "an integer from 10000 to 10000000"),
        new NameCleanup(
            require(
                NAME_VOLUME,
                value,
                PdfGateSettings::bytes,
                DataSize.ofMegabytes(1).toBytes(),
                MAX_NAME_VOLUME.toBytes(),
                "a size from 1MB to 64MB"),
            Duration.ofMillis(
                require(
                    LONGEST_WAIT,
                    value,
                    text -> DurationStyle.detectAndParse(text).toMillis(),
                    1,
                    MAX_WAIT.toMillis(),
                    "a duration from 1ms to 5s"))),
        (int)
            require(
                OPEN_DOCUMENTS, value, Long::parseLong, 1, Integer.MAX_VALUE, "a positive integer"),
        DataSize.ofBytes(
            require(
                RESERVED_HEAP,
                value,
                PdfGateSettings::bytes,
                DataSize.ofMegabytes(1).toBytes(),
                DataSize.ofTerabytes(1).toBytes(),
                "a size from 1MB to 1TB")));
  }

  private static long bytes(String text) {
    return DataSize.parse(text).toBytes();
  }

  private static long require(
      String property,
      Function<String, String> values,
      Function<String, Long> parser,
      long least,
      long most,
      String range) {
    String text = values.apply(property);
    if (!text.isEmpty()) {
      try {
        long value = parser.apply(text);
        if (value >= least && value <= most) {
          return value;
        }
      } catch (IllegalArgumentException | ArithmeticException e) {
        // A mensagem do erro traz o valor da propriedade.
      }
    }
    throw new IllegalStateException(
        "Refusing to start: "
            + property
            + " is required outside the local mode and must be "
            + range);
  }

  private static String local(String property) {
    return switch (property) {
      case MAX_MEMORY -> "160MB";
      case MAX_VALUES -> "5000000";
      case NAME_VOLUME -> "64MB";
      case LONGEST_WAIT -> "5s";
      case OPEN_DOCUMENTS -> "2";
      default -> "64MB";
    };
  }

  private DataSize heapPerDocument() {
    return role.equals("api") ? HEAP_PER_DOCUMENT : HEAP_WITH_REVISION;
  }

  /**
   * Confere que a heap comporta a reserva do papel e todos os usos simultâneos.
   *
   * @throws IllegalStateException se não comportar
   */
  PdfGateSettings requireHeap(long maxHeap) {
    long documents = openDocuments * heapPerDocument().toMegabytes();
    long needed = reservedHeap.toMegabytes() + documents;
    if (DataSize.ofBytes(maxHeap).toMegabytes() < needed) {
      throw new IllegalStateException(
          "Refusing to start: the "
              + role
              + " role needs "
              + needed
              + " MB of heap, "
              + reservedHeap.toMegabytes()
              + " MB of "
              + RESERVED_HEAP
              + " plus "
              + documents
              + " MB for the "
              + openDocuments
              + " of "
              + OPEN_DOCUMENTS
              + ", and the process has "
              + DataSize.ofBytes(maxHeap).toMegabytes()
              + " MB. Raise -Xmx or lower "
              + OPEN_DOCUMENTS);
    }
    return this;
  }
}
