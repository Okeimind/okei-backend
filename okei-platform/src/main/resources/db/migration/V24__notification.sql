-- Notificações do módulo notifications: uma linha por envio de e-mail ou SMS com resultado do
-- provedor. Descrito em docs/dev/notificacoes.md.
--
-- notification é tabela de tenant com a política padrão (docs/dev/tenant-isolation.md). A linha
-- pertence a um signatário de uma conta: account_id e signer_id são NOT NULL, e a chave
-- estrangeira composta para signer prende o trio de tenant da linha ao do signatário.
--
-- A linha nasce com o resultado do envio, na transação que conclui o job: sent, com o aceite e o
-- identificador da mensagem no provedor, ou failed, com a recusa definitiva. Não existe estado
-- pendente: provedor fora do ar repete o job e não grava linha. O gatilho notification_insert_guard
-- recusa linha nova em outro estado ou já expurgada (SQLSTATE NT001). Ele é SECURITY INVOKER, com
-- search_path fixo, mensagem fixa e sem dado da linha. delivered só aparece por mudança de estado,
-- e nenhum papel de runtime muda o estado nesta versão.
--
-- type é lista fechada: cada tipo de mensagem entra por migração, junto do envio dele. Os que
-- levam link (convite e lembrete) dependem de decisão própria, e o banco não grava um tipo que
-- ainda não foi decidido.
--
-- provider é o nome do adaptador que enviou, sem dado pessoal. A entrada de recibos acha a
-- notificação por (provider, provider_message_id), e a chave única desse par vale em toda a base:
-- um recibo nunca resolve duas notificações. Dois ambientes que usem contas diferentes do mesmo
-- provedor usam nomes de adaptador diferentes, e o par continua único.
--
-- Dado pessoal: masked_destination, o destino mascarado, e provider_message_id, que leva o provedor
-- ao destinatário enquanto ele guardar o registro. As duas ficam sem estatística do planejador, e
-- o app_api não lê provider nem provider_message_id. O CHECK do destino pede a forma mascarada
-- (texto ASCII visível, com três asteriscos seguidos), a mesma do outbox: recusa o endereço e o
-- telefone em claro, e não prova que a máscara escondeu o bastante. signer_id é pseudônimo. O
-- destino em claro, o código, o texto da mensagem e a mensagem de erro do provedor não têm coluna.
--
-- Retenção: a linha vive com o envelope, sem prazo próprio. No expurgo do envelope, purged_at
-- recebe o instante, e masked_destination e provider_message_id viram nulos; a linha fica, com
-- canal, tipo, estado e instante. Esta versão não dá a nenhum papel o UPDATE dessas colunas nem o
-- DELETE: o grant entra com a tarefa de expurgo.
--
-- status_at e purged_at vêm do Clock da aplicação, sem DEFAULT do relógio do banco.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.notification (
  id                  uuid        PRIMARY KEY,
  organization_id     uuid        NOT NULL,
  account_id          uuid        NOT NULL,
  environment         text        NOT NULL CHECK (environment IN ('production', 'sandbox')),
  signer_id           uuid        NOT NULL,
  channel             text        NOT NULL,
  type                text        NOT NULL,
  masked_destination  text,
  status              text        NOT NULL,
  provider            text        NOT NULL,
  provider_message_id text,
  status_at           timestamptz NOT NULL,
  purged_at           timestamptz,
  CONSTRAINT notification_channel_check CHECK (channel IN ('email', 'sms')),
  CONSTRAINT notification_type_check CHECK (type IN ('otp')),
  CONSTRAINT notification_status_check CHECK (status IN ('sent', 'delivered', 'failed')),
  -- O teto de repetição de uma expressão regular do PostgreSQL é 255: o tamanho fica fora dela.
  CONSTRAINT notification_masked_destination_check
    CHECK (char_length(masked_destination) BETWEEN 3 AND 320
           AND masked_destination ~ '^[!-~]([ -~]*[!-~])?$'
           AND strpos(masked_destination, '***') > 0),
  CONSTRAINT notification_provider_check CHECK (provider ~ '^[a-z][a-z0-9_-]{0,31}$'),
  -- ASCII visível, sem espaço. O adaptador garante que o identificador não traz o destino.
  CONSTRAINT notification_provider_message_id_check
    CHECK (provider_message_id ~ '^[!-~]{1,255}$'),
  -- Antes do expurgo, o destino mascarado existe, e o aceite tem identificador (sem ele não haveria
  -- recibo). A recusa pode não ter identificador. Depois do expurgo, os dois são nulos.
  CONSTRAINT notification_destination_until_purge_check
    CHECK ((purged_at IS NULL) = (masked_destination IS NOT NULL)),
  CONSTRAINT notification_accepted_check
    CHECK (purged_at IS NOT NULL OR status = 'failed' OR provider_message_id IS NOT NULL),
  CONSTRAINT notification_purged_check
    CHECK (purged_at IS NULL OR provider_message_id IS NULL),
  -- Destino da chave estrangeira composta da tabela de recibos.
  CONSTRAINT notification_tenant_key UNIQUE (id, account_id, organization_id, environment),
  CONSTRAINT notification_account_fkey FOREIGN KEY (account_id, organization_id, environment)
    REFERENCES public.account (id, organization_id, environment),
  CONSTRAINT notification_signer_fkey
    FOREIGN KEY (signer_id, account_id, organization_id, environment)
    REFERENCES public.signer (id, account_id, organization_id, environment)
);

CREATE INDEX notification_tenant_idx ON public.notification (organization_id, account_id);

-- As notificações de um signatário são poucas (o OTP tem teto de tentativas): o índice simples
-- acha todas, e ordená-las em memória custa nada. Também serve à chave estrangeira para signer.
CREATE INDEX notification_signer_idx ON public.notification (signer_id);

-- Um aceite por mensagem do provedor, em toda a base: é a regra de dado desde a primeira linha e a
-- busca da função de resolução dos recibos. A violação aparece só para quem grava (o worker), que
-- recebe o identificador do provedor, e não diz de quem é a outra linha.
CREATE UNIQUE INDEX notification_provider_message_key
  ON public.notification (provider, provider_message_id)
  WHERE provider_message_id IS NOT NULL;

-- Destino mascarado e identificador da mensagem: nenhuma amostra deles vai para pg_statistic.
ALTER TABLE public.notification ALTER COLUMN masked_destination SET STATISTICS 0;
ALTER TABLE public.notification ALTER COLUMN provider_message_id SET STATISTICS 0;

ALTER TABLE public.notification ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.notification FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON public.notification
  USING (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END)
  WITH CHECK (
    NULLIF(current_setting('app.xact_id', true), '') = pg_current_xact_id_if_assigned()::text
    AND environment = NULLIF(current_setting('app.env', true), '')
    AND organization_id = NULLIF(current_setting('app.org_id', true), '')::uuid
    AND CASE NULLIF(current_setting('app.scope', true), '')
          WHEN 'org'     THEN true
          WHEN 'account' THEN account_id = NULLIF(current_setting('app.account_id', true), '')::uuid
          ELSE false
        END);

-- A linha nasce com o resultado do envio. Um CHECK não serve: ele valeria também para a linha que
-- depois avança para delivered ou é expurgada.
CREATE FUNCTION public.notification_insert_guard()
  RETURNS trigger
  LANGUAGE plpgsql
  SECURITY INVOKER
  SET search_path = pg_catalog, pg_temp
AS $$
BEGIN
  IF NEW.status NOT IN ('sent', 'failed') OR NEW.purged_at IS NOT NULL THEN
    RAISE EXCEPTION USING ERRCODE = 'NT001', MESSAGE = 'notification must start sent or failed';
  END IF;
  RETURN NEW;
END;
$$;

CREATE TRIGGER notification_insert_guard BEFORE INSERT ON public.notification
  FOR EACH ROW EXECUTE FUNCTION public.notification_insert_guard();

-- Só o worker grava, e ele não lê nem altera. O api lê por coluna, sem o provedor e sem o
-- identificador da mensagem, que só a função de resolução dos recibos lê. Nenhum papel de runtime
-- muda o estado, apaga ou esvazia a tabela. app_seal, app_validator e app_ops ficam sem acesso.
GRANT SELECT (id, organization_id, account_id, environment, signer_id, channel, type,
              masked_destination, status, status_at, purged_at)
  ON public.notification TO app_api;
GRANT INSERT (id, organization_id, account_id, environment, signer_id, channel, type,
              masked_destination, status, provider, provider_message_id, status_at)
  ON public.notification TO app_worker;

RESET ROLE;
