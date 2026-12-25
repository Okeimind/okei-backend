package io.github.okeimind.sealing.signer;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.interfaces.RSAPrivateCrtKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/** O que não pode aparecer em arquivo, log, saída nem exceção, nas formas em que apareceria. */
final class Canary {

  private Canary() {}

  /**
   * Valores em bytes: a chave em PKCS#8, o expoente privado e os primos, o PKCS#12 em claro, a
   * senha e a chave de dados. De cada um vai um trecho do meio, para achar também a cópia parcial.
   */
  static List<byte[]> byteForms(SealMaterial material) {
    RSAPrivateCrtKey key = (RSAPrivateCrtKey) material.issued().keys().getPrivate();
    List<byte[]> values = new ArrayList<>();
    for (byte[] value :
        List.of(
            key.getEncoded(),
            magnitude(key.getPrivateExponent()),
            magnitude(key.getPrimeP()),
            magnitude(key.getPrimeQ()),
            material.pkcs12())) {
      int middle = value.length / 2;
      values.add(Arrays.copyOfRange(value, middle, middle + 24));
    }
    values.add(new String(material.password()).getBytes(StandardCharsets.UTF_8));
    values.add(material.kms().clearDataKey);
    return values;
  }

  /** Os mesmos valores como texto: a senha, hexadecimal e Base64 nos três alinhamentos. */
  static List<String> textForms(SealMaterial material) {
    List<String> texts = new ArrayList<>();
    texts.add(new String(material.password()));
    for (byte[] value : byteForms(material)) {
      texts.add(HexFormat.of().formatHex(value));
      for (int start = 0; start < 3; start++) {
        byte[] aligned = Arrays.copyOfRange(value, start, start + 21);
        texts.add(Base64.getEncoder().encodeToString(aligned));
      }
    }
    return texts;
  }

  private static byte[] magnitude(BigInteger number) {
    byte[] bytes = number.toByteArray();
    return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
  }
}
