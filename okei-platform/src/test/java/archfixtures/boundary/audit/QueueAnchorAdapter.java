package archfixtures.boundary.audit;

/** Isca: adaptador de {@code audit} na raiz do pacote, ao lado da porta que implementa. */
public class QueueAnchorAdapter implements AnchorPort {

  @Override
  public void publish(String checkpoint) {}
}
