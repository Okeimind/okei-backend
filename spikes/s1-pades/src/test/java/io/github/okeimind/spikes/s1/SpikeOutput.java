package io.github.okeimind.spikes.s1;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Diretório dos PDFs e resumos gerados pelos testes, dentro de {@code target/}. */
final class SpikeOutput {

  private SpikeOutput() {}

  static Path dir() {
    Path dir = Path.of(System.getProperty("okei.spike.output", "target/s1-output"));
    try {
      return Files.createDirectories(dir);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
