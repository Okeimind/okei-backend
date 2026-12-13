-- Lápide da chave do signatário no banco principal, uma das três fontes da destruição de chave
-- (as outras são o tombstone_log do keystore e o objeto tombstones/{ambiente}/{key_ref} da WORM).
--
-- Sem tenant e sem RLS: a linha guarda só o key_ref opaco, o instante e o motivo, sem dado
-- pessoal. A destruição grava com ON CONFLICT (key_ref) DO NOTHING, então a primeira lápide fica.
--
-- Motivos: retention (fim da retenção), data_subject (pedido do titular aceito) e controller
-- (decisão do controlador).
--
-- Só o app_worker grava e lê: a destruição e a união das lápides rodam no papel worker. Nenhum
-- outro papel de runtime tem privilégio na tabela.

SET LOCAL ROLE app_migrator;

CREATE TABLE public.signer_key_tombstone (
  key_ref      uuid        PRIMARY KEY,
  destroyed_at timestamptz NOT NULL,
  reason       text        NOT NULL CHECK (reason IN ('retention', 'data_subject', 'controller'))
);

GRANT SELECT, INSERT ON public.signer_key_tombstone TO app_worker;

RESET ROLE;
