package archfixtures.outboxpayload.audit;

/** Retorno do append, da interface pública da trilha. */
public record AppendedEvent(long seq, String type) {}
