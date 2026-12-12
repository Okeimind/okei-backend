package io.github.okeimind.files;

/** Classe de dado do objeto. Cada classe tem bucket, retenção e cifra próprios. */
public enum DataClass {
  /** Documento original, pré-selo e final. */
  DOCUMENTS("documents"),
  /** Manifesto avulso selado. */
  MANIFESTS("manifests"),
  /** Imagens de evidência, cifradas pela aplicação antes da gravação. */
  EVIDENCE_IMAGES("evidence-images"),
  /** Checkpoints da trilha e lápides de chave. */
  ANCHORS("anchors");

  private final String value;

  DataClass(String value) {
    this.value = value;
  }

  /** Valor gravado na coluna {@code data_class}. */
  public String value() {
    return value;
  }

  /** Converte o valor da coluna {@code data_class}. */
  public static DataClass fromValue(String value) {
    for (DataClass dataClass : values()) {
      if (dataClass.value.equals(value)) {
        return dataClass;
      }
    }
    throw new IllegalArgumentException("Unknown data class: " + value);
  }
}
