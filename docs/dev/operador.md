# Operador da plataforma e ferramenta de operação

Toda ação interna da plataforma, como criar uma organização ou desativá-la, é feita por um operador cadastrado e fica na trilha com ele como ator. A ferramenta de operação é o perfil `ops` do `okei-platform`, uma linha de comando sem servidor web, que conecta ao banco principal como `app_ops`.

## Operadores

A tabela `operator` guarda os operadores: id (UUIDv7), nome de exibição, estado (`active` ou `inactive`), `created_at`, `created_by`, `status_changed_at` e `status_changed_by`. Ela não tem tenant nem RLS, e o cadastro não grava evento de trilha: quem criou e quem mudou o estado ficam na própria linha. Os instantes vêm do `Clock` da aplicação. O nome de exibição é dado pessoal e nasce com `SET STATISTICS 0`.

O primeiro operador nasce com `register-operator --bootstrap --name <nome>`, sem `--operator`, e fica com `created_by` nulo. A opção só é aceita com a tabela vazia. Depois que existe qualquer operador, ativo ou inativo, ela é recusada sem gravar nada (`erro: bootstrap_refused`).

O banco garante as regras do cadastro também contra SQL direto: um índice único parcial deixa só um operador sem `created_by`, nenhum operador é criador de si mesmo (`created_by <> id`), e a mudança de estado não fica antes da criação (`status_changed_at >= created_at`).

Os demais nascem com `register-operator --name <nome> --operator <id>`, e `created_by` recebe o id de quem cadastrou. `deactivate-operator --target <id> --operator <id>` inativa um operador e grava `status_changed_at` e `status_changed_by` na mesma transação. A ferramenta recusa inativar o último operador ativo (`erro: last_active_operator`): sem operador ativo nenhum comando roda, e o `--bootstrap` não volta a valer. O M1 não tem comando de reativação de operador.

A regra do último operador ativo é da ferramenta, sem gatilho no banco. Por SQL direto, a credencial do `app_ops` consegue inativar todos. Nesse caso a ferramenta recusa todo comando que exige `--operator`, e o `--bootstrap` não serve, porque a tabela não está vazia. A saída é reativar um operador por SQL com a credencial do `app_ops`, ou com o administrador do banco: `UPDATE public.operator SET status = 'active', status_changed_at = now(), status_changed_by = '<id do operador que reativa>' WHERE id = '<id>'`. Com um operador ativo, a ferramenta volta a funcionar.

O cadastro e a inativação tomam uma trava consultiva de transação com chave fixa antes de qualquer leitura. A trava não espera (`pg_try_advisory_xact_lock`, a única variante aceita no código de produção): a execução que não a consegue termina com `erro: registry_busy` e pode ser repetida. Duas execuções simultâneas de `--bootstrap` criam exatamente um operador, e a outra termina com código de saída diferente de zero; a trava basta para isso mesmo sem o índice, que é a segunda barreira. Os dois últimos operadores ativos que inativam a si mesmos ao mesmo tempo não passam juntos: a segunda inativação termina com `registry_busy`. Qualquer papel com login no banco consegue segurar essa trava e deixar o cadastro ocupado; é só indisponibilidade, e exige a credencial do papel.

## Identidade exigida

Toda ferramenta interna recebe o operador pelo argumento obrigatório `--operator <id>` e passa pela `OperatorIdentity`, do pacote `iam.operator`. Na transação da ação, ela lê o estado do operador com `FOR SHARE` e só aceita operador `active`: a inativação desse operador espera a ação em curso terminar; em seguida declara o ator `operator` no contexto de ator da trilha (`ActorContext`) para o trabalho, que some quando o trabalho termina, com sucesso ou com exceção. A execução seguinte da mesma thread começa sem ator. Não há cache: o operador inativado deixa de valer na execução seguinte.

Sem `--operator`, com identificador malformado, de operador inexistente ou de operador inativo, todo comando responde igual (`erro: operator_refused`, código de saída 3) e não grava nada. O identificador malformado é recusado antes de qualquer SQL.

**Limite do M1.** A ferramenta identifica o operador, mas não o autentica. Quem tem a credencial do `app_ops` pode se declarar outro operador ativo, e a trilha grava o identificador declarado. O controle real é a custódia da credencial do `app_ops` e o acesso à máquina em que a ferramenta roda. A autenticação forte do operador fica para depois do M1.

**O que a credencial do `app_ops` permite por SQL direto**, sem a ferramenta, dentro da matriz de grants e da RLS: desativar e reativar organização sem evento de trilha; inativar e reativar operador, inclusive o último ativo; cadastrar operador com `created_by` de outro; ler a trilha de qualquer organização cujo id conheça, abrindo o contexto dela; e gravar evento encadeado com qualquer tipo de ator. O verificador da cadeia recalcula o hash de cada evento (`docs/dev/audit-verify.md`); esta ferramenta não testou o verificador contra um evento gravado assim. Ela não lê o hash das credenciais, não grava credencial de conta nem com expiração, não apaga nem esvazia tabela, não executa função de bootstrap e não tem `BYPASSRLS`. Isso decorre da matriz e cabe no limite acima: quem guarda a credencial do `app_ops` guarda tudo isso.

## Papel app_ops

O `app_ops` é um login próprio, sem `BYPASSRLS`, sem `SUPERUSER`, `CREATEROLE`, `CREATEDB` nem `REPLICATION`, e não é dono de tabela nem de função. A matriz de grants está em `docs/dev/tenant-isolation.md`, seção "Operadores e o papel app_ops", e é lista fixa no `RlsCatalogIT`. Ele só executa `open_tenant_context`: nenhuma função de bootstrap nem de transição de fila. No ambiente local, a senha é `OKEI_DB_OPS_PASSWORD`, gerada por `scripts/dev-credentials.sh` (`docs/dev/ambiente-local.md`).

## Perfil ops

A ferramenta é a classe `io.github.okeimind.ops.cli.OpsTool`. Ela sobe só com o perfil `ops`, sem servidor web (`spring.main.web-application-type=none`), com uma lista fechada de configurações automáticas: banco, transação, contexto de tenant, trilha e operadores. Não carrega a cadeia de segurança da `/v1`, a fila de jobs, o keystore, o storage nem a TSA.

- O perfil `ops` recusa subir junto de `api`, `worker`, `seal` ou `validator`, e a mensagem nomeia os perfis. A recusa vale também para a aplicação principal (`OkeiApplication`), que com o perfil `ops` não sobe de jeito nenhum: o perfil sobe só pela ferramenta.
- Na subida, a ferramenta confere que conecta como `app_ops`. Com `app_api`, `app_worker`, `app_seal` ou `app_validator`, a subida é recusada. Ela também recusa o `app_ops` com filiação ou atributo a mais e o papel dono com outro membro além do administrador que aplica as migrações, cujo nome vem de `okei.database.migration-role` (`OKEI_DATABASE_MIGRATION_ROLE`), obrigatória fora do modo local. O motivo sai na linha `erro: startup_failed (...)` (`docs/dev/implantacao-das-migracoes.md`, "Conferência na subida dos processos").
- Só o perfil `ops` define o usuário `app_ops` (`application-ops.yml`). Os perfis `api`, `worker`, `seal` e `validator` não têm bean da ferramenta nem propriedade com esse usuário; um teste de contexto por perfil confere isso, porque o ArchUnit só vê dependência direta.
- Os argumentos da linha de comando nunca viram propriedade do Spring. URL e senha do banco vêm do ambiente (`SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_PASSWORD`), e `okei.environment` é obrigatório, como em toda subida (`OKEI_ENVIRONMENT`). O ambiente da organização (`production` ou `sandbox`) é argumento do comando e não se confunde com ele.
- No perfil `ops`, o log JSON vai para a saída de erro, a partir de `WARN`. A configuração do Logback não escreve aviso próprio fora do JSON: cada appender fica no bloco do perfil que o usa.

## Como rodar

A ferramenta vem no mesmo jar do `okei-platform` e sobe pelo `PropertiesLauncher` do Spring Boot, com a classe da ferramenta em `loader.main`:

A senha do `app_ops` não vai na linha do comando, onde ficaria no histórico do shell. Leia sem eco, ou guarde num arquivo de ambiente que só o dono lê:

```sh
read -rs SPRING_DATASOURCE_PASSWORD && export SPRING_DATASOURCE_PASSWORD
# ou: um arquivo ops.env com permissão 600 e as linhas SPRING_DATASOURCE_PASSWORD=..., carregado com
# set -a && . ./ops.env && set +a
export OKEI_ENVIRONMENT=production
export SPRING_DATASOURCE_URL=jdbc:postgresql://<host>:5432/okei
# nome do papel que aplica as migrações, sem senha
export OKEI_DATABASE_MIGRATION_ROLE=<administrador>
java -cp okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  -Dloader.main=io.github.okeimind.ops.cli.OpsTool \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  create-organization --environment sandbox --name "Organização" --operator <id>
```

No ambiente local, na raiz do repositório e com o Compose de pé, basta `OKEI_ENVIRONMENT=local SPRING_PROFILES_ACTIVE=local` no lugar da URL e da senha: o perfil `local` lê a senha do `app_ops` do `.okei-local/roles/ops.env`, e só ele a recebe. O `LocalEnvironmentIT` sobe a ferramenta assim, confere que ela conecta como `app_ops` e provisiona uma organização no banco do Compose.

## Comandos

| Comando | Opções |
|---|---|
| `register-operator` | `--name <nome> --operator <id>`, ou `--bootstrap --name <nome>` |
| `deactivate-operator` | `--target <id> --operator <id>` |
| `create-organization` | `--environment <production\|sandbox> --name <nome> --operator <id>` |
| `issue-organization-credential` | `--organization <id> --environment <production\|sandbox> --operator <id>` |
| `deactivate-organization` | `--organization <id> --operator <id>` |
| `reactivate-organization` | `--organization <id> --operator <id>` |

Comando ou opção desconhecidos, opção repetida, ambiente fora de `production` e `sandbox`, nome fora da regra e identificador de alvo malformado são recusados antes de a ferramenta subir, com código de saída 2. A mensagem nomeia a opção, nunca o valor. O nome da organização e o do operador têm de 1 a 200 pontos de código, algum caractere visível e nenhum caractere de controle (inclusive sequência de terminal, tabulação e quebra de linha), de formatação (como o espaço de largura zero e a marca de direção), separador de linha ou de parágrafo, surrogate solto, uso privado ou ponto de código não atribuído. Marca combinante (acento combinante, seletor de variação), preenchimento hangul e braile vazio não contam como caractere visível: o nome só com eles é recusado, e o acento junto de uma letra continua aceito. Limite aceito: o conector de largura zero (ZWNJ e ZWJ) é caractere de formatação, e por isso nomes persas que o usam e emojis compostos são recusados.

Códigos de saída: 0 no sucesso; 2 para argumento inválido; 3 para identidade recusada; 4 para recusa pelo estado (organização, operador alvo, primeiro operador, trava ocupada); 5 para falha do banco ou da trilha; 6 quando a ferramenta não sobe; 7 quando o comando gravou e a saída padrão falhou; 1 para falha inesperada.

## Organização e credencial de organização

`create-organization` gera o id da organização (UUIDv7), abre `open_tenant_context('org', ambiente, id_novo, NULL)` e, numa transação: confere o operador, grava a organização ativa sob a política de `organization` (que a aceita porque `id = app.org_id`), cria as cabeças da cadeia da organização nos dois ambientes, grava `organization.created`, emite a primeira credencial de organização do ambiente pedido e grava `credential.created`. Se qualquer passo falha, nada fica: nem a organização, nem a credencial, nem as cabeças, nem os eventos. Repetir o comando com os mesmos argumentos cria outra organização, porque a organização não tem chave natural; a existente não muda. A organização excedente se desativa com `deactivate-organization`.

A leitura do estado da organização trava a linha (`FOR NO KEY UPDATE`) até o fim da transação. Duas mudanças de estado da mesma organização ao mesmo tempo não passam as duas: a segunda espera, relê o estado confirmado e é recusada. A emissão de credencial ao lado da desativação também não se cruza: se a emissão começou antes, a credencial entra na trilha antes da desativação; se a desativação começou antes, a emissão espera e é recusada com `organization_not_active`. A trava não é `FOR UPDATE`: a gravação na cadeia da organização por outro caminho, como a API, trava a cabeça e depois pede `FOR KEY SHARE` na organização pela chave estrangeira do evento, e com `FOR UPDATE` as duas fechariam um ciclo de espera. Com `FOR NO KEY UPDATE`, a escrita com chave estrangeira para a organização não espera a ferramenta.

`issue-organization-credential` emite mais uma credencial de organização para organização ativa, em qualquer ambiente dela, inclusive naquele em que já existe outra (reemissão depois de perda ou de revogação), e grava `credential.created` na cadeia da organização desse ambiente. Organização inexistente responde `erro: organization_not_found`; desativada, `erro: organization_not_active`; nos dois casos nada é criado.

A credencial de organização não tem conta (`account_id` nulo) nem expiração, tem todos os escopos de API do contrato, inclusive `accounts:manage`, e se chama "Credencial de organização". A chave sai do gerador de `docs/dev/credenciais-de-api.md` (`ak_live_` em `production`, `ak_test_` em `sandbox`), e só o `key_id` e o SHA-256 do segredo vão ao banco. A credencial autentica na API pela cadeia da `/v1`, no escopo `org` do ambiente pedido.

Com oito provisionamentos em paralelo, cada credencial fica com a organização que a gerou, cada cadeia tem `seq` 1 e 2 sem lacuna, e o `app_ops`, no contexto `org` de cada organização nova, lê só a linha dela.

## Saída

A saída padrão só é escrita depois do `COMMIT`, e a chave aparece nela uma vez:

```
Organização: <id da organização>
Credencial: <id da credencial>
Chave: <chave inteira>
Aviso: a chave aparece só agora. O banco guarda apenas o hash do segredo, e a chave não pode ser mostrada de novo.
```

`issue-organization-credential` imprime as três últimas linhas. A chave, o segredo e o hash não aparecem no log, na trilha, em tabela nem na saída de erro, e o `key_id` só fica em `api_credential`. Uma falha no próprio `COMMIT` não imprime nada.

Se a saída padrão falhar depois do `COMMIT` (fechada, cano quebrado, disco cheio), a ferramenta sai com 7 e escreve na saída de erro `erro: output_failed` e o que foi gravado, com os ids. Para a credencial, vão também o `key_id` e um aviso: a credencial continua ativa, e a chave pode ter chegado ao destino inteira, em parte ou não ter chegado, porque a falha pode vir depois de a chave ser escrita (por exemplo, disco cheio só no aviso). Apague o que foi escrito no destino. Para tirar a chave de uso, revogue a credencial pelo `key_id`; até existir a rota de credenciais, só o administrador do banco revoga (`revoked_at`). Para ter uma chave nova, emita outra com `issue-organization-credential`. A chave nunca vai para a saída de erro. Se o leitor de um cano lê parte da saída e fecha depois que tudo coube no cano, a ferramenta não percebe e sai com 0. Se a conexão com o banco cair durante o `COMMIT`, a ferramenta não sabe se a gravação aconteceu: confira pelo nome ou pelo `key_id` antes de repetir, porque repetir `create-organization` cria outra organização.

Na falha, a saída de erro traz uma linha com o motivo categorizado e, quando o banco recusou, o SQLSTATE, como `erro: database_failure (SQLSTATE 23514)`. A mensagem do driver nunca sai: a do PostgreSQL traz a linha recusada inteira (`Failing row contains`), com nome e hash.

## Cadeia da organização

Os eventos da organização vão para a cadeia `organization` do ambiente (`scope_type = organization`, `scope_id` igual ao id da organização, `account_id` nulo), aberta no contexto `org`. Os eventos são `organization.created`, `credential.created`, `organization.deactivated` e `organization.reactivated`, com `actor_type = operator`, `actor_id` igual ao operador e `on_behalf_of` nulo. A organização nasce com a cabeça da cadeia nos dois ambientes; a do ambiente que não recebeu evento fica com `seq` 0, que a âncora ignora. O cadastro de operadores não grava evento.

## Desativação e reativação

`deactivate-organization` e `reactivate-organization` mudam `organization.status` com `UPDATE (status)` pelo `app_ops`, no escopo `org` da organização, e gravam um evento na cadeia da organização de cada ambiente, `production` e `sandbox`, na mesma transação do `UPDATE`. Uma falha no segundo evento desfaz o `UPDATE` e o primeiro evento. Desativar organização já desativada responde `erro: organization_not_active`; reativar organização ativa, `erro: organization_not_deactivated`.

A transação única usa a troca de escopo do `TenantContext` (`switchScope`), que só `ops.cli` chama: o comando abre o escopo `org` de produção, troca para o do sandbox e volta, na mesma transação. Antes de deixar cada escopo, a conferência adiada da cabeça da trilha que está pendente roda nele (`SET CONSTRAINTS public.audit_event_head_covers IMMEDIATE`). Sem isso, ela, que confirma no `COMMIT` que a cabeça alcançou o evento, rodaria com o escopo aberto no fim e não veria a cabeça do outro ambiente. Outra restrição adiada não é antecipada e roda no `COMMIT`, no escopo aberto naquele momento; por isso a lista das restrições adiadas do banco é fixa no `RlsCatalogIT`, e quem cria outra revê a troca. Uma conferência que falha dentro da troca, na ida ou na volta, desfaz a transação inteira: nenhum estado mudado e nenhum evento em nenhum ambiente.

Na API, o efeito vem pela `resolve_credential`, com o cache de 15 segundos: depois de desativar, a credencial da organização e as credenciais das contas dela recebem 403 em até 16 segundos em cada instância da aplicação, e voltam a 200 no mesmo prazo depois de reativar. As organizações irmãs não mudam. Com o contexto de outra organização, o `UPDATE (status)` da organização-alvo não muda nada, e o `app_api` recebe `42501`.

## Regras de build

O `ArchitectureTest` confere, com classes-isca em `archfixtures`:

- o código de `ops.cli` e todo `main` de linha de comando não declaram ator por conta própria (`ActorContext`, `AuditActor.platform`, construtor de `AuditActor` ou `ActorType.PLATFORM`) e só chegam ao `AuditTrail.append` por um método que passa pela `OperatorIdentity`. A busca segue as chamadas método a método, em dois saltos ou mais (a ferramenta chama um serviço que grava), dentro de lambda e por interface injetada, descendo às implementações;
- nenhum módulo depende de `ops.cli`, nem em dois saltos;
- `ops.cli` não usa o pacote `internal` de outro módulo;
- toda classe com `main` está na lista fixa do teste: `OkeiApplication` e `OpsTool`;
- a troca de escopo do `TenantContext` só é chamada de `ops.cli`, direto, em dois saltos, por lambda e por interface injetada.

O `append` já recusa o ator `platform` em tipo de evento que não é automático; as regras fecham o outro lado. O ArchUnit vê só o que o bytecode chama: reflexão e beans buscados por nome ficam com a revisão de código.

## Ferramenta interna nova

Uma ferramenta interna nova fica em `ops.cli` e obtém o ator só pela `OperatorIdentity`: ela recebe o `--operator` do comando, abre a transação pelo `TenantContext` no escopo em que vai agir e chama `identity.call(operador, trabalho)` dentro dela. Nada de declarar ator por conta própria. Quando a ação é numa conta, a ferramenta abre o escopo `account` da conta, e o evento sai com `actor_type = operator`, `actor_id` do operador e `on_behalf_of` igual à conta, que o enxerga com a credencial dela; a conta irmã e outra organização não o veem. O ator e o `on_behalf_of` vêm do contexto, nunca de argumento da ação.

Antes desta ferramenta, o `okei-platform` não tinha ferramenta interna de linha de comando: a única classe com `main` era a aplicação. O reconhecimento de parada da âncora é um procedimento de SQL com a credencial administrativa do banco (`docs/dev/anchor.md`), não grava evento na trilha e não passa pela `OperatorIdentity`.
