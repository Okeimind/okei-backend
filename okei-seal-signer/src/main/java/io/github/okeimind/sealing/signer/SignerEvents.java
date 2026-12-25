package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import java.util.EnumMap;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;

/**
 * Log do processo. Os métodos só aceitam valores de lista fixa e ids: não há como passar texto
 * recebido, exceção, caminho ou material de chave.
 */
final class SignerEvents {

  /** Motivo de um pedido, ou de uma conexão já autenticada, que terminou sem assinatura. */
  enum Reason {
    /** O prazo da leitura do pedido acabou. */
    READ_TIMEOUT,
    /** A conexão caiu antes do fim. */
    CONNECTION_FAILED,
    /** O limite de conexões autenticadas foi atingido. */
    CONNECTION_LIMIT,
    /** Pedido fora do contrato. */
    MALFORMED_REQUEST,
    /** Pedido do outro ambiente. */
    WRONG_ENVIRONMENT,
    /** O registro não foi gravado. */
    LOG_WRITE_FAILED,
    /** O registro foi gravado e a assinatura falhou. */
    SIGNING_FAILED,
    /** Erro inesperado. */
    INTERNAL_ERROR
  }

  static final String LOGGER_NAME = "io.github.okeimind.sealing.signer";

  private final System.Logger logger;
  private final SealEnvironment environment;
  private final Map<HandshakeRefusal, LongAdder> refusedHandshakes;

  SignerEvents(SealEnvironment environment) {
    // Já na subida: carregar o JMX demora, e a primeira recusa não pode esperar por isso.
    this(environment, System.getLogger(LOGGER_NAME), HandshakeMetrics.counters(environment));
  }

  private SignerEvents(
      SealEnvironment environment,
      System.Logger logger,
      Map<HandshakeRefusal, LongAdder> refusedHandshakes) {
    this.environment = environment;
    this.logger = logger;
    this.refusedHandshakes = refusedHandshakes;
  }

  /** Sem linha nem contador, para o que não é atendimento. */
  static SignerEvents silent(SealEnvironment environment) {
    Map<HandshakeRefusal, LongAdder> unread = new EnumMap<>(HandshakeRefusal.class);
    for (HandshakeRefusal reason : HandshakeRefusal.values()) {
      unread.put(reason, new LongAdder());
    }
    return new SignerEvents(environment, new Silence(), unread);
  }

  private static final class Silence implements System.Logger {

    @Override
    public String getName() {
      return LOGGER_NAME;
    }

    @Override
    public boolean isLoggable(Level level) {
      return false;
    }

    @Override
    public void log(Level level, ResourceBundle bundle, String message, Throwable thrown) {}

    @Override
    public void log(Level level, ResourceBundle bundle, String format, Object... values) {}
  }

  void ready(int port) {
    logger.log(System.Logger.Level.INFO, line("signer_ready") + " port=" + port);
  }

  void stopped() {
    logger.log(System.Logger.Level.INFO, line("signer_stopped"));
  }

  void failed(SealSignerServer.Failure failure) {
    logger.log(System.Logger.Level.ERROR, line(failure.event()));
  }

  void signed(UUID requestId, SignRequest request) {
    logger.log(
        System.Logger.Level.INFO,
        line("signature_issued") + " request_id=" + requestId + ids(request));
  }

  void countRefused(HandshakeRefusal reason) {
    refusedHandshakes.get(reason).increment();
  }

  void handshakesRefused(HandshakeRefusal reason, long count) {
    logger.log(
        System.Logger.Level.WARNING,
        line("handshakes_refused") + " reason=" + reason + " count=" + count);
  }

  void refused(Reason reason) {
    logger.log(System.Logger.Level.WARNING, line("connection_refused") + " reason=" + reason);
  }

  void refused(Reason reason, SignRequest request) {
    logger.log(
        System.Logger.Level.WARNING,
        line("signature_refused") + " reason=" + reason + ids(request));
  }

  void failedAfterRecord(UUID requestId, SignRequest request) {
    logger.log(
        System.Logger.Level.ERROR,
        line("signature_refused")
            + " reason="
            + Reason.SIGNING_FAILED
            + " request_id="
            + requestId
            + ids(request));
  }

  private String line(String event) {
    return "event=" + event + " environment=" + environment.id();
  }

  private static String ids(SignRequest request) {
    return " document_id=" + request.documentId() + " job_id=" + request.jobId();
  }
}
