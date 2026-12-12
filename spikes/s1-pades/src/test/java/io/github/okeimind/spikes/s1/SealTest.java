package io.github.okeimind.spikes.s1;

import static org.assertj.core.api.Assertions.assertThat;

import eu.europa.esig.dss.diagnostic.PDFRevisionWrapper;
import eu.europa.esig.dss.diagnostic.SignatureWrapper;
import eu.europa.esig.dss.enumerations.CertificationPermission;
import eu.europa.esig.dss.enumerations.Indication;
import eu.europa.esig.dss.enumerations.SubIndication;
import eu.europa.esig.dss.jaxb.object.Message;
import eu.europa.esig.dss.simplereport.SimpleReport;
import eu.europa.esig.dss.validation.reports.Reports;
import io.github.okeimind.spikes.s1.signer.DigestSigner;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Selo PAdES com /DocMDP P=1 por assinatura externa, validado pelo DSS com a raiz de teste. O fluxo
 * roda uma vez: documento de teste, pré-selo gravado, manifesto, selo.
 */
class SealTest {

  @TempDir static Path temp;

  private static SpikePki pki;
  private static byte[] storedPreSeal;
  private static byte[] withManifest;
  private static byte[] sealed;
  private static byte[] digestSentToTheSigner;
  private static final List<Integer> SIGNER_INPUT_LENGTHS = new ArrayList<>();

  @BeforeAll
  static void runTheFlowOnce() throws Exception {
    pki = SpikePki.start(temp);
    Path stored = temp.resolve("pre-selo.pdf");
    Files.write(
        stored,
        S1Pades.preSeal(S1Pades.testDocument(pki.clock.instant())),
        StandardOpenOption.CREATE_NEW);
    storedPreSeal = Files.readAllBytes(stored);
    withManifest = S1Pades.appendManifest(storedPreSeal);

    pki.clock.advance(Duration.ofMinutes(10));
    DigestSigner signer = pki.sealSigner();
    S1Pades.SealResult result =
        S1Pades.seal(
            withManifest,
            signer.certificateChain(),
            pki.clock.instant(),
            (digest, algorithm) -> {
              SIGNER_INPUT_LENGTHS.add(digest.length);
              return signer.sign(digest, algorithm);
            });
    sealed = result.sealed();
    digestSentToTheSigner = result.dataToSignDigest();
    Files.write(SpikeOutput.dir().resolve("selado.pdf"), sealed);
    // O hash gravado é o do pré-selo contido no selado.pdf, para a conferência manual.
    Files.writeString(
        SpikeOutput.dir().resolve("pre-selo.sha256"), S1Pades.sha256Hex(storedPreSeal) + "\n");

    // A LCR é emitida no instante da validação, depois da assinatura.
    pki.clock.advance(Duration.ofHours(1));
  }

  @AfterAll
  static void stopPki() {
    pki.close();
  }

  @Test
  void signerReceivesOnly32BytesAndDssFindsTheSealIntact() throws Exception {
    assertThat(SIGNER_INPUT_LENGTHS).containsExactly(32);
    assertThat(digestSentToTheSigner).hasSize(32);

    Reports reports = pki.validate(sealed);
    SignatureWrapper signature = onlySignature(reports);
    String summary = summary("selo, política padrão do DSS", reports);
    Files.writeString(SpikeOutput.dir().resolve("validacao-selo.txt"), summary);

    assertThat(signature.isSignatureIntact()).as("assinatura criptográfica").isTrue();
    assertThat(signature.isSignatureValid()).isTrue();
    assertThat(signature.getMessageDigest().isDataFound()).isTrue();
    assertThat(signature.getMessageDigest().isDataIntact()).as("resumo do ByteRange").isTrue();
    assertThat(signature.getPDFRevision().isSignatureByteRangeValid()).isTrue();
    assertThat(signature.getSignatureFormat().toString()).isEqualTo("PAdES-BASELINE-B");
    SimpleReport simple = reports.getSimpleReport();
    assertThat(simple.getIndication(signature.getId())).isEqualTo(Indication.TOTAL_PASSED);
    assertThat(simple.getAdESValidationErrors(signature.getId())).isEmpty();
  }

  @Test
  void dssRejectsTheSealWhenTheSignatureValueIsWrong() throws Exception {
    DigestSigner signer = pki.sealSigner();
    byte[] otherDigest = MessageDigest.getInstance("SHA-256").digest(new byte[] {1});
    byte[] tampered =
        S1Pades.seal(
                withManifest,
                signer.certificateChain(),
                pki.clock.instant().minus(Duration.ofMinutes(30)),
                (digest, algorithm) -> signer.sign(otherDigest, algorithm))
            .sealed();

    SignatureWrapper signature = onlySignature(pki.validate(tampered));

    assertThat(signature.isSignatureIntact()).isFalse();
    assertThat(pki.validate(tampered).getSimpleReport().getIndication(signature.getId()))
        .isEqualTo(Indication.TOTAL_FAILED);
  }

  @Test
  void sealedPdfCarriesTheCertificationSignatureWithDocMdpP1() {
    assertThat(PdfInspection.docMdpPermission(sealed)).hasValue(1);
    assertThat(PdfInspection.docMdpPermission(withManifest))
        .as("controle: antes do selo não há /DocMDP")
        .isEmpty();
    assertThat(onlySignature(pki.validate(sealed)).getPDFRevision().getDocMDPPermissions())
        .isEqualTo(CertificationPermission.NO_CHANGE_PERMITTED);
  }

  @Test
  void annotationAddedIncrementallyAfterTheSealIsDetectedByDss() throws Exception {
    byte[] annotated = PdfInspection.addTextAnnotationIncrementally(sealed);
    Files.write(SpikeOutput.dir().resolve("selado-com-anotacao.pdf"), annotated);
    assertThat(PdfInspection.annotationCount(annotated, 0))
        .isEqualTo(PdfInspection.annotationCount(sealed, 0) + 1);

    Reports control = pki.validate(sealed);
    Reports changed = pki.validate(annotated);
    Reports strictControl = pki.validateWithPlatformPolicy(sealed);
    Reports strictChanged = pki.validateWithPlatformPolicy(annotated);
    Files.writeString(
        SpikeOutput.dir().resolve("validacao-anotacao.txt"),
        summary("controle sem anotação, política padrão", control)
            + summary("com anotação, política padrão", changed)
            + summary("controle sem anotação, política da plataforma", strictControl)
            + summary("com anotação, política da plataforma", strictChanged));

    PDFRevisionWrapper controlRevision = onlySignature(control).getPDFRevision();
    assertThat(controlRevision.arePdfObjectModificationsDetected()).isFalse();
    assertThat(signedRevisionEnd(controlRevision)).isEqualTo(sealed.length);
    assertThat(warnings(control, onlySignature(control).getId())).noneMatch(isDocMdpMessage());
    assertThat(strictControl.getSimpleReport().getIndication(onlySignature(control).getId()))
        .isEqualTo(Indication.TOTAL_PASSED);

    SignatureWrapper changedSignature = onlySignature(changed);
    PDFRevisionWrapper changedRevision = changedSignature.getPDFRevision();
    assertThat(changedSignature.isSignatureIntact())
        .as("a revisão assinada continua íntegra")
        .isTrue();
    assertThat(signedRevisionEnd(changedRevision))
        .as("a assinatura não cobre a revisão final")
        .isLessThan(annotated.length);
    assertThat(changedRevision.arePdfObjectModificationsDetected()).isTrue();
    assertThat(changedRevision.getPdfAnnotationChanges()).isNotEmpty();
    assertThat(warnings(changed, changedSignature.getId())).anyMatch(isDocMdpMessage());
    assertThat(changed.getSimpleReport().getIndication(changedSignature.getId()))
        .as("a política padrão do DSS trata a alteração como aviso")
        .isEqualTo(Indication.TOTAL_PASSED);
    SimpleReport strict = strictChanged.getSimpleReport();
    assertThat(strict.getIndication(changedSignature.getId())).isEqualTo(Indication.TOTAL_FAILED);
    assertThat(strict.getSubIndication(changedSignature.getId()))
        .isEqualTo(SubIndication.FORMAT_FAILURE);
  }

  @Test
  void contentAndPageChangesAfterTheSealFailWithThePlatformPolicy() throws Exception {
    byte[] contentChanged = PdfInspection.changePageContentIncrementally(sealed);
    byte[] pageAdded = PdfInspection.addPageIncrementally(sealed);
    assertThat(PdfInspection.pageText(contentChanged, 0))
        .contains("Texto acrescentado depois do selo");
    assertThat(PdfInspection.pageCount(pageAdded)).isEqualTo(PdfInspection.pageCount(sealed) + 1);

    Reports control = pki.validateWithPlatformPolicy(sealed);
    Reports content = pki.validateWithPlatformPolicy(contentChanged);
    Reports page = pki.validateWithPlatformPolicy(pageAdded);
    Files.writeString(
        SpikeOutput.dir().resolve("validacao-alteracoes-selo.txt"),
        summary("selo sem alteração, política da plataforma", control)
            + summary("conteúdo da página mudado depois do selo, política da plataforma", content)
            + summary("página acrescentada depois do selo, política da plataforma", page));

    assertThat(control.getSimpleReport().getIndication(onlySignature(control).getId()))
        .isEqualTo(Indication.TOTAL_PASSED);
    for (Reports changed : List.of(content, page)) {
      SignatureWrapper signature = onlySignature(changed);
      assertThat(signature.isSignatureIntact()).isTrue();
      assertThat(changed.getSimpleReport().getIndication(signature.getId()))
          .isEqualTo(Indication.TOTAL_FAILED);
      assertThat(changed.getSimpleReport().getSubIndication(signature.getId()))
          .isEqualTo(SubIndication.FORMAT_FAILURE);
    }
  }

  @Test
  void preSealIsRecoverableFromTheSealedPdfAndCheckedByHash() {
    String declared = S1Pades.declaredPreSealHash(sealed).orElseThrow();

    assertThat(declared).isEqualTo(S1Pades.sha256Hex(storedPreSeal));
    assertThat(S1Pades.recoverPreSeal(sealed, declared))
        .hasValueSatisfying(recovered -> assertThat(recovered).isEqualTo(storedPreSeal));
  }

  @Test
  void recordedPreSealHashIsTheOneDeclaredInTheSealedPdfWrittenForManualCheck() throws Exception {
    byte[] written = Files.readAllBytes(SpikeOutput.dir().resolve("selado.pdf"));
    String recorded =
        Files.readString(SpikeOutput.dir().resolve("pre-selo.sha256"), StandardCharsets.US_ASCII)
            .strip();

    assertThat(written).isEqualTo(sealed);
    assertThat(S1Pades.declaredPreSealHash(written)).hasValue(recorded);
    assertThat(S1Pades.recoverPreSeal(written, recorded)).isPresent();
  }

  @Test
  void recoveryFailsWhenAByteOfThePreSealRangeChanges() {
    String declared = S1Pades.declaredPreSealHash(sealed).orElseThrow();
    byte[] altered = sealed.clone();
    int inside = storedPreSeal.length / 2;
    altered[inside] = (byte) (altered[inside] ^ 0x01);

    assertThat(S1Pades.recoverPreSeal(altered, declared)).isEmpty();
  }

  private static SignatureWrapper onlySignature(Reports reports) {
    assertThat(reports.getDiagnosticData().getSignatures()).hasSize(1);
    return reports.getDiagnosticData().getSignatures().getFirst();
  }

  private static long signedRevisionEnd(PDFRevisionWrapper revision) {
    List<BigInteger> byteRange = revision.getSignatureByteRange();
    return byteRange.get(2).add(byteRange.get(3)).longValueExact();
  }

  private static List<String> warnings(Reports reports, String id) {
    return reports.getSimpleReport().getAdESValidationWarnings(id).stream()
        .map(Message::getValue)
        .toList();
  }

  private static Predicate<String> isDocMdpMessage() {
    return message -> message.contains("/DocMDP");
  }

  /** Resumo textual da validação, sem caminho local nem dado de certificado além do titular. */
  static String summary(String label, Reports reports) {
    SimpleReport simple = reports.getSimpleReport();
    SignatureWrapper signature = onlySignature(reports);
    String id = signature.getId();
    PDFRevisionWrapper revision = signature.getPDFRevision();
    return String.join(
            "\n",
            "## " + label,
            "formato: " + signature.getSignatureFormat(),
            "indicação: " + simple.getIndication(id),
            "subindicação: " + simple.getSubIndication(id),
            "erros: " + messages(simple.getAdESValidationErrors(id)),
            "avisos: " + messages(simple.getAdESValidationWarnings(id)),
            "informações: " + messages(simple.getAdESValidationInfo(id)),
            "assinatura criptográfica íntegra: " + signature.isSignatureIntact(),
            "resumo do ByteRange encontrado e íntegro: "
                + signature.getMessageDigest().isDataFound()
                + " / "
                + signature.getMessageDigest().isDataIntact(),
            "ByteRange válido: " + revision.isSignatureByteRangeValid(),
            "/DocMDP: " + revision.getDocMDPPermissions(),
            "alteração de objetos depois da assinatura: "
                + revision.arePdfObjectModificationsDetected(),
            "alterações de anotação: " + revision.getPdfAnnotationChanges().size(),
            "certificado de selo: " + signature.getSigningCertificate().getCommonName())
        + "\n\n";
  }

  private static String messages(List<Message> messages) {
    return messages.isEmpty()
        ? "nenhum"
        : messages.stream().map(Message::getValue).collect(Collectors.joining("; "));
  }
}
