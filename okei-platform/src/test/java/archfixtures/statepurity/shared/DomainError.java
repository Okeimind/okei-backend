package archfixtures.statepurity.shared;

public class DomainError extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public DomainError(String message) {
    super(message);
  }
}
