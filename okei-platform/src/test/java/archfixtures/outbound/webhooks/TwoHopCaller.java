package archfixtures.outbound.webhooks;

/** Isca em dois saltos: não cita nenhum tipo proibido e chega ao cliente por outra classe. */
public final class TwoHopCaller {

  public AutoCloseable open() {
    return ClientCreator.open();
  }
}
