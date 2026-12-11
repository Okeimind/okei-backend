package io.github.okeimind.devtools;

import java.security.PrivateKey;
import java.security.cert.X509Certificate;

/** Certificado de teste com a chave privada correspondente. */
public record IssuedCertificate(X509Certificate certificate, PrivateKey privateKey) {}
