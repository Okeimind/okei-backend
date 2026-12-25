/**
 * Saída HTTP da plataforma: a política única de endereços ({@code AddressPolicy}), o leitor estrito
 * da URL ({@code OutboundUrl}), a guarda da conexão e o cliente HTTP único ({@code OutboundHttp}).
 * Nenhuma outra classe de produção cria cliente HTTP nem abre soquete; as exceções são os
 * adaptadores que falam com endpoint fixo de configuração. Guia em {@code
 * docs/dev/outbound-http.md}.
 */
@NullMarked
package io.github.okeimind.shared.outbound;

import org.jspecify.annotations.NullMarked;
