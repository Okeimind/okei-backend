package io.github.okeimind.privacy.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * O guia {@code docs/dev/crypto.md} descreve o formato v1, as subchaves, a AAD v1 com o custo de
 * renomear coluna cifrada, os limites, a normalização que fica com quem chama, o que a cifra não
 * faz e o limite de zerar bytes na JVM. Os termos-chave ficam fixos aqui.
 */
class CryptoDocsTest {

  private static String guide() throws Exception {
    Path module = Path.of(System.getProperty("basedir", System.getProperty("user.dir")));
    return Files.readString(
        module.toAbsolutePath().getParent().resolve("docs/dev/crypto.md"), StandardCharsets.UTF_8);
  }

  @Test
  void guideDescribesTheFormatTheSubkeysAndTheAad() throws Exception {
    assertThat(guide())
        .contains(
            "0x01 || nonce (12) || cifrado || tag (16)",
            "AES-256-GCM",
            "trail-hmac-v1",
            "field-enc-v1",
            "image-enc-v1",
            "`organization_id`",
            "`account_id`",
            "`key_ref`",
            "id da linha",
            "tamanho do nome da tabela",
            "`[a-z0-9_]`",
            "1 a 63 bytes",
            "`evidence`",
            "`storage_key`",
            "renomear",
            "cifrar de novo");
  }

  @Test
  void guideDescribesTheLimitsTheFailuresAndWhatTheCipherDoesNotDo() throws Exception {
    assertThat(guide())
        .contains(
            "64 KiB",
            "20 MiB",
            "okei.crypto.field.max-size",
            "okei.crypto.image.max-size",
            "protege a memória",
            "MessageDigest.isEqual",
            "RFC 4231",
            "não normaliza",
            "Índice cego",
            "busca por igualdade",
            "SHA-256 da imagem",
            "JVM",
            "SecretKeySpec",
            "CiphertextAuthenticationException",
            "CiphertextFormatException",
            "InvalidBindingException",
            "CryptoInputRejectedException",
            "SignerKeyUnavailableException",
            "60 s",
            "STATISTICS 0");
  }
}
