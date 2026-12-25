package io.github.okeimind.sealing.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A resposta leva o código e, só no sucesso, a assinatura com tamanho declarado e teto. */
class SignResponseCodecTest {

  private static byte[] signature(int length) {
    byte[] signature = new byte[length];
    for (int i = 0; i < length; i++) {
      signature[i] = (byte) (i * 7 + 1);
    }
    return signature;
  }

  private static byte[] message(int result, int declared, int actual) {
    byte[] message = new byte[3 + actual];
    message[0] = (byte) result;
    message[1] = (byte) (declared >> 8);
    message[2] = (byte) declared;
    System.arraycopy(signature(actual), 0, message, 3, actual);
    return message;
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 256, 384, 512, 1024})
  void signedResponseCarriesTheDeclaredLengthAndTheSignature(int length) throws IOException {
    byte[] encoded = SignResponseCodec.encode(SignResponse.signed(signature(length)));

    assertThat(encoded).isEqualTo(message(1, length, length));
    assertThat(SignResponseCodec.decode(encoded).signature()).isEqualTo(signature(length));
    assertThat(SignResponseCodec.read(new ByteArrayInputStream(encoded)).signature())
        .isEqualTo(signature(length));
  }

  @Test
  void refusalsAreOneByte() throws IOException {
    assertThat(SignResponseCodec.encode(SignResponse.refused(SignResult.REQUEST_REFUSED)))
        .containsExactly(2);
    assertThat(SignResponseCodec.encode(SignResponse.refused(SignResult.UNAVAILABLE)))
        .containsExactly(3);
    assertThat(SignResponseCodec.decode(new byte[] {2}))
        .isEqualTo(SignResponse.refused(SignResult.REQUEST_REFUSED));
    assertThat(SignResponseCodec.read(new ByteArrayInputStream(new byte[] {3})))
        .isEqualTo(SignResponse.refused(SignResult.UNAVAILABLE));
  }

  @Test
  void responseHasOnlyTheResultAndTheSignature() {
    assertThat(
            Arrays.stream(SignResponse.class.getRecordComponents()).map(RecordComponent::getName))
        .containsExactly("result", "signature");
    assertThat(
            Arrays.stream(SignResponse.class.getRecordComponents())
                .map(component -> component.getType().getSimpleName()))
        .containsExactly("SignResult", "byte[]");
    assertThat(SignResult.values())
        .containsExactly(SignResult.SIGNED, SignResult.REQUEST_REFUSED, SignResult.UNAVAILABLE);
  }

  @Test
  void theCeilingCoversRsa8192() {
    assertThat(SignResponse.MAX_SIGNATURE_LENGTH).isEqualTo(1024);
    assertThat(SignResponseCodec.MAX_LENGTH).isEqualTo(1027);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1025, 2048, 0x8000, 0xFFFF})
  void declaredLengthOutOfBoundsIsRefused(int declared) {
    byte[] message = message(1, declared, declared);

    assertThatThrownBy(() -> SignResponseCodec.decode(message))
        .isInstanceOf(ProtocolException.class)
        .hasMessage("signature length is out of bounds");
    assertThatThrownBy(() -> SignResponseCodec.read(new ByteArrayInputStream(message)))
        .isInstanceOf(ProtocolException.class)
        .hasMessage("signature length is out of bounds");
  }

  @Test
  void streamIsNotReadPastTheLengthFieldWhenItIsOutOfBounds() {
    int[] read = {0};
    InputStream counted =
        new InputStream() {
          private final InputStream source = new ByteArrayInputStream(message(1, 1025, 1025));

          @Override
          public int read() throws IOException {
            read[0]++;
            return source.read();
          }
        };

    assertThatThrownBy(() -> SignResponseCodec.read(counted)).isInstanceOf(ProtocolException.class);
    assertThat(read[0]).isEqualTo(3);
  }

  static Stream<byte[]> malformed() {
    return Stream.of(
        new byte[0],
        new byte[] {1},
        new byte[] {1, 0},
        message(1, 256, 255),
        message(1, 256, 257),
        new byte[] {2, 0},
        new byte[] {3, 'e', 'r', 'r', 'o'});
  }

  @ParameterizedTest
  @MethodSource("malformed")
  void truncatedMessagesAndLeftoverBytesAreRefused(byte[] message) {
    assertThatThrownBy(() -> SignResponseCodec.decode(message))
        .isInstanceOf(ProtocolException.class)
        .hasMessage("message does not have the fixed length");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 4, 0x48, 0xFF})
  void unknownResultIsRefused(int result) {
    assertThatThrownBy(() -> SignResponseCodec.decode(new byte[] {(byte) result}))
        .isInstanceOf(ProtocolException.class)
        .hasMessage("unknown result code");
  }

  @ParameterizedTest
  @EnumSource(
      value = SignResult.class,
      names = {"REQUEST_REFUSED", "UNAVAILABLE"})
  void aRefusalNeverCarriesASignature(SignResult result) {
    assertThatThrownBy(() -> new SignResponse(result, new byte[] {1}))
        .isInstanceOf(ProtocolException.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1025})
  void signedResponseIsNotBuiltOutOfBounds(int length) {
    assertThatThrownBy(() -> SignResponse.signed(new byte[length]))
        .isInstanceOf(ProtocolException.class);
  }
}
