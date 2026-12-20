package io.github.okeimind.audit.verify;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.tsp.TimeStampToken;
import org.bouncycastle.tsp.TimeStampTokenInfo;

/**
 * Leitura do carimbo guardado no checkpoint, pelo parser do Bouncy Castle, sem rede e sem validar a
 * assinatura nem a cadeia de certificados da TSA. Devolve o {@code genTime} e confere se o resumo
 * carimbado é o SHA-256 dos 32 bytes do {@code checkpoint_hash}.
 *
 * <p>Ler o token sem validar a assinatura não prova sozinho quem carimbou: quem tem o banco troca o
 * token por outro. A validação contra o TrustStore fica fora deste modo, e o relatório diz isso.
 * Nenhuma falha de leitura sai com o conteúdo do token na mensagem.
 */
final class StampReader {

  /** O que o token diz: o {@code genTime} e se o resumo carimbado é o esperado. */
  record Stamp(Instant genTime, boolean digestMatches) {}

  private StampReader() {}

  /**
   * Lê o token. Vazio quando os bytes não são um {@code TimeStampToken} legível ou o resumo não usa
   * SHA-256.
   *
   * @param checkpointHash o {@code checkpoint_hash} recalculado do cabeçalho, em hexadecimal
   */
  static Optional<Stamp> read(byte[] token, String checkpointHash) {
    TimeStampTokenInfo info;
    try {
      info = new TimeStampToken(new CMSSignedData(token)).getTimeStampInfo();
    } catch (Exception e) {
      // O texto da exceção pode trazer bytes do token: só o resultado sai daqui
      return Optional.empty();
    }
    if (!NISTObjectIdentifiers.id_sha256.equals(info.getMessageImprintAlgOID())) {
      return Optional.empty();
    }
    byte[] expected = Merkle.sha256().digest(HexFormat.of().parseHex(checkpointHash));
    boolean matches = MessageDigest.isEqual(expected, info.getMessageImprintDigest());
    return Optional.of(new Stamp(info.getGenTime().toInstant(), matches));
  }
}
