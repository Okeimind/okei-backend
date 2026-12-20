package io.github.okeimind.privacy.crypto;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * UTF-8 estrito: texto com UTF-16 malformado (surrogate sem par) é recusado, em vez de virar {@code
 * ?} como em {@link String#getBytes}. Sem isso, {@code "ana\uD800"} e {@code "ana?"} dariam os
 * mesmos bytes, o mesmo HMAC e o mesmo texto claro depois da decifra.
 */
final class StrictUtf8 {

  private StrictUtf8() {}

  /**
   * Bytes UTF-8 do texto; quem recebe zera o array.
   *
   * @throws CryptoInputRejectedException com {@code INVALID_TEXT} se o texto não é UTF-16 válido
   */
  static byte[] encode(String value) {
    try {
      ByteBuffer encoded =
          StandardCharsets.UTF_8
              .newEncoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .encode(CharBuffer.wrap(value));
      byte[] bytes = new byte[encoded.remaining()];
      encoded.get(bytes);
      if (encoded.hasArray()) {
        Arrays.fill(encoded.array(), (byte) 0);
      }
      return bytes;
    } catch (CharacterCodingException e) {
      throw new CryptoInputRejectedException(CryptoInputRejectedException.Reason.INVALID_TEXT);
    }
  }
}
