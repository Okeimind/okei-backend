package archfixtures.secretcompare.iam.internal;

import java.nio.ByteBuffer;

/** Isca: compara o hash por {@code ByteBuffer.equals}. */
public class BufferCheck {

  boolean check(byte[] presented, byte[] stored) {
    return ByteBuffer.wrap(presented).equals(ByteBuffer.wrap(stored));
  }
}
