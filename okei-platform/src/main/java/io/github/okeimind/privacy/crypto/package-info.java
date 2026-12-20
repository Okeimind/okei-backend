/**
 * HMAC da trilha e cifra de campo e de imagem com as subchaves do signatário. As subchaves vêm só
 * do {@link io.github.okeimind.privacy.KeyService}, são derivadas a cada uso e zeradas no fim;
 * nenhum método público recebe ou devolve chave. O formato e a AAD estão em {@code
 * docs/dev/crypto.md}.
 */
@NullMarked
package io.github.okeimind.privacy.crypto;

import org.jspecify.annotations.NullMarked;
