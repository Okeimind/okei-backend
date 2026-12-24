package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.signer.adapters.log.LocalSignatureLogAdapter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalSignatureLogAdapterTest {

  /** Quem lê o diretório durante a gravação vê o objeto inteiro ou nenhum. */
  @Test
  void aPartialObjectIsNeverVisible(@TempDir Path root) throws Exception {
    String key = "signer/sandbox/2026-12-24/01941f29-7c00-7000-8000-00000000000d";
    Path object = root.resolve(key);
    byte[] content = new byte[64 << 20];
    Thread writing =
        Thread.ofPlatform().start(() -> new LocalSignatureLogAdapter(root).putNew(key, content));

    while (!Files.exists(object) && writing.isAlive()) {
      Thread.onSpinWait();
    }

    assertThat(Files.size(object)).isEqualTo(content.length);
    writing.join();
  }
}
