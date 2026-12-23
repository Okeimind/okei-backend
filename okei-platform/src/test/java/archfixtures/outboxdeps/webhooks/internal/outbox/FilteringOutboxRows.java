package archfixtures.outboxdeps.webhooks.internal.outbox;

/** Isca em dois saltos: o escritor filtra por inscrição através do {@link TypeFilter}. */
public class FilteringOutboxRows {

  private final TypeFilter filter = new TypeFilter();

  public boolean write(String type) {
    return filter.subscribed(type);
  }
}
