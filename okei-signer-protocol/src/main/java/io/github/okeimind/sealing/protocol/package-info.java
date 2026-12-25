/**
 * Contrato entre o papel {@code seal} e o {@code seal-signer}: o pedido e a resposta de tamanho
 * limitado, os codecs dos dois e a marca dos certificados de teste. Só o JDK, sem dependência.
 *
 * <p>Nenhum tipo daqui aceita nem devolve nulo, salvo onde o javadoc diz. O pacote não leva
 * {@code @NullMarked} porque o módulo não pode ter dependência, nem a do JSpecify.
 */
package io.github.okeimind.sealing.protocol;
