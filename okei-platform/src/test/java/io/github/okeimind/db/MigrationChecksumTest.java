package io.github.okeimind.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Trava das migrações publicadas: nenhuma muda depois de entrar na cadeia, porque o Flyway recusa a
 * editada em todo banco que já a aplicou. A lista fica fixa aqui e nunca é gerada pelo teste.
 *
 * <p>Se este teste acusa uma migração alterada, desfaça a edição e escreva outra migração. Quem
 * cria uma migração acrescenta a linha dela no mesmo commit ({@code shasum -a 256} no arquivo).
 *
 * <p>A versão nova é maior que a última publicada da cadeia. O Flyway roda sem {@code outOfOrder}:
 * num banco que já passou dela, uma versão menor faz a migração falhar. Por isso as versões puladas
 * também ficam numa lista, e nenhuma delas volta a ser usada.
 */
class MigrationChecksumTest {

  /** SHA-256 e arquivo de cada migração publicada, por cadeia e na ordem das versões. */
  private static final String PUBLISHED =
      """
      1d1bfd3abf2a297dfd605fdb259d23d099b4e4c41f892cc696561284b89359e0  migration/V1__baseline_roles.sql
      1f764d31fcffa23028fcd6b4d203721ad72bdff6660334e6f5c90c6a7a2f80e1  migration/V2__jobs.sql
      ab90cc6828a6bb9db990c6512ccecd49d02f04397b71e62cc4f0b84a894ee037  migration/V3__storage_location.sql
      6a80cd72e65a74d561c9654d23673fef76580235fec664acdfcbd0ce1b41dd6c  migration/V4__storage_location_normalized_endpoint.sql
      94e366d5a63260e344f31030a9ecd24451adc7c7b273f6b5f4f2c4072bed8f03  migration/V5__tenancy.sql
      4a7f97b2514531f863d2d8f59ef0638438e0e82df64f6a66f19f1a0f047803ab  migration/V6__bootstrap_and_queue_functions.sql
      29820bf437f91137f8b1c648e60ad9c231b59125c8f831068341a6ddc5b13500  migration/V7__api_credential.sql
      f018532fadec2abfe9d9751ef7c708632e443cae48be6537af78000662ad2047  migration/V10__envelopes.sql
      563e9869d2fe184bc8f4fa25a35c8f033d39bd75e8799c6a7fb9bf2a6c002b17  migration/V11__audit_trail.sql
      632847148f997cc37832cb77ecd89c765499ca9b4926eb0068fc61d3e3a46db8  migration/V12__signer_key_tombstone.sql
      7d31ef130d1606c1ae40562f0a63fad8b8b72586e4c766f008e0afb4102bfc89  migration/V13__idempotency.sql
      64e594d97b62d80382a0a92872a921900089dbe36fc8b90ab63f51577549c220  migration/V14__file_storage_location_environment.sql
      662c3fc2a1ee269546ec07bca12eb05b8f44d299e62613d34c3860abe75b8d2a  migration/V15__anchor_checkpoint_job.sql
      127a706369517393ff7aa4a2199f4ad4f2042295dbd46ee70e467a22d28c1194  migration/V16__list_destroyed_key_events.sql
      6d0fb91c7ad8604b5ea9df029e3d13af4f3183470205f975efbe17e9c6d196dc  migration/V19__outbox_event.sql
      45ec374649d961c7927afa416f9c38ad0f1f1364f1e670b7e869ddea5a669044  migration/V21__rate_limit_bucket.sql
      a25949d3e2f9ec380d1adbc30590dccd1695b3d300eff0e6c6596b88fb1fd985  migration/V22__operator_and_ops_role.sql
      190a936bd2b75561c842280e1ae7201741271fd356513d0ebd37a7230352ab0c  migration/V23__control_run.sql
      dd5c429eb33d5fa4b7512acffc2c8e353916e8b16a31f44be526d167378da67c  migration/V24__notification.sql
      36a45bfc8c054516edcceb6fa49b52985bc079c7c1eece9a0ce2a570dad42f59  migration/V27__release_unstarted_job.sql
      fd990045db5ee90a348bcd71f9728fe8961a7afbf5896de8a51141f913c036e3  migration/V28__runtime_role_timeouts.sql
      0bb5e19e11048f7068af010784c91e3b4c15274d4e30b6cf2818f269966523da  migration/V29__api_credential_writes.sql
      259543bcbf4043e677c11f193d758488f47fb32435bf9197cd64fec993c855aa  keystore/V1__keystore.sql
      60e942899c5d34db8d3bca6b48449c34eae39d9225745178f5338ebc442238e2  keystore/V2__destroy_signer_key.sql
      56f6efcf13624ce53871dac6c843cf71a2a2c7428e988b77ad3d4ca1d2d45ffb  keystore/V3__rewrite_role.sql
      c2fb412c5cc25cd5690ab2fa739489a49631cc590dfb7a12b0c653c66b9b057c  keystore/V4__secret_column_statistics.sql
      60aa125b9afcbf80d73d2580e99b63dab1e5c0c564b3502e418deac96170b8c5  keystore/V5__rewrite_rounds_and_runtime_timeouts.sql
      1997c991238a3beda4b83193c9eb1730971882386b8b0bee0fc70caa4ce4de93  keystore/V6__signer_key_hash_partitions.sql
      a8e8f9685a5342576c7b0536862e2bba30e50ba5e158b677a66e0a8d1884886d  keystore/V7__secret_statistics_without_partition_locks.sql
      9bd06dda9be17c30a1cf7bf29d551f8018dd0c768edbfaad23f164b76a18eaf1  keystore/V8__wal_cycle.sql
      90c22e0ce39bc419cd1b4f28023033a8a61509bb77cfb5f4e67e052bac26628e  keystore/V9__wal_cycle_grants_check.sql
      62d9688889a6172f0cd075ca4b7a8e3927692cfa3b662e2d09f08e7be6a878b2  keystore/V10__maintenance_run_database_time.sql
      d8f92257376311c6f2d178ea78d0dae970322fb118da9df0e40a247eff478fd7  keystore/V12__runtime_role_timeouts.sql
      """;

  /**
   * Versões puladas abaixo da última publicada, por cadeia. A 25 e a 26 são provisórias: estão
   * reservadas a outras branches e saem daqui no merge.
   */
  private static final Map<String, Set<Integer>> SKIPPED =
      Map.of("migration", Set.of(8, 9, 17, 18, 20, 25, 26), "keystore", Set.of(11));

  private static Map<String, String> published() {
    Map<String, String> published = new TreeMap<>();
    for (String line : PUBLISHED.strip().split("\n")) {
      String[] columns = line.strip().split("\\s+");
      assertThat(published.put(columns[1], columns[0])).as(columns[1]).isNull();
    }
    return published;
  }

  /** Arquivo mudado, sumido ou novo sem linha na lista, com a versão no texto. */
  private static List<String> differences(
      Map<String, byte[]> files, Map<String, String> published) {
    List<String> differences = new ArrayList<>();
    published.forEach((file, sha256) -> {
      byte[] content = files.get(file);
      if (content == null) {
        differences.add("V" + MigrationFiles.version(file) + " removed: " + file);
      } else if (!sha256(content).equals(sha256)) {
        differences.add("V" + MigrationFiles.version(file) + " changed: " + file);
      }
    });
    files.keySet().stream()
        .filter(file -> !published.containsKey(file))
        .forEach(file ->
            differences.add("V" + MigrationFiles.version(file) + " without a line: " + file));
    return differences;
  }

  /** Versão pulada que voltou, repetida, ou pulada sem estar na lista. */
  private static List<String> versionsOutOfOrder(Set<String> files) {
    List<String> outOfOrder = new ArrayList<>();
    for (String chain : MigrationFiles.CHAINS) {
      Set<Integer> skipped = SKIPPED.getOrDefault(chain, Set.of());
      Set<Integer> versions = new TreeSet<>();
      for (String file : files) {
        if (!file.startsWith(chain + "/")) {
          continue;
        }
        int version = MigrationFiles.version(file);
        if (!versions.add(version)) {
          outOfOrder.add("V" + version + " repeated: " + file);
        } else if (skipped.contains(version)) {
          outOfOrder.add("V" + version + " is not above the last published version: " + file);
        }
      }
      for (int version = 1; version < Collections.max(versions); version++) {
        if (!versions.contains(version) && !skipped.contains(version)) {
          outOfOrder.add("V" + version + " skipped without being in the list: " + chain);
        }
      }
    }
    return outOfOrder;
  }

  private static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void publishedMigrationsNeverChange() throws IOException {
    assertThat(differences(MigrationFiles.contents(), published()))
        .as("migração publicada não muda; escreva outra (docs/dev/implantacao-das-migracoes.md)")
        .isEmpty();
  }

  /** Iscas sobre uma cópia dos arquivos: um espaço a mais, um arquivo sumido e um novo. */
  @Test
  void checkPointsToAChangedARemovedAndANewMigration() throws IOException {
    Map<String, byte[]> files = MigrationFiles.contents();
    String changed = "keystore/V2__destroy_signer_key.sql";
    files.put(
        changed,
        (new String(files.get(changed), StandardCharsets.UTF_8) + " ")
            .getBytes(StandardCharsets.UTF_8));
    files.remove("migration/V2__jobs.sql");
    files.put("migration/V900__bait.sql", new byte[0]);

    assertThat(differences(files, published()))
        .containsExactly(
            "V2 changed: keystore/V2__destroy_signer_key.sql",
            "V2 removed: migration/V2__jobs.sql",
            "V900 without a line: migration/V900__bait.sql");
  }

  @Test
  void newVersionsComeAfterTheLastPublishedOne() throws IOException {
    assertThat(versionsOutOfOrder(MigrationFiles.contents().keySet()))
        .as("versão nova é maior que a última da cadeia (docs/dev/implantacao-das-migracoes.md)")
        .isEmpty();
  }

  /** Iscas com a linha do checksum já na lista: ela não basta para usar uma versão pulada. */
  @Test
  void checkPointsToAVersionBelowTheLastPublishedOne() throws IOException {
    assertBaitsAreRefused(MigrationFiles.contents(), published());
  }

  /** A próxima migração de cada cadeia, com a linha dela, passa e não estraga as iscas. */
  @Test
  void theNextMigrationOfEachChainOnlyNeedsItsLineInTheList() throws IOException {
    Map<String, byte[]> files = MigrationFiles.contents();
    Map<String, String> published = published();
    for (String chain : MigrationFiles.CHAINS) {
      publish(chain + "/V" + (lastVersion(files, chain) + 1) + "__coming.sql", files, published);
    }

    assertThat(differences(files, published)).isEmpty();
    assertThat(versionsOutOfOrder(files.keySet())).isEmpty();
    assertBaitsAreRefused(files, published);
  }

  private static void assertBaitsAreRefused(
      Map<String, byte[]> files, Map<String, String> published) {
    int last = lastVersion(files, "migration");
    int skipped = lastVersion(files, "keystore") + 1;
    publish("migration/V17__bait.sql", files, published);
    publish("migration/V" + last + "__zz_repeated.sql", files, published);
    publish("migration/V" + (last + 1) + "__next.sql", files, published);
    publish("keystore/V" + (skipped + 1) + "__bait.sql", files, published);

    assertThat(differences(files, published)).isEmpty();
    assertThat(versionsOutOfOrder(files.keySet()))
        .containsExactlyInAnyOrder(
            "V17 is not above the last published version: migration/V17__bait.sql",
            "V" + last + " repeated: migration/V" + last + "__zz_repeated.sql",
            "V" + skipped + " skipped without being in the list: keystore");
  }

  private static void publish(
      String file, Map<String, byte[]> files, Map<String, String> published) {
    files.put(file, new byte[0]);
    published.put(file, sha256(new byte[0]));
  }

  private static int lastVersion(Map<String, byte[]> files, String chain) {
    return files.keySet().stream()
        .filter(file -> file.startsWith(chain + "/"))
        .mapToInt(MigrationFiles::version)
        .max()
        .orElseThrow();
  }
}
