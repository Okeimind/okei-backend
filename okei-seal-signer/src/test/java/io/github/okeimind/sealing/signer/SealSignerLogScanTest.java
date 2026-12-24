package io.github.okeimind.sealing.signer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import io.github.okeimind.sealing.protocol.SignRequestCodec;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Canário no log e nas exceções: subida, assinatura e cada caminho de falha, com o log inteiro do
 * processo capturado, inclusive a exceção anexada.
 */
class SealSignerLogScanTest {

  @TempDir Path temp;

  @Test
  void logHasTheEventAndTheIdsAndNoSecretNorReceivedContent() throws Exception {
    byte[] pdf = new byte[1 << 16];
    byte[] header = "%PDF-1.7 conteudo-do-pedido-recusado".getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(header, 0, pdf, 0, header.length);
    byte[] plainText = "GET /%PDF-em-claro HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    try (LogCapture capture = new LogCapture();
        SignerRig rig = new SignerRig(SealEnvironment.PRODUCTION, temp)) {
      rig.properties.put("okei.signer.read-timeout-ms", "1500");
      rig.start();
      var seal = SignerRig.clientContext(rig.sealClient());
      SignRequest signed = rig.request();

      SignerRig.exchange(rig.port(), seal, SignRequestCodec.encode(signed));
      SignerRig.exchange(rig.port(), seal, pdf);
      byte[] otherEnvironment = rig.message();
      otherEnvironment[2] = 0;
      SignerRig.exchange(rig.port(), seal, otherEnvironment);
      SignerRig.exchange(rig.port(), seal, Arrays.copyOf(header, 20));
      SignerRig.exchange(rig.port(), SignerRig.clientContext(null), pdf);
      try (Socket socket = new Socket("127.0.0.1", rig.port())) {
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write(plainText);
        SignerRig.drain(socket);
      }
      rig.log.failing = true;
      SignRequest unrecorded = rig.request();
      SignerRig.exchange(rig.port(), seal, SignRequestCodec.encode(unrecorded));
      rig.log.failing = false;
      rig.onSign =
          thread -> {
            throw new IllegalStateException(new String(rig.material.password()));
          };
      SignRequest failed = rig.request();
      SignerRig.exchange(rig.port(), seal, SignRequestCodec.encode(failed));

      // O servidor derruba a conexão antes de escrever a linha.
      capture.await("reason=TLS_REFUSED");
      capture.await("reason=SIGNING_FAILED");
      List<String> texts = new ArrayList<>(capture.lines);
      assertThat(texts)
          .anySatisfy(line -> assertThat(line).contains("event=signer_ready"))
          .anySatisfy(line ->
              assertThat(line)
                  .contains("event=signature_issued", "request_id=")
                  .contains("document_id=" + signed.documentId(), "job_id=" + signed.jobId()))
          .anySatisfy(line -> assertThat(line).contains("reason=MALFORMED_REQUEST"))
          .anySatisfy(line -> assertThat(line).contains("reason=WRONG_ENVIRONMENT"))
          .anySatisfy(line -> assertThat(line).contains("reason=READ_TIMEOUT"))
          .anySatisfy(line -> assertThat(line).contains("reason=TLS_REFUSED"))
          .anySatisfy(line ->
              assertThat(line)
                  .contains("reason=LOG_WRITE_FAILED", unrecorded.documentId().toString()))
          .anySatisfy(line ->
              assertThat(line).contains("reason=SIGNING_FAILED", failed.documentId().toString()));

      texts.addAll(startupRefusals());
      List<String> forbidden = new ArrayList<>(Canary.textForms(rig.material));
      forbidden.addAll(
          List.of(
              "%PDF", "conteudo-do-pedido", "em-claro", temp.toString(), "127.0.0.1", "seal.pkg"));
      for (String text : texts) {
        assertThat(text).doesNotContainIgnoringCase(forbidden.toArray(String[]::new));
      }
    }
  }

  /** Subidas recusadas com o pacote, o KMS, a senha do canal e o caminho errados. */
  private List<String> startupRefusals() {
    List<String> texts = new ArrayList<>();
    SignerRig rig = new SignerRig(SealEnvironment.PRODUCTION, temp);
    rig.material.kms().fail(true);
    texts.add(trace(catchThrowable(rig::open)));
    rig.material.kms().fail(false);

    byte[] damaged = rig.material.content().clone();
    damaged[damaged.length - 1] ^= 1;
    rig.file("okei.signer.pfx-package-file", "damaged-seal.pkg", damaged);
    texts.add(trace(catchThrowable(rig::open)));

    rig.properties.put("okei.signer.pfx-package-file", temp.resolve("ausente-seal.pkg").toString());
    texts.add(trace(catchThrowable(rig::open)));

    SignerRig failing = new SignerRig(SealEnvironment.PRODUCTION, temp);
    texts.add(
        trace(
            catchThrowable(() ->
                failing.open(
                    failing.material.kms(),
                    failing.log,
                    (bytes, offset, length, password) -> {
                      throw new IllegalStateException(new String(password));
                    }))));
    for (String secret : Canary.textForms(failing.material)) {
      assertThat(texts.getLast()).doesNotContainIgnoringCase(secret);
    }
    for (String secret : Canary.textForms(rig.material)) {
      assertThat(String.join("\n", texts)).doesNotContainIgnoringCase(secret);
    }
    assertThat(texts).allSatisfy(text -> assertThat(text).contains("Refusing to start"));
    return texts;
  }

  private static String trace(Throwable error) {
    StringWriter text = new StringWriter();
    error.printStackTrace(new PrintWriter(text, true));
    return text.toString();
  }
}
