package io.github.okeimind.sealing.protocol;

/**
 * Marca dos certificados emitidos por uma AC de teste do projeto: uma extensão não crítica com um
 * OID reservado, no arco {@code 2.25} (um UUID escrito como OID, sem registro). O valor da extensão
 * é um {@code UTF8String} com a AC que emitiu ({@link Origin}).
 *
 * <p>Aqui ficam só os textos. Quem emite e quem confere tem código próprio, porque este módulo não
 * lê certificado.
 */
public final class TestCertificateMarker {

  /** OID da extensão: o UUID {@code 6190803b-64ee-4fd1-a343-be04c736c2ee} no arco 2.25. */
  public static final String OID = "2.25.129685407192893312866876761888538411758";

  /** AC de teste que emitiu o certificado. A lista é fechada. */
  public enum Origin {
    /** A AC do {@code okei-devtools}, gerada em cada máquina e em cada teste. */
    DEVTOOLS("okei-devtools"),
    /** A AC de teste própria do ambiente de integração. */
    INTEGRATION("okei-integration"),
    /** A AC de teste do ambiente {@code sandbox}. */
    SANDBOX("okei-sandbox");

    private final String id;

    Origin(String id) {
      this.id = id;
    }

    /** Texto do {@code UTF8String} da extensão. */
    public String id() {
      return id;
    }
  }

  private TestCertificateMarker() {}
}
