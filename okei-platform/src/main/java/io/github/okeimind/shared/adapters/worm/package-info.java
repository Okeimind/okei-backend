/**
 * Adaptadores da {@code WormPort}: o do provedor, sobre a API S3 com Object Lock e um bucket por
 * ambiente, só fora do modo local, e o local, um diretório em que cada chave recebe um arquivo uma
 * vez, com a regra no código, só no modo local.
 */
@NullMarked
package io.github.okeimind.shared.adapters.worm;

import org.jspecify.annotations.NullMarked;
