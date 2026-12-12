/**
 * Adaptador da {@code TimestampPort} sobre a TSA RFC 3161. O pedido sai pelo {@code
 * OnlineTSPSource} do DSS, com um carregador de dados próprio sobre o Apache HttpClient 5 (prazo,
 * limite de tamanho, sem redirecionamento, HTTP Basic opcional), e a resposta é conferida com o
 * Bouncy Castle. Configuração em {@code okei.tsa.*}; o bean existe só nos perfis {@code worker} e
 * {@code seal}.
 */
@NullMarked
package io.github.okeimind.shared.adapters.tsa;

import org.jspecify.annotations.NullMarked;
