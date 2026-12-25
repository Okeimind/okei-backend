package io.github.okeimind.sealing.signer;

import io.github.okeimind.sealing.protocol.ProtocolException;
import io.github.okeimind.sealing.protocol.SealEnvironment;
import io.github.okeimind.sealing.protocol.SignRequest;
import io.github.okeimind.sealing.protocol.SignRequestCodec;
import io.github.okeimind.sealing.protocol.SignResponse;
import io.github.okeimind.sealing.protocol.SignResult;
import java.util.UUID;

/**
 * Atende um pedido, nesta ordem: confere, registra e assina. Sem registro gravado não há
 * assinatura; uma falha ao assinar deixa o registro.
 */
final class SignRequestHandler {

  private final SealEnvironment environment;
  private final SignatureRecorder recorder;
  private final DigestSigning signer;
  private final SignerEvents events;

  SignRequestHandler(
      SealEnvironment environment,
      SignatureRecorder recorder,
      DigestSigning signer,
      SignerEvents events) {
    this.environment = environment;
    this.recorder = recorder;
    this.signer = signer;
    this.events = events;
  }

  SignResponse handle(byte[] message) {
    SignRequest request;
    try {
      request = SignRequestCodec.decode(message);
    } catch (ProtocolException e) {
      events.refused(SignerEvents.Reason.MALFORMED_REQUEST);
      return SignResponse.refused(SignResult.REQUEST_REFUSED);
    }
    if (request.environment() != environment) {
      events.refused(SignerEvents.Reason.WRONG_ENVIRONMENT, request);
      return SignResponse.refused(SignResult.REQUEST_REFUSED);
    }
    UUID requestId;
    try {
      requestId = recorder.record(request);
    } catch (RuntimeException e) {
      events.refused(SignerEvents.Reason.LOG_WRITE_FAILED, request);
      LostClass.rethrow(e);
      return SignResponse.refused(SignResult.UNAVAILABLE);
    }
    try {
      SignResponse response =
          SignResponse.signed(signer.sign(request.algorithm(), request.digest()));
      events.signed(requestId, request);
      return response;
    } catch (RuntimeException e) {
      events.failedAfterRecord(requestId, request);
      LostClass.rethrow(e);
      return SignResponse.refused(SignResult.UNAVAILABLE);
    }
  }
}
