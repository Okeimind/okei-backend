package io.github.okeimind.privacy.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.okeimind.privacy.KeyEnvironment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 100 threads ao mesmo tempo: 50 com a mesma chave e 50 com uma chave cada, 10.000 operações ao
 * todo entre HMAC, cifra e decifra de campo e de imagem pequena. Cada thread usa valores próprios e
 * confere cada resultado com o esperado: uma instância de {@code Mac} ou de {@code Cipher}
 * compartilhada entre threads troca ou corrompe resultados, e é isso que o teste detecta.
 */
class CryptoConcurrencyTest {

  private static final int THREADS = 100;
  private static final int OPERATIONS_PER_THREAD = 100;

  @Test
  void hundredThreadsGetEachTheirOwnCorrectResults() throws Exception {
    CryptoFixture fixture = new CryptoFixture();
    SubkeyLease lease = new SubkeyLease(fixture.keys, SubkeyLease.Observer.NONE);
    TrailHmac hmac = new TrailHmac(lease, TrailHmac.CONSTANT_TIME);
    FieldCrypto field = new FieldCrypto(lease, FieldCrypto.DEFAULT_MAX_BYTES);
    ImageCrypto image = new ImageCrypto(lease, ImageCrypto.DEFAULT_MAX_BYTES);
    UUID account = UUID.randomUUID();
    UUID shared = fixture.newKey(account, KeyEnvironment.PRODUCTION);
    List<UUID> keys = new ArrayList<>();
    for (int t = 0; t < THREADS; t++) {
      keys.add(
          t < THREADS / 2 ? shared : fixture.newKey(UUID.randomUUID(), KeyEnvironment.SANDBOX));
    }
    // HMAC esperado de cada valor, calculado antes, numa thread só
    Map<String, String> expectedHmac = new ConcurrentHashMap<>();
    for (int t = 0; t < THREADS; t++) {
      for (int i = 0; i < OPERATIONS_PER_THREAD; i += 5) {
        String value = value(t, i);
        expectedHmac.put(t + ":" + i, hmac.hmac(keys.get(t), value));
      }
    }

    AtomicInteger operations = new AtomicInteger();
    List<String> failures = java.util.Collections.synchronizedList(new ArrayList<>());
    CountDownLatch start = new CountDownLatch(1);
    List<Thread> threads = new ArrayList<>();
    for (int t = 0; t < THREADS; t++) {
      int thread = t;
      UUID keyRef = keys.get(t);
      threads.add(
          Thread.ofPlatform()
              .start(() -> {
                try {
                  start.await();
                  run(thread, keyRef, hmac, field, image, expectedHmac, operations, failures);
                } catch (Throwable e) {
                  failures.add(thread + ": " + e.getClass().getSimpleName());
                }
              }));
    }
    start.countDown();
    for (Thread thread : threads) {
      assertThat(thread.join(java.time.Duration.ofMinutes(2))).isTrue();
    }

    assertThat(failures).isEmpty();
    assertThat(operations).hasValue(THREADS * OPERATIONS_PER_THREAD);
  }

  private static void run(
      int thread,
      UUID keyRef,
      TrailHmac hmac,
      FieldCrypto field,
      ImageCrypto image,
      Map<String, String> expectedHmac,
      AtomicInteger operations,
      List<String> failures) {
    FieldBinding fieldBinding =
        new FieldBinding(
            KeyEnvironment.PRODUCTION,
            UUID.randomUUID(),
            UUID.randomUUID(),
            keyRef,
            "signer",
            "email_enc",
            UUID.randomUUID());
    ImageBinding imageBinding =
        new ImageBinding(
            KeyEnvironment.PRODUCTION,
            UUID.randomUUID(),
            UUID.randomUUID(),
            keyRef,
            UUID.randomUUID());
    for (int i = 0; i < OPERATIONS_PER_THREAD; i += 5) {
      String value = value(thread, i);
      if (!hmac.hmac(keyRef, value).equals(expectedHmac.get(thread + ":" + i))) {
        failures.add(thread + ":" + i + " hmac");
      }
      byte[] sealed = field.encrypt(fieldBinding, value);
      if (!field.decrypt(fieldBinding, sealed).equals(value)) {
        failures.add(thread + ":" + i + " field");
      }
      byte[] picture = picture(thread, i);
      byte[] sealedPicture = image.encrypt(imageBinding, picture);
      if (!Arrays.equals(image.decrypt(imageBinding, sealedPicture), picture)) {
        failures.add(thread + ":" + i + " image");
      }
      operations.addAndGet(5);
    }
  }

  private static String value(int thread, int index) {
    return "signer" + thread + "-" + index + "@example.com";
  }

  private static byte[] picture(int thread, int index) {
    byte[] bytes = new byte[256];
    Arrays.fill(bytes, (byte) thread);
    bytes[0] = (byte) index;
    bytes[255] = (byte) (thread ^ index);
    return bytes;
  }
}
