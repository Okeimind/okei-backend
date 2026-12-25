package io.github.okeimind.shared.pdf.gate;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Mil arquivos com nomes só deles não fazem a memória do processo crescer. */
class PdfNameMapIT {

  /** Sem a limpeza, os cinco milhões de nomes não cabem em 256 MiB. */
  @Test
  void aThousandFilesWithTheirOwnNamesLeaveNothingBehind() throws Exception {
    String end = GateProcess.run(256, "names", 1000);

    Matcher result = Pattern.compile("retained (\\d+) cleanups (\\d+) \\d+").matcher(end);
    assertThat(result.matches()).as(end).isTrue();
    assertThat(Integer.parseInt(result.group(1))).isLessThan(40);
    assertThat(Integer.parseInt(result.group(2))).isEqualTo(1000);
  }
}
