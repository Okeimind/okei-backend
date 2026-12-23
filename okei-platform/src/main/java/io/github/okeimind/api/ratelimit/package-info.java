/**
 * Limite de requisições da {@code /v1} por credencial: um balde de fichas por credencial, com o
 * estado na tabela {@code rate_limit_bucket} do PostgreSQL, compartilhado por todas as instâncias
 * do papel {@code api}. O limitador roda depois da autenticação e antes do controller, responde 429
 * {@code rate_limited} com {@code Retry-After} e escreve os cabeçalhos de limite restante. Com o
 * armazenamento fora do ar ou lento, a requisição segue sem limite. Guia em {@code
 * docs/dev/rate-limit.md}.
 */
@NullMarked
package io.github.okeimind.api.ratelimit;

import org.jspecify.annotations.NullMarked;
