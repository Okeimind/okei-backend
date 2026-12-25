/**
 * Processo {@code seal-signer}: guarda a chave do certificado de selo e assina digests para o papel
 * {@code seal} do mesmo ambiente. Um processo por ambiente, sem Spring, sem banco e sem parser de
 * PDF; só o JDK e o {@code okei-signer-protocol}.
 *
 * <p>Nenhum tipo daqui aceita nem devolve nulo, salvo onde o javadoc diz. O pacote não leva
 * {@code @NullMarked} porque o classpath de runtime é uma lista fixa, sem o JSpecify.
 */
package io.github.okeimind.sealing.signer;
