package io.github.okeimind.audit;

import io.github.okeimind.audit.AuditFixtures.StoredEvent;
import io.github.okeimind.audit.AuditFixtures.Tenant;
import io.github.okeimind.db.EnvelopeFixtures;
import io.github.okeimind.db.MigratedPostgres;
import io.github.okeimind.privacy.DestructionScope;
import io.github.okeimind.privacy.DestructionScopeResolver;
import io.github.okeimind.privacy.KeyEnvironment;
import io.github.okeimind.privacy.KeyService;
import io.github.okeimind.privacy.crypto.FieldBinding;
import io.github.okeimind.privacy.crypto.FieldCrypto;
import io.github.okeimind.privacy.crypto.TrailAttacker;
import io.github.okeimind.privacy.crypto.TrailAttacker.Space;
import io.github.okeimind.privacy.crypto.TrailHmac;
import io.github.okeimind.shared.Jcs;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Signatário de teste da suíte de prova: a linha de {@code signer} com o e-mail e o telefone
 * cifrados pelo {@link FieldCrypto}, e os eventos {@code signer.added} e {@code
 * evidence.data_collected} na trilha do envelope, com o e-mail, o telefone, o CPF, a data de
 * nascimento, o IP e a geolocalização só como HMAC. Cada valor sai de um espaço de busca do {@link
 * TrailAttacker}.
 */
record ProofSigner(
    Tenant tenant,
    UUID signerId,
    UUID keyRef,
    AuditScope envelope,
    Map<PersonalField, String> values) {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** O espaço de busca de cada campo pessoal gravado na trilha. */
  static final Map<PersonalField, Space> SPACES =
      new EnumMap<>(
          Map.of(
              PersonalField.PHONE, TrailAttacker.PHONES,
              PersonalField.CPF, TrailAttacker.CPFS,
              PersonalField.BIRTH_DATE, TrailAttacker.BIRTH_DATES,
              PersonalField.IP, TrailAttacker.IPV4,
              PersonalField.EMAIL, TrailAttacker.EMAILS,
              PersonalField.GEOLOCATION, TrailAttacker.GEOLOCATIONS));

  private static final Map<PersonalField, String> HMAC_FIELDS =
      new EnumMap<>(
          Map.of(
              PersonalField.PHONE, "phone_hmac",
              PersonalField.CPF, "cpf_hmac",
              PersonalField.BIRTH_DATE, "birth_date_hmac",
              PersonalField.IP, "ip_hmac",
              PersonalField.EMAIL, "email_hmac",
              PersonalField.GEOLOCATION, "geo_hmac"));

  /**
   * Grava o signatário num envelope novo da conta e os eventos dele, com o papel {@code app_api}.
   */
  static ProofSigner create(AuditApp api, MigratedPostgres database, Tenant tenant, KeyService keys)
      throws SQLException {
    Map<PersonalField, String> values = new EnumMap<>(PersonalField.class);
    SPACES.forEach(
        (field, space) -> values.put(field, space.at().apply(RANDOM.nextInt(space.size()))));
    UUID keyRef = keys.create(tenant.accountId(), KeyEnvironment.fromValue(tenant.environment()));
    ProofSigner signer;
    // O banco só aceita o signatário na transação que cria o envelope
    try (Connection admin = database.admin()) {
      admin.setAutoCommit(false);
      UUID envelope =
          EnvelopeFixtures.envelopeWithDocument(
              admin,
              new EnvelopeFixtures.Tenant(
                  tenant.organizationId(), tenant.accountId(), tenant.environment()),
              api.clock().instant());
      signer =
          new ProofSigner(
              tenant, UUID.randomUUID(), keyRef, AuditScope.envelope(envelope), Map.copyOf(values));
      signer.insertRow(admin, keys, api.clock().instant());
      admin.commit();
    }
    api.startChain(tenant.account(), signer.envelope());
    signer.appendEvents(api, new AuditHmac(new TrailHmac(keys)));
    return signer;
  }

  private void insertRow(Connection admin, KeyService keys, Instant now) throws SQLException {
    FieldCrypto crypto = new FieldCrypto(keys, FieldCrypto.DEFAULT_MAX_BYTES);
    try (PreparedStatement statement =
        admin.prepareStatement(
            "INSERT INTO public.signer (id, envelope_id, organization_id, account_id,"
                + " environment, role, signing_position, status, required_evidence,"
                + " otp_required, notifications, key_ref, email_enc, phone_enc,"
                + " email_masked, phone_masked, created_at, external_reference)"
                + " VALUES (?, ?, ?, ?, ?,"
                + " 'party', 1, 'pending', '[]'::jsonb, true, '{}'::jsonb, ?, ?, ?,"
                + " 's***@***.com', '+***********00', ?, ?)")) {
      statement.setObject(1, signerId);
      statement.setObject(2, envelope.id());
      statement.setObject(3, tenant.organizationId());
      statement.setObject(4, tenant.accountId());
      statement.setString(5, tenant.environment());
      statement.setObject(6, keyRef);
      statement.setBytes(7, crypto.encrypt(binding("email_enc"), values.get(PersonalField.EMAIL)));
      statement.setBytes(8, crypto.encrypt(binding("phone_enc"), values.get(PersonalField.PHONE)));
      statement.setTimestamp(9, Timestamp.from(now));
      statement.setString(10, "signer-" + signerId);
      statement.executeUpdate();
    }
  }

  private void appendEvents(AuditApp api, AuditHmac hmac) {
    AuditActor actor = AuditActor.operator(UUID.randomUUID());
    Map<String, Object> added = new LinkedHashMap<>();
    added.put("signer_id", signerId.toString());
    Map<String, Object> collected = new LinkedHashMap<>(added);
    for (PersonalField field : List.of(PersonalField.EMAIL, PersonalField.PHONE)) {
      added.put(HMAC_FIELDS.get(field), hmac.of(keyRef, field, values.get(field)));
    }
    for (PersonalField field :
        List.of(
            PersonalField.CPF,
            PersonalField.BIRTH_DATE,
            PersonalField.GEOLOCATION,
            PersonalField.IP)) {
      collected.put(HMAC_FIELDS.get(field), hmac.of(keyRef, field, values.get(field)));
    }
    api.append(tenant.account(), actor, envelope, AuditEventTypes.SIGNER_ADDED, added);
    api.append(
        tenant.account(), actor, envelope, AuditEventTypes.EVIDENCE_DATA_COLLECTED, collected);
  }

  /** HMAC de cada campo pessoal como está na trilha, lido pelo administrador. */
  Map<PersonalField, String> storedHmacs(Connection admin) throws SQLException {
    Map<PersonalField, String> stored = new EnumMap<>(PersonalField.class);
    for (StoredEvent event : AuditFixtures.events(admin, tenant.environment(), envelope)) {
      Map<?, ?> payload = (Map<?, ?>) Jcs.parse(event.payload());
      HMAC_FIELDS.forEach((field, name) -> {
        if (payload.get(name) instanceof String hmac) {
          stored.put(field, hmac);
        }
      });
    }
    return stored;
  }

  /** Decifra a coluna da linha lida pelo administrador, com o serviço de chaves dado. */
  String decrypt(Connection admin, KeyService keys, String column) throws SQLException {
    try (PreparedStatement statement =
        admin.prepareStatement("SELECT " + column + " FROM public.signer WHERE id = ?")) {
      statement.setObject(1, signerId);
      try (ResultSet row = statement.executeQuery()) {
        row.next();
        return new FieldCrypto(keys, FieldCrypto.DEFAULT_MAX_BYTES)
            .decrypt(binding(column), row.getBytes(1));
      }
    }
  }

  private FieldBinding binding(String column) {
    return new FieldBinding(
        KeyEnvironment.fromValue(tenant.environment()),
        tenant.organizationId(),
        tenant.accountId(),
        keyRef,
        "signer",
        column,
        signerId);
  }

  /** Procura cada HMAC gravado no espaço do campo, com as subchaves que o atacante abriu. */
  static Map<PersonalField, String> bruteForce(
      Map<PersonalField, String> stored, List<byte[]> subkeys) {
    Map<PersonalField, String> found = new EnumMap<>(PersonalField.class);
    stored.forEach((field, hmac) ->
        TrailAttacker.search(hmac, subkeys, SPACES.get(field))
            .ifPresent(value -> found.put(field, value)));
    return found;
  }

  /**
   * Resolvedor que lê o signatário na tabela {@code signer} pelo administrador, no lugar do que o
   * módulo dos envelopes ainda vai entregar: sem a linha, o {@code key_ref} sai sem signatário.
   */
  static DestructionScopeResolver resolver(DataSource admin) {
    return keyRef -> {
      try (Connection connection = admin.getConnection();
          PreparedStatement statement =
              connection.prepareStatement(
                  "SELECT id, environment, envelope_id, organization_id, account_id"
                      + " FROM public.signer WHERE key_ref = ?")) {
        statement.setObject(1, keyRef);
        try (ResultSet row = statement.executeQuery()) {
          return row.next()
              ? Optional.of(
                  new DestructionScope(
                      row.getObject(1, UUID.class),
                      KeyEnvironment.fromValue(row.getString(2)),
                      "envelope",
                      row.getObject(3, UUID.class),
                      row.getObject(4, UUID.class),
                      row.getObject(5, UUID.class)))
              : Optional.empty();
        }
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
    };
  }
}
