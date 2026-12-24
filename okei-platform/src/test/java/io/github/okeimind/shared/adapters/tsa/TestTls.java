package io.github.okeimind.shared.adapters.tsa;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * TLS de teste para as espiãs HTTPS: um certificado autoassinado para {@code localhost}, {@code
 * 127.0.0.1} e os nomes de teste da guarda de DNS, gerado em memória a cada execução, com o
 * contexto do servidor e o do cliente que confia só nele. Usa a hora real do sistema só para a
 * validade do certificado TLS, que o cliente do JDK confere com a hora real.
 */
public final class TestTls {

  /** Nomes de teste da guarda de DNS, cobertos pelo certificado das espiãs. */
  public static final String REBINDING_HOST = "tsa-rebinding.example.com";

  public static final String PINNED_HOST = "tsa-pinned.test";

  /** Receptor de webhook de teste; o certificado cobre também os subdomínios dele. */
  public static final String HOOKS_HOST = "hooks.example.com";

  private static volatile TestTls instance;

  public final SSLContext server;
  public final SSLContext client;

  private TestTls() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048, new SecureRandom());
      KeyPair keys = generator.generateKeyPair();
      Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
      X500Name name = new X500Name("CN=localhost, O=okei TESTE");
      JcaX509v3CertificateBuilder builder =
          new JcaX509v3CertificateBuilder(
              name,
              BigInteger.valueOf(new SecureRandom().nextLong() & Long.MAX_VALUE)
                  .add(BigInteger.ONE),
              Date.from(now.minus(1, ChronoUnit.DAYS)),
              Date.from(now.plus(1, ChronoUnit.DAYS)),
              name,
              keys.getPublic());
      builder.addExtension(
          Extension.subjectAlternativeName,
          false,
          new GeneralNames(
              new GeneralName[] {
                new GeneralName(GeneralName.dNSName, "localhost"),
                new GeneralName(GeneralName.dNSName, REBINDING_HOST),
                new GeneralName(GeneralName.dNSName, PINNED_HOST),
                new GeneralName(GeneralName.dNSName, HOOKS_HOST),
                new GeneralName(GeneralName.dNSName, "*." + HOOKS_HOST),
                new GeneralName(GeneralName.iPAddress, "127.0.0.1")
              }));
      X509Certificate certificate =
          new JcaX509CertificateConverter()
              .getCertificate(
                  builder.build(
                      new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
      char[] password = Long.toHexString(new SecureRandom().nextLong()).toCharArray();
      KeyStore keyStore = KeyStore.getInstance("PKCS12");
      keyStore.load(null, null);
      keyStore.setKeyEntry("tls", keys.getPrivate(), password, new X509Certificate[] {certificate});
      KeyManagerFactory keyManagers =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keyManagers.init(keyStore, password);
      server = SSLContext.getInstance("TLS");
      server.init(keyManagers.getKeyManagers(), null, null);

      KeyStore trustStore = KeyStore.getInstance("PKCS12");
      trustStore.load(null, null);
      trustStore.setCertificateEntry("tls", certificate);
      TrustManagerFactory trustManagers =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trustManagers.init(trustStore);
      client = SSLContext.getInstance("TLS");
      client.init(null, trustManagers.getTrustManagers(), null);
    } catch (Exception e) {
      throw new IllegalStateException("could not set up test TLS", e);
    }
  }

  public static TestTls get() {
    TestTls current = instance;
    if (current == null) {
      synchronized (TestTls.class) {
        current = instance;
        if (current == null) {
          current = new TestTls();
          instance = current;
        }
      }
    }
    return current;
  }
}
