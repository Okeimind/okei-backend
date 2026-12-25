package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.sealing.protocol.SignResponseCodec;
import io.github.okeimind.sealing.protocol.SignResult;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * O {@code SealSignerMain} como processo de verdade, no modo local, com o diretório de trabalho, o
 * {@code java.io.tmpdir}, a saída padrão e a de erro dentro do diretório do teste. Depois da
 * subida, de várias assinaturas e de cada caminho de falha, nenhum arquivo e nenhuma saída traz a
 * chave, o PKCS#12, a senha, a chave de dados nem o conteúdo recusado.
 */
class KeyCustodyScanIT {

  /** O que o processo alcança. O material do teste fica fora daqui. */
  @TempDir Path process;

  @TempDir Path materialDirectory;

  private SignerProcess signer;
  private SignerRig rig;
  private SealMaterial material;

  @BeforeEach
  void prepare() throws IOException {
    signer = new SignerProcess(process, materialDirectory);
    rig = signer.rig;
    material = rig.material;
    rig.properties.put("okei.signer.read-timeout-ms", "2000");
  }

  @AfterEach
  void stop() throws InterruptedException {
    signer.close();
  }

  @Test
  void noFileAndNoOutputHasTheKeyNorTheRefusedContent() throws Exception {
    Process running = signer.launch("service", SignerProcess.MAIN);
    int port = signer.awaitPort(running, "service");
    var seal = SignerRig.clientContext(rig.sealClient());

    for (int i = 0; i < 5; i++) {
      assertThat(SignResponseCodec.decode(SignerRig.exchange(port, seal, rig.message())).result())
          .isEqualTo(SignResult.SIGNED);
    }
    byte[] pdf = new byte[1 << 16];
    byte[] header = "%PDF-1.7 pedido-recusado".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(header, 0, pdf, 0, header.length);
    SignerRig.exchange(port, seal, pdf);
    signer.awaitOutput("service", "reason=MALFORMED_REQUEST");
    try {
      SignerRig.exchange(port, SignerRig.clientContext(null), pdf);
    } catch (IOException e) {
      // Recusado no handshake.
    }
    try (Socket plain = new Socket("127.0.0.1", port)) {
      plain.setSoTimeout(10_000);
      plain.getOutputStream().write(header);
      SignerRig.drain(plain);
    }
    signer.awaitOutput("service", "reason=TLS_REFUSED");

    // O registro para de aceitar escrita: o prefixo vira um arquivo.
    Path log = process.resolve("log");
    Files.move(log, process.resolve("log-before"));
    Files.write(log, new byte[0]);
    assertThat(SignResponseCodec.decode(SignerRig.exchange(port, seal, rig.message())).result())
        .isEqualTo(SignResult.UNAVAILABLE);
    signer.awaitOutput("service", "reason=LOG_WRITE_FAILED");
    scan("service");

    running.destroy();
    assertThat(running.waitFor(20, TimeUnit.SECONDS)).isTrue();
    assertThat(signer.output("service"))
        .contains("event=signature_issued", "document_id=", "job_id=");

    // O KMS falha: outra chave mestra não abre o pacote, e o processo não sobe.
    rig.properties.put(
        "okei.signer.kms.local.master-key-file", signer.newMasterKey("b").toString());
    Process refused = signer.launch("refused", SignerProcess.MAIN);
    assertThat(refused.waitFor(30, TimeUnit.SECONDS)).isTrue();
    assertThat(refused.exitValue()).isEqualTo(1);
    assertThat(signer.output("refused"))
        .contains("Refusing to start: the KMS did not unwrap the PFX data key")
        .doesNotContain("signer_ready");
    scan("refused");
  }

  private void scan(String name) throws Exception {
    List<byte[]> secrets = Canary.byteForms(material);
    int files = 0;
    try (Stream<Path> paths = Files.walk(process)) {
      for (Path file : paths.filter(Files::isRegularFile).toList()) {
        files++;
        byte[] content = Files.readAllBytes(file);
        for (byte[] secret : secrets) {
          assertThat(PfxPackageTest.indexOf(content, secret)).as(file.toString()).isNegative();
        }
        for (String secret : Canary.textForms(material)) {
          assertThat(new String(content, StandardCharsets.ISO_8859_1))
              .as(file.toString())
              .doesNotContainIgnoringCase(secret);
        }
      }
    }
    // A varredura leu as saídas e os objetos do registro.
    assertThat(files).isGreaterThanOrEqualTo(7);
    assertThat(signer.output(name))
        .doesNotContain("%PDF", "pedido-recusado", "process-seal.pkg", "Exception", "\tat ")
        .doesNotContain(materialDirectory.toString());
  }

  /** Controle da varredura: as formas procuradas são achadas quando estão num arquivo. */
  @Test
  void theScanFindsAPlantedSecret() throws Exception {
    byte[] pkcs8 = material.issued().keys().getPrivate().getEncoded();

    assertThat(Canary.byteForms(material))
        .anyMatch(secret -> PfxPackageTest.indexOf(pkcs8, secret) >= 0)
        .anyMatch(secret -> PfxPackageTest.indexOf(material.pkcs12(), secret) >= 0);
    String base64 = java.util.Base64.getEncoder().encodeToString(pkcs8);
    assertThat(Canary.textForms(material)).anyMatch(base64::contains);
  }
}
