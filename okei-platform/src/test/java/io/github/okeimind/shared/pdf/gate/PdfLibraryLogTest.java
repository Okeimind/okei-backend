package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.github.okeimind.ops.CapturedLogs;
import io.github.okeimind.shared.TestEnvironments;
import io.github.okeimind.shared.pdf.HostilePdfs;
import io.github.okeimind.shared.pdf.PdfRefusedException;
import java.io.IOException;
import java.util.UUID;
import org.apache.commons.logging.LogFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

/**
 * Com a configuração de log de cada papel, o que o PDFBox diz do arquivo não sai em linha alguma.
 */
class PdfLibraryLogTest {

  @Configuration
  static class OnlyTheLogConfiguration {}

  private static final String LIBRARY = "org.apache.pdfbox";

  /** Os papéis que abrem PDF. */
  @ParameterizedTest
  @ValueSource(strings = {"api", "seal", "validator"})
  void noPieceOfTheFileReachesTheLog(String role) throws IOException {
    try (ConfigurableApplicationContext context = started(role)) {
      String piece = "piece-" + UUID.randomUUID();
      Logger library = (Logger) LoggerFactory.getLogger(LIBRARY);
      Level configured = library.getLevel();

      assertThat(logOfTheRefusal(piece)).doesNotContain(piece, LIBRARY);
      library.setLevel(Level.WARN);
      try {
        assertThat(logOfTheRefusal(piece)).as("the file makes the library write").contains(piece);
      } finally {
        library.setLevel(configured);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"api", "worker", "seal", "validator", "keystore", "ops", "local"})
  void theLoggersOfTheLibraryAreOffInEveryRole(String role) {
    try (ConfigurableApplicationContext context = started(role)) {
      for (String logger :
          new String[] {LIBRARY + ".cos.COSDocument", "org.apache.fontbox.ttf.A"}) {
        assertThat(LogFactory.getLog(logger).isFatalEnabled()).as(logger).isFalse();
      }
    }
  }

  private static ConfigurableApplicationContext started(String role) {
    return new SpringApplicationBuilder(OnlyTheLogConfiguration.class)
        .profiles(role)
        .properties(
            role.equals("local") ? TestEnvironments.LOCAL : TestEnvironments.OUTSIDE_LOCAL_MODE)
        .properties(TestEnvironments.UNUSED_LOCAL_CREDENTIALS)
        .web(WebApplicationType.NONE)
        .run();
  }

  /** O PDFBox cita no aviso a palavra que não entendeu, antes de a porta recusar o objeto. */
  private static String logOfTheRefusal(String piece) throws IOException {
    byte[] pdf =
        new HostilePdfs.Writer()
            .body()
            .object(1, "<</Type/Catalog/Pages 2 0 R/Extra 4 0 R>>")
            .object(4, "[" + piece + "]")
            .table();
    try (CapturedLogs captured = CapturedLogs.start();
        PdfUse use = TestPdfGate.gate(1).enter()) {
      assertThatThrownBy(() -> use.admit(TestPdfGate.inMemory(pdf), TestPdfGate.CEILINGS))
          .isInstanceOf(PdfRefusedException.class);
      return String.join("", captured.lines());
    }
  }
}
