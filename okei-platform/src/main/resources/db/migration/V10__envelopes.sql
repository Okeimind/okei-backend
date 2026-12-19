-- Tabelas do envelope: file, envelope, document, signer, signature_field, signing_link e
-- signing_session, todas de tenant com a política padrão (docs/dev/tenant-isolation.md), e os
-- gatilhos que impõem as máquinas de estado e a imutabilidade do conteúdo (docs/dev/envelopes.md).
--
-- Colunas de tenant: organization_id, account_id e environment, NOT NULL nas sete tabelas, com a
-- chave composta para account. As tabelas filhas referenciam a mãe pelo id e pelo trio de tenant,
-- então uma linha não aponta para envelope, documento, signatário ou link de outra conta.
--
-- Ids: uuid gerado pela aplicação (UUIDv7). Instantes: do Clock da aplicação, sem DEFAULT do
-- relógio do banco. Dado pessoal do signatário só nas colunas *_enc (texto cifrado, formato de
-- campo v1: versão, nonce, cifrado e tag, no mínimo 29 bytes) e nas *_masked.
--
-- Estados: o vocabulário vale no banco e na API, sem mapa. A tabela de transições fica na função
-- status_transition_allowed, e um gatilho por tabela a confere na linha já travada pelo UPDATE.
--
-- Erros dos gatilhos, com mensagem fixa e sem dado da linha:
--   EN001  transição de estado fora da tabela, ou linha nova fora do estado inicial;
--   EN002  instante incoerente com a transição;
--   EN003  conteúdo imutável: inserção tardia, contato do signatário fora de pending e viewed,
--          arquivo que já saiu de awaiting_upload.

SET LOCAL ROLE app_migrator;

-- Arquivo enviado pelo integrador. Sai de awaiting_upload uma vez, para valid ou rejected.
CREATE TABLE public.file (
  id                  uuid        PRIMARY KEY,
  organization_id     uuid        NOT NULL,
  account_id          uuid        NOT NULL,
  environment         text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  storage_location_id uuid        NOT NULL REFERENCES public.storage_location (id),
  storage_key         text        NOT NULL,
  declared_size_bytes bigint      NOT NULL,
  size_bytes          bigint,
  sha256              bytea,
  pages               integer,
  status              text        NOT NULL,
  rejection_code      text,
  created_at          timestamptz NOT NULL,
  expires_at          timestamptz NOT NULL,
  CONSTRAINT file_status_check
    CHECK (status IN ('awaiting_upload', 'valid', 'rejected')),
  CONSTRAINT file_storage_key_check
    CHECK (char_length(storage_key) BETWEEN 1 AND 1024
           AND storage_key ~ '^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$'
           AND storage_key !~ '(^|/)\.{1,2}(/|$)'),
  CONSTRAINT file_declared_size_bytes_check CHECK (declared_size_bytes >= 0),
  CONSTRAINT file_size_bytes_check CHECK (size_bytes >= 0),
  CONSTRAINT file_sha256_check CHECK (octet_length(sha256) = 32),
  CONSTRAINT file_pages_check CHECK (pages > 0),
  CONSTRAINT file_rejection_code_check CHECK (rejection_code ~ '^[a-z][a-z0-9_]{0,63}$'),
  CONSTRAINT file_valid_check
    CHECK (status <> 'valid' OR (size_bytes IS NOT NULL AND sha256 IS NOT NULL
                                 AND pages IS NOT NULL)),
  CONSTRAINT file_rejected_check CHECK ((status = 'rejected') = (rejection_code IS NOT NULL)),
  CONSTRAINT file_tenant_key UNIQUE (id, account_id, organization_id, environment),
  CONSTRAINT file_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment)
);

CREATE TABLE public.envelope (
  id                    uuid        PRIMARY KEY,
  organization_id       uuid        NOT NULL,
  account_id            uuid        NOT NULL,
  environment           text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  external_reference    text,
  signing_order         text        NOT NULL,
  deadline_at           timestamptz,
  allows_refusal        boolean     NOT NULL,
  otp_moment            text        NOT NULL,
  status                text        NOT NULL,
  created_at            timestamptz NOT NULL,
  status_changed_at     timestamptz NOT NULL,
  concluding_at         timestamptz,
  concluded_at          timestamptz,
  refused_at            timestamptz,
  expired_at            timestamptz,
  canceled_at           timestamptz,
  cancel_reason         text,
  retention_until       timestamptz,
  image_retention_until timestamptz,
  purged_at             timestamptz,
  version               integer     NOT NULL,
  -- Transação que criou o envelope, gravada pelo gatilho de inserção. Documento, signatário e
  -- campo só entram na mesma transação.
  created_xact          xid8        NOT NULL DEFAULT pg_current_xact_id(),
  CONSTRAINT envelope_status_check
    CHECK (status IN ('in_progress', 'concluding', 'completed', 'refused', 'expired',
                      'canceled')),
  CONSTRAINT envelope_signing_order_check CHECK (signing_order IN ('parallel', 'sequential')),
  CONSTRAINT envelope_otp_moment_check CHECK (otp_moment IN ('before_content', 'before_signing')),
  CONSTRAINT envelope_external_reference_check
    CHECK (char_length(external_reference) BETWEEN 1 AND 255),
  CONSTRAINT envelope_cancel_reason_check CHECK (char_length(cancel_reason) BETWEEN 1 AND 500),
  CONSTRAINT envelope_version_check CHECK (version > 0),
  CONSTRAINT envelope_status_changed_at_check CHECK (status_changed_at >= created_at),
  CONSTRAINT envelope_concluding_at_check
    CHECK ((concluding_at IS NOT NULL) = (status IN ('concluding', 'completed'))),
  CONSTRAINT envelope_concluded_at_check
    CHECK ((concluded_at IS NOT NULL) = (status = 'completed')),
  CONSTRAINT envelope_refused_at_check CHECK ((refused_at IS NOT NULL) = (status = 'refused')),
  CONSTRAINT envelope_expired_at_check CHECK ((expired_at IS NOT NULL) = (status = 'expired')),
  CONSTRAINT envelope_canceled_at_check
    CHECK ((canceled_at IS NOT NULL) = (status = 'canceled')),
  CONSTRAINT envelope_cancel_reason_status_check
    CHECK (cancel_reason IS NULL OR status = 'canceled'),
  CONSTRAINT envelope_tenant_key UNIQUE (id, account_id, organization_id, environment),
  CONSTRAINT envelope_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment)
);

CREATE TABLE public.document (
  id                     uuid    PRIMARY KEY,
  envelope_id            uuid    NOT NULL,
  organization_id        uuid    NOT NULL,
  account_id             uuid    NOT NULL,
  environment            text    NOT NULL CHECK (environment IN ('production', 'sandbox')),
  position               integer NOT NULL,
  name                   text,
  file_id                uuid    NOT NULL,
  sha256_original        bytea   NOT NULL,
  sha256_pre_seal        bytea,
  sha256_sealed_revision bytea,
  dtbs_sha256            bytea,
  sha256_final           bytea,
  storage_key_original   text    NOT NULL,
  storage_key_pre_seal   text,
  storage_key_final      text,
  status                 text    NOT NULL,
  CONSTRAINT document_status_check
    CHECK (status IN ('pending', 'sealing', 'completed', 'no_final')),
  CONSTRAINT document_position_check CHECK (position >= 0),
  CONSTRAINT document_name_check CHECK (char_length(name) BETWEEN 1 AND 255),
  CONSTRAINT document_sha256_check
    CHECK (octet_length(sha256_original) = 32
           AND octet_length(sha256_pre_seal) = 32
           AND octet_length(sha256_sealed_revision) = 32
           AND octet_length(dtbs_sha256) = 32
           AND octet_length(sha256_final) = 32),
  CONSTRAINT document_storage_key_check
    CHECK (char_length(storage_key_original) BETWEEN 1 AND 1024
           AND storage_key_original ~ '^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$'
           AND storage_key_original !~ '(^|/)\.{1,2}(/|$)'
           AND char_length(storage_key_pre_seal) BETWEEN 1 AND 1024
           AND storage_key_pre_seal ~ '^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$'
           AND storage_key_pre_seal !~ '(^|/)\.{1,2}(/|$)'
           AND char_length(storage_key_final) BETWEEN 1 AND 1024
           AND storage_key_final ~ '^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$'
           AND storage_key_final !~ '(^|/)\.{1,2}(/|$)'),
  -- Um arquivo vira um documento só.
  CONSTRAINT document_file_id_key UNIQUE (file_id),
  CONSTRAINT document_position_key UNIQUE (envelope_id, position),
  CONSTRAINT document_tenant_key UNIQUE (id, account_id, organization_id, environment),
  CONSTRAINT document_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT document_envelope_fkey
    FOREIGN KEY (envelope_id, account_id, organization_id, environment)
    REFERENCES public.envelope (id, account_id, organization_id, environment),
  CONSTRAINT document_file_fkey
    FOREIGN KEY (file_id, account_id, organization_id, environment)
    REFERENCES public.file (id, account_id, organization_id, environment)
);

CREATE TABLE public.signer (
  id                 uuid        PRIMARY KEY,
  envelope_id        uuid        NOT NULL,
  organization_id    uuid        NOT NULL,
  account_id         uuid        NOT NULL,
  environment        text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  external_reference text,
  role               text        NOT NULL,
  signing_position   integer     NOT NULL,
  status             text        NOT NULL,
  required_evidence  jsonb       NOT NULL,
  otp_required       boolean     NOT NULL,
  notifications      jsonb       NOT NULL,
  key_ref            uuid        NOT NULL,
  name_enc           bytea,
  email_enc          bytea,
  phone_enc          bytea,
  email_masked       text,
  phone_masked       text,
  viewed_at          timestamptz,
  signed_at          timestamptz,
  refused_at         timestamptz,
  canceled_at        timestamptz,
  created_at         timestamptz NOT NULL,
  CONSTRAINT signer_status_check
    CHECK (status IN ('pending', 'viewed', 'signed', 'refused', 'canceled')),
  CONSTRAINT signer_role_check CHECK (role IN ('party', 'witness')),
  CONSTRAINT signer_signing_position_check CHECK (signing_position > 0),
  CONSTRAINT signer_external_reference_check
    CHECK (char_length(external_reference) BETWEEN 1 AND 255),
  -- Texto cifrado no formato de campo v1: versão (1), nonce (12) e tag (16) no mínimo.
  CONSTRAINT signer_name_enc_check CHECK (octet_length(name_enc) >= 29),
  CONSTRAINT signer_email_enc_check CHECK (octet_length(email_enc) >= 29),
  CONSTRAINT signer_phone_enc_check CHECK (octet_length(phone_enc) >= 29),
  CONSTRAINT signer_contact_check CHECK (email_enc IS NOT NULL OR phone_enc IS NOT NULL),
  CONSTRAINT signer_email_masked_check
    CHECK ((email_masked IS NULL) = (email_enc IS NULL)
           AND char_length(email_masked) BETWEEN 1 AND 320),
  CONSTRAINT signer_phone_masked_check
    CHECK ((phone_masked IS NULL) = (phone_enc IS NULL)
           AND char_length(phone_masked) BETWEEN 1 AND 32),
  CONSTRAINT signer_viewed_at_check CHECK (status <> 'viewed' OR viewed_at IS NOT NULL),
  CONSTRAINT signer_signed_at_check CHECK ((signed_at IS NOT NULL) = (status = 'signed')),
  CONSTRAINT signer_refused_at_check CHECK ((refused_at IS NOT NULL) = (status = 'refused')),
  CONSTRAINT signer_canceled_at_check CHECK ((canceled_at IS NOT NULL) = (status = 'canceled')),
  CONSTRAINT signer_tenant_key UNIQUE (id, account_id, organization_id, environment),
  CONSTRAINT signer_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT signer_envelope_fkey
    FOREIGN KEY (envelope_id, account_id, organization_id, environment)
    REFERENCES public.envelope (id, account_id, organization_id, environment)
);

CREATE TABLE public.signature_field (
  id              uuid             PRIMARY KEY,
  document_id     uuid             NOT NULL,
  signer_id       uuid             NOT NULL,
  organization_id uuid             NOT NULL,
  account_id      uuid             NOT NULL,
  environment     text             NOT NULL CHECK (environment IN ('production', 'sandbox')),
  page            integer          NOT NULL,
  x               double precision NOT NULL,
  y               double precision NOT NULL,
  width           double precision NOT NULL,
  height          double precision NOT NULL,
  CONSTRAINT signature_field_page_check CHECK (page > 0),
  -- Os limites recusam também NaN e infinito.
  CONSTRAINT signature_field_position_check
    CHECK (x BETWEEN -1000000 AND 1000000 AND y BETWEEN -1000000 AND 1000000),
  CONSTRAINT signature_field_size_check
    CHECK (width > 0 AND width <= 1000000 AND height > 0 AND height <= 1000000),
  CONSTRAINT signature_field_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT signature_field_document_fkey
    FOREIGN KEY (document_id, account_id, organization_id, environment)
    REFERENCES public.document (id, account_id, organization_id, environment),
  CONSTRAINT signature_field_signer_fkey
    FOREIGN KEY (signer_id, account_id, organization_id, environment)
    REFERENCES public.signer (id, account_id, organization_id, environment)
);

CREATE TABLE public.signing_link (
  id              uuid        PRIMARY KEY,
  signer_id       uuid        NOT NULL,
  organization_id uuid        NOT NULL,
  account_id      uuid        NOT NULL,
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  token_sha256    bytea       NOT NULL,
  origin          text        NOT NULL,
  status          text        NOT NULL,
  blocked_until   timestamptz,
  read_until      timestamptz,
  replaced_by     uuid,
  created_at      timestamptz NOT NULL,
  CONSTRAINT signing_link_status_check
    CHECK (status IN ('active', 'blocked', 'replaced', 'read_only', 'inactive')),
  CONSTRAINT signing_link_origin_check
    CHECK (origin IN ('creation', 'reissue', 'platform_invite', 'platform_reminder')),
  CONSTRAINT signing_link_token_sha256_check CHECK (octet_length(token_sha256) = 32),
  CONSTRAINT signing_link_replaced_by_check CHECK (replaced_by <> id),
  -- A busca do link pelo hash é global, sem contexto de tenant: único na tabela inteira.
  CONSTRAINT signing_link_token_sha256_key UNIQUE (token_sha256),
  CONSTRAINT signing_link_signer_key UNIQUE (id, signer_id),
  CONSTRAINT signing_link_tenant_key UNIQUE (id, account_id, organization_id, environment),
  CONSTRAINT signing_link_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT signing_link_signer_fkey
    FOREIGN KEY (signer_id, account_id, organization_id, environment)
    REFERENCES public.signer (id, account_id, organization_id, environment),
  -- O substituto é link do mesmo signatário.
  CONSTRAINT signing_link_replaced_by_fkey FOREIGN KEY (replaced_by, signer_id)
    REFERENCES public.signing_link (id, signer_id)
);

CREATE TABLE public.signing_session (
  id              uuid        PRIMARY KEY,
  signing_link_id uuid        NOT NULL,
  organization_id uuid        NOT NULL,
  account_id      uuid        NOT NULL,
  environment     text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  session_sha256  bytea       NOT NULL,
  expires_at      timestamptz NOT NULL,
  created_at      timestamptz NOT NULL,
  CONSTRAINT signing_session_session_sha256_check CHECK (octet_length(session_sha256) = 32),
  CONSTRAINT signing_session_session_sha256_key UNIQUE (session_sha256),
  CONSTRAINT signing_session_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT signing_session_link_fkey
    FOREIGN KEY (signing_link_id, account_id, organization_id, environment)
    REFERENCES public.signing_link (id, account_id, organization_id, environment)
);

-- Índices de tenant, de chave estrangeira e de consulta.

CREATE INDEX file_tenant_idx ON public.file (organization_id, account_id);
CREATE INDEX envelope_tenant_idx ON public.envelope (organization_id, account_id);
CREATE INDEX envelope_created_idx ON public.envelope (account_id, environment, created_at, id);
CREATE INDEX envelope_external_reference_idx ON public.envelope (account_id, external_reference);
CREATE INDEX envelope_retention_idx ON public.envelope (retention_until)
  WHERE purged_at IS NULL;
CREATE INDEX document_tenant_idx ON public.document (organization_id, account_id);
CREATE INDEX signer_tenant_idx ON public.signer (organization_id, account_id);
CREATE INDEX signer_envelope_idx ON public.signer (envelope_id);
CREATE INDEX signature_field_tenant_idx ON public.signature_field (organization_id, account_id);
CREATE INDEX signature_field_document_idx ON public.signature_field (document_id);
CREATE INDEX signature_field_signer_idx ON public.signature_field (signer_id);
CREATE INDEX signing_link_tenant_idx ON public.signing_link (organization_id, account_id);
CREATE INDEX signing_link_signer_idx ON public.signing_link (signer_id);
CREATE INDEX signing_session_tenant_idx ON public.signing_session (organization_id, account_id);
CREATE INDEX signing_session_link_idx ON public.signing_session (signing_link_id);

-- No máximo um link ativo por signatário entre os entregues ao integrador (criação e
-- reemissão). Os envios da plataforma ficam fora.
CREATE UNIQUE INDEX signing_link_active_key ON public.signing_link (signer_id)
  WHERE status = 'active' AND origin IN ('creation', 'reissue');

-- Colunas pessoais, pseudonimizadas e secretas sem estatística do planejador: com o alvo 0, o
-- ANALYZE não guarda amostra dos valores em pg_statistic.
ALTER TABLE public.signer ALTER COLUMN name_enc SET STATISTICS 0;
ALTER TABLE public.signer ALTER COLUMN email_enc SET STATISTICS 0;
ALTER TABLE public.signer ALTER COLUMN phone_enc SET STATISTICS 0;
ALTER TABLE public.signer ALTER COLUMN email_masked SET STATISTICS 0;
ALTER TABLE public.signer ALTER COLUMN phone_masked SET STATISTICS 0;
ALTER TABLE public.signer ALTER COLUMN external_reference SET STATISTICS 0;
ALTER TABLE public.envelope ALTER COLUMN external_reference SET STATISTICS 0;
ALTER TABLE public.envelope ALTER COLUMN cancel_reason SET STATISTICS 0;
ALTER TABLE public.document ALTER COLUMN name SET STATISTICS 0;
ALTER TABLE public.signing_link ALTER COLUMN token_sha256 SET STATISTICS 0;
ALTER TABLE public.signing_session ALTER COLUMN session_sha256 SET STATISTICS 0;

-- RLS forçada e a política padrão nas sete tabelas.

DO $$
DECLARE
  v_table text;
  v_expression constant text :=
    $e$NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END$e$;
BEGIN
  FOREACH v_table IN ARRAY ARRAY['file', 'envelope', 'document', 'signer', 'signature_field',
                                 'signing_link', 'signing_session']
  LOOP
    EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', v_table);
    EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY', v_table);
    EXECUTE format('CREATE POLICY tenant_isolation ON public.%I USING (%s) WITH CHECK (%s)',
                   v_table, v_expression, v_expression);
  END LOOP;
END
$$;

-- Tabela de transições das quatro máquinas. Fora dela, a mudança de estado é recusada. O mesmo
-- estado não é transição: o gatilho aceita o UPDATE que mantém o estado e os instantes.
CREATE FUNCTION public.status_transition_allowed(p_machine text, p_from text, p_to text)
  RETURNS boolean
  LANGUAGE sql
  IMMUTABLE
  SET search_path = pg_catalog, pg_temp
AS $$
  SELECT EXISTS (
    SELECT 1
      FROM (VALUES
              ('envelope', 'in_progress', 'concluding'),
              ('envelope', 'in_progress', 'refused'),
              ('envelope', 'in_progress', 'expired'),
              ('envelope', 'in_progress', 'canceled'),
              ('envelope', 'concluding', 'completed'),
              ('document', 'pending', 'sealing'),
              ('document', 'pending', 'no_final'),
              ('document', 'sealing', 'completed'),
              ('signer', 'pending', 'viewed'),
              ('signer', 'pending', 'signed'),
              ('signer', 'pending', 'refused'),
              ('signer', 'pending', 'canceled'),
              ('signer', 'viewed', 'signed'),
              ('signer', 'viewed', 'refused'),
              ('signer', 'viewed', 'canceled'),
              ('signing_link', 'active', 'blocked'),
              ('signing_link', 'active', 'replaced'),
              ('signing_link', 'active', 'read_only'),
              ('signing_link', 'active', 'inactive'),
              ('signing_link', 'blocked', 'active'),
              ('signing_link', 'blocked', 'replaced'),
              ('signing_link', 'blocked', 'inactive'),
              ('signing_link', 'read_only', 'inactive')
           ) AS t (machine, from_status, to_status)
     WHERE t.machine = p_machine AND t.from_status = p_from AND t.to_status = p_to)
$$;

-- Envelope. Na inserção: grava a transação de criação e exige in_progress. No UPDATE, que já
-- travou a linha: OLD é a versão travada, então duas transições concorrentes nunca partem do
-- mesmo estado. A mudança de estado precisa estar na tabela, avançar status_changed_at (nunca
-- voltar), gravar o instante do novo estado igual a status_changed_at e manter os instantes
-- anteriores. Sem mudança de estado, nenhum instante muda.
CREATE FUNCTION public.envelope_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    NEW.created_xact := pg_catalog.pg_current_xact_id();
    IF NEW.status <> 'in_progress' THEN
      RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'envelope must start in progress';
    END IF;
    RETURN NEW;
  END IF;

  IF NEW.created_xact IS DISTINCT FROM OLD.created_xact THEN
    RAISE EXCEPTION USING ERRCODE = 'EN003', MESSAGE = 'envelope creation mark is immutable';
  END IF;

  IF NEW.status = OLD.status THEN
    IF NEW.status_changed_at IS DISTINCT FROM OLD.status_changed_at
       OR NEW.concluding_at IS DISTINCT FROM OLD.concluding_at
       OR NEW.concluded_at IS DISTINCT FROM OLD.concluded_at
       OR NEW.refused_at IS DISTINCT FROM OLD.refused_at
       OR NEW.expired_at IS DISTINCT FROM OLD.expired_at
       OR NEW.canceled_at IS DISTINCT FROM OLD.canceled_at THEN
      RAISE EXCEPTION USING ERRCODE = 'EN002',
        MESSAGE = 'envelope instants change only with a status transition';
    END IF;
    RETURN NEW;
  END IF;

  IF NOT public.status_transition_allowed('envelope', OLD.status, NEW.status) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'invalid envelope status transition';
  END IF;

  IF NEW.status_changed_at IS NULL OR NEW.status_changed_at < OLD.status_changed_at
     OR (NEW.status = 'concluding'
         AND NEW.concluding_at IS DISTINCT FROM NEW.status_changed_at)
     OR (NEW.status <> 'concluding'
         AND NEW.concluding_at IS DISTINCT FROM OLD.concluding_at)
     OR (NEW.status = 'completed' AND NEW.concluded_at IS DISTINCT FROM NEW.status_changed_at)
     OR (NEW.status <> 'completed' AND NEW.concluded_at IS DISTINCT FROM OLD.concluded_at)
     OR (NEW.status = 'refused' AND NEW.refused_at IS DISTINCT FROM NEW.status_changed_at)
     OR (NEW.status <> 'refused' AND NEW.refused_at IS DISTINCT FROM OLD.refused_at)
     OR (NEW.status = 'expired' AND NEW.expired_at IS DISTINCT FROM NEW.status_changed_at)
     OR (NEW.status <> 'expired' AND NEW.expired_at IS DISTINCT FROM OLD.expired_at)
     OR (NEW.status = 'canceled' AND NEW.canceled_at IS DISTINCT FROM NEW.status_changed_at)
     OR (NEW.status <> 'canceled' AND NEW.canceled_at IS DISTINCT FROM OLD.canceled_at) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN002',
      MESSAGE = 'envelope instants are incoherent with the transition';
  END IF;
  RETURN NEW;
END
$$;

CREATE FUNCTION public.document_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'pending' THEN
      RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'document must start pending';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.status <> OLD.status
     AND NOT public.status_transition_allowed('document', OLD.status, NEW.status) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'invalid document status transition';
  END IF;
  RETURN NEW;
END
$$;

-- Signatário: transição pela tabela, instantes gravados uma vez, e contato (*_enc e *_masked)
-- que muda só com o signatário em pending ou viewed.
CREATE FUNCTION public.signer_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'pending' THEN
      RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'signer must start pending';
    END IF;
    RETURN NEW;
  END IF;

  IF NEW.status <> OLD.status
     AND NOT public.status_transition_allowed('signer', OLD.status, NEW.status) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'invalid signer status transition';
  END IF;

  IF (OLD.viewed_at IS NOT NULL AND NEW.viewed_at IS DISTINCT FROM OLD.viewed_at)
     OR (OLD.signed_at IS NOT NULL AND NEW.signed_at IS DISTINCT FROM OLD.signed_at)
     OR (OLD.refused_at IS NOT NULL AND NEW.refused_at IS DISTINCT FROM OLD.refused_at)
     OR (OLD.canceled_at IS NOT NULL AND NEW.canceled_at IS DISTINCT FROM OLD.canceled_at)
     OR (NEW.status = OLD.status
         AND (NEW.viewed_at IS DISTINCT FROM OLD.viewed_at
              OR NEW.signed_at IS DISTINCT FROM OLD.signed_at
              OR NEW.refused_at IS DISTINCT FROM OLD.refused_at
              OR NEW.canceled_at IS DISTINCT FROM OLD.canceled_at)) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN002',
      MESSAGE = 'signer instants are incoherent with the transition';
  END IF;

  IF OLD.status NOT IN ('pending', 'viewed')
     AND (NEW.name_enc IS DISTINCT FROM OLD.name_enc
          OR NEW.email_enc IS DISTINCT FROM OLD.email_enc
          OR NEW.phone_enc IS DISTINCT FROM OLD.phone_enc
          OR NEW.email_masked IS DISTINCT FROM OLD.email_masked
          OR NEW.phone_masked IS DISTINCT FROM OLD.phone_masked) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN003',
      MESSAGE = 'signer contact is immutable after the signer leaves pending and viewed';
  END IF;
  RETURN NEW;
END
$$;

CREATE FUNCTION public.signing_link_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'active' THEN
      RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'signing link must start active';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.status <> OLD.status
     AND NOT public.status_transition_allowed('signing_link', OLD.status, NEW.status) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN001', MESSAGE = 'invalid signing link status transition';
  END IF;
  RETURN NEW;
END
$$;

-- Documento e signatário só entram no envelope na transação que o criou. A leitura do envelope
-- passa pela RLS de quem insere: envelope de outro tenant não aparece e a inserção é recusada.
CREATE FUNCTION public.envelope_content_insert_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF NOT EXISTS (SELECT 1
                   FROM public.envelope e
                  WHERE e.id = NEW.envelope_id
                    AND e.created_xact = pg_catalog.pg_current_xact_id()) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN003',
      MESSAGE = 'envelope content is accepted only in the transaction that created the envelope';
  END IF;
  RETURN NEW;
END
$$;

-- Campo de assinatura: documento e signatário do mesmo envelope, criado nesta transação.
CREATE FUNCTION public.signature_field_insert_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF NOT EXISTS (SELECT 1
                   FROM public.document d
                   JOIN public.signer s ON s.envelope_id = d.envelope_id
                   JOIN public.envelope e ON e.id = d.envelope_id
                  WHERE d.id = NEW.document_id
                    AND s.id = NEW.signer_id
                    AND e.created_xact = pg_catalog.pg_current_xact_id()) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN003',
      MESSAGE = 'envelope content is accepted only in the transaction that created the envelope';
  END IF;
  RETURN NEW;
END
$$;

-- Arquivo: depois de sair de awaiting_upload, estado, local, chave, tamanhos, hash e páginas não
-- mudam.
CREATE FUNCTION public.file_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF OLD.status <> 'awaiting_upload'
     AND (NEW.status IS DISTINCT FROM OLD.status
          OR NEW.storage_location_id IS DISTINCT FROM OLD.storage_location_id
          OR NEW.storage_key IS DISTINCT FROM OLD.storage_key
          OR NEW.declared_size_bytes IS DISTINCT FROM OLD.declared_size_bytes
          OR NEW.size_bytes IS DISTINCT FROM OLD.size_bytes
          OR NEW.sha256 IS DISTINCT FROM OLD.sha256
          OR NEW.pages IS DISTINCT FROM OLD.pages
          OR NEW.rejection_code IS DISTINCT FROM OLD.rejection_code) THEN
    RAISE EXCEPTION USING ERRCODE = 'EN003',
      MESSAGE = 'file content is immutable after the upload is concluded';
  END IF;
  RETURN NEW;
END
$$;

CREATE TRIGGER envelope_guard BEFORE INSERT OR UPDATE ON public.envelope
  FOR EACH ROW EXECUTE FUNCTION public.envelope_guard();
CREATE TRIGGER document_guard BEFORE INSERT OR UPDATE ON public.document
  FOR EACH ROW EXECUTE FUNCTION public.document_guard();
CREATE TRIGGER signer_guard BEFORE INSERT OR UPDATE ON public.signer
  FOR EACH ROW EXECUTE FUNCTION public.signer_guard();
CREATE TRIGGER signing_link_guard BEFORE INSERT OR UPDATE ON public.signing_link
  FOR EACH ROW EXECUTE FUNCTION public.signing_link_guard();
CREATE TRIGGER document_insert_guard BEFORE INSERT ON public.document
  FOR EACH ROW EXECUTE FUNCTION public.envelope_content_insert_guard();
CREATE TRIGGER signer_insert_guard BEFORE INSERT ON public.signer
  FOR EACH ROW EXECUTE FUNCTION public.envelope_content_insert_guard();
CREATE TRIGGER signature_field_insert_guard BEFORE INSERT ON public.signature_field
  FOR EACH ROW EXECUTE FUNCTION public.signature_field_insert_guard();
CREATE TRIGGER file_guard BEFORE UPDATE ON public.file
  FOR EACH ROW EXECUTE FUNCTION public.file_guard();

-- Os gatilhos rodam com o papel de quem grava e chamam a tabela de transições.
GRANT EXECUTE ON FUNCTION public.status_transition_allowed(text, text, text)
  TO app_api, app_worker, app_seal;

-- Grants por coluna, a matriz de docs/dev/envelopes.md. Nenhum papel de runtime tem DELETE nem
-- TRUNCATE, nem UPDATE em id, colunas de tenant, created_at, hashes de token e sessão, key_ref e
-- nas colunas que ligam o documento ao arquivo e ao envelope. O app_validator não tem acesso.

GRANT SELECT ON public.file TO app_api, app_worker;
GRANT INSERT (id, organization_id, account_id, environment, storage_location_id, storage_key,
              declared_size_bytes, status, created_at, expires_at)
  ON public.file TO app_api;
GRANT UPDATE (status, size_bytes, sha256, pages, rejection_code) ON public.file TO app_api;

GRANT SELECT ON public.envelope TO app_api, app_worker;
GRANT INSERT (id, organization_id, account_id, environment, external_reference, signing_order,
              deadline_at, allows_refusal, otp_moment, status, created_at, status_changed_at,
              retention_until, image_retention_until, version)
  ON public.envelope TO app_api;
GRANT UPDATE (status, status_changed_at, concluding_at, concluded_at, refused_at, expired_at,
              canceled_at, cancel_reason, version)
  ON public.envelope TO app_api;
GRANT UPDATE (status, status_changed_at, concluding_at, concluded_at, refused_at, expired_at,
              canceled_at, version)
  ON public.envelope TO app_worker;

GRANT SELECT ON public.document TO app_api, app_worker, app_seal;
GRANT INSERT (id, envelope_id, organization_id, account_id, environment, position, name, file_id,
              sha256_original, storage_key_original, status)
  ON public.document TO app_api;
GRANT UPDATE (status) ON public.document TO app_api, app_worker;
GRANT UPDATE (status, sha256_pre_seal, sha256_sealed_revision, dtbs_sha256, sha256_final,
              storage_key_pre_seal, storage_key_final)
  ON public.document TO app_seal;

GRANT SELECT ON public.signer TO app_api, app_worker;
GRANT INSERT (id, envelope_id, organization_id, account_id, environment, external_reference, role,
              signing_position, status, required_evidence, otp_required, notifications, key_ref,
              name_enc, email_enc, phone_enc, email_masked, phone_masked, created_at)
  ON public.signer TO app_api;
GRANT UPDATE (status, viewed_at, signed_at, refused_at, canceled_at, name_enc, email_enc,
              phone_enc, email_masked, phone_masked)
  ON public.signer TO app_api;
GRANT UPDATE (status, canceled_at) ON public.signer TO app_worker;

GRANT SELECT ON public.signature_field TO app_api, app_worker;
GRANT INSERT (id, document_id, signer_id, organization_id, account_id, environment, page, x, y,
              width, height)
  ON public.signature_field TO app_api;

-- O hash do token fica fora da leitura dos papéis de runtime: a busca pelo hash é da função de
-- bootstrap que localiza o link.
GRANT SELECT (id, signer_id, organization_id, account_id, environment, origin, status,
              blocked_until, read_until, replaced_by, created_at)
  ON public.signing_link TO app_api, app_worker;
GRANT INSERT (id, signer_id, organization_id, account_id, environment, token_sha256, origin,
              status, created_at)
  ON public.signing_link TO app_api, app_worker;
GRANT UPDATE (status, blocked_until, read_until, replaced_by) ON public.signing_link TO app_api;
GRANT UPDATE (status, read_until) ON public.signing_link TO app_worker;

GRANT SELECT (id, signing_link_id, organization_id, account_id, environment, expires_at,
              created_at)
  ON public.signing_session TO app_api;
GRANT INSERT (id, signing_link_id, organization_id, account_id, environment, session_sha256,
              expires_at, created_at)
  ON public.signing_session TO app_api;

RESET ROLE;
