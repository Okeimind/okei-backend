/**
 * Keystore separado do spike: chaves de signatário embrulhadas por uma KEK de dados, a KEK de dados
 * embrulhada por um KMS em processo, subchaves por HKDF e caches com validade de 60 s.
 */
@NullMarked
package io.github.okeimind.spikes.s2.keystore;

import org.jspecify.annotations.NullMarked;
