/**
 * Adaptador da {@code StoragePort} para storage S3-compatível, com o AWS SDK v2. Um cliente por
 * rota de {@code storage_location}; as credenciais e o prazo da URL pré-assinada vêm de {@code
 * okei.storage.s3.*}.
 */
@NullMarked
package io.github.okeimind.files.adapters.s3;

import org.jspecify.annotations.NullMarked;
