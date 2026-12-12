/**
 * Log de aplicação em JSON, com uma linha por evento, campos de uma allowlist e e-mail e telefone
 * mascarados. O {@code logback-spring.xml} liga o {@link AllowlistJsonFormatter} ao encoder de log
 * estruturado do Spring Boot.
 */
@NullMarked
package io.github.okeimind.ops.logging;

import org.jspecify.annotations.NullMarked;
