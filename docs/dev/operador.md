# Operador da plataforma e ferramenta de operação

Toda ação interna da plataforma, como criar uma organização ou desativá-la, é feita por um operador cadastrado e fica na trilha com ele como ator. A ferramenta de operação é o perfil `ops` do `okei-platform`, uma linha de comando sem servidor web, que conecta ao banco principal como `app_ops`.

## Operadores

A tabela `operator` guarda os operadores: id (UUIDv7), nome de exibição, estado (`active` ou `inactive`), `created_at`, `created_by`, `status_changed_at` e `status_changed_by`. Ela não tem tenant nem RLS, e o cadastro não grava evento de trilha: quem criou e quem mudou o estado ficam na própria linha. Os instantes vêm do `Clock` da aplicação. O nome de exibição é dado pessoal e nasce com `SET STATISTICS 0`.

O primeiro operador nasce com `register-operator --bootstrap --name <nome>`, sem `--operator`, e fica com `created_by` nulo. A opção só é aceita com a tabela vazia. Depois que existe qualquer operador, ativo ou inativo, ela é recusada sem gravar nada (`erro: bootstrap_refused`).

Os demais nascem com `register-operator --name <nome> --operator <id>`, e `created_by` recebe o id de quem cadastrou. `deactivate-operator --target <id> --operator <id>` inativa um operador e grava `status_changed_at` e `status_changed_by` na mesma transação. A ferramenta recusa inativar o último operador ativo (`erro: last_active_operator`): sem operador ativo nenhum comando roda, e o `--bootstrap` não volta a valer. O M1 não tem comando de reativação de operador.

O cadastro e a inativação tomam uma trava consultiva de transação com chave fixa antes de qualquer leitura. A trava não espera (`pg_try_advisory_xact_lock`, a única variante aceita no código de produção): a execução que não a consegue termina com `erro: registry_busy` e pode ser repetida. Duas execuções simultâneas de `--bootstrap` criam exatamente um operador, e a outra termina com código de saída diferente de zero.

## Identidade exigida

Toda ferramenta interna recebe o operador pelo argumento obrigatório `--operator <id>` e passa pela `OperatorIdentity`, do pacote `iam.operator`. Na transação da ação, ela lê o estado do operador com `FOR SHARE` e só aceita operador `active`; em seguida declara o ator `operator` no contexto de ator da trilha (`ActorContext`) para o trabalho, que some quando o trabalho termina, com sucesso ou com exceção. A execução seguinte da mesma thread começa sem ator. Não há cache: o operador inativado deixa de valer na execução seguinte.

Sem `--operator`, com identificador malformado, de operador inexistente ou de operador inativo, todo comando responde igual (`erro: operator_refused`, código de saída 3) e não grava nada. O identificador malformado é recusado antes de qualquer SQL.

**Limite do M1.** A ferramenta identifica o operador, mas não o autentica. Quem tem a credencial do `app_ops` pode se declarar outro operador ativo, e a trilha grava o identificador declarado. O controle real é a custódia da credencial do `app_ops` e o acesso à máquina em que a ferramenta roda. A autenticação forte do operador fica para depois do M1.

## Papel app_ops

O `app_ops` é um login próprio, sem `BYPASSRLS`, sem `SUPERUSER`, `CREATEROLE`, `CREATEDB` nem `REPLICATION`, e não é dono de tabela nem de função. A matriz de grants está em `docs/dev/tenant-isolation.md`, seção "Operadores e o papel app_ops", e é lista fixa no `RlsCatalogIT`. Ele só executa `open_tenant_context`: nenhuma função de bootstrap nem de transição de fila. No ambiente local, a senha é `OKEI_DB_OPS_PASSWORD`, gerada por `scripts/dev-credentials.sh` (`docs/dev/ambiente-local.md`).

## Perfil ops

A ferramenta é a classe `io.github.okeimind.ops.cli.OpsTool`. Ela sobe só com o perfil `ops`, sem servidor web (`spring.main.web-application-type=none`), com uma lista fechada de configurações automáticas: banco, transação, contexto de tenant, trilha e operadores. Não carrega a cadeia de segurança da `/v1`, a fila de jobs, o keystore, o storage nem a TSA.

- O perfil `ops` recusa subir junto de `api`, `worker`, `seal` ou `validator`, e a mensagem nomeia os perfis. A recusa vale também para a aplicação principal (`OkeiApplication`), que com o perfil `ops` não sobe de jeito nenhum: o perfil sobe só pela ferramenta.
- Na subida, a ferramenta confere que conecta como `app_ops`. Com `app_api`, `app_worker`, `app_seal` ou `app_validator`, a subida é recusada.
- Só o perfil `ops` define o usuário `app_ops` (`application-ops.yml`). Os perfis `api`, `worker`, `seal` e `validator` não têm bean da ferramenta nem propriedade com esse usuário; um teste de contexto por perfil confere isso, porque o ArchUnit só vê dependência direta.
- Os argumentos da linha de comando nunca viram propriedade do Spring. URL e senha do banco vêm do ambiente (`SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_PASSWORD`), e `okei.environment` é obrigatório, como em toda subida (`OKEI_ENVIRONMENT`). O ambiente da organização (`production` ou `sandbox`) é argumento do comando e não se confunde com ele.
- No perfil `ops`, o log JSON vai para a saída de erro, a partir de `WARN`.

## Comandos

| Comando | Opções |
|---|---|
| `register-operator` | `--name <nome> --operator <id>`, ou `--bootstrap --name <nome>` |
| `deactivate-operator` | `--target <id> --operator <id>` |
| `create-organization` | `--environment <production\|sandbox> --name <nome> --operator <id>` |
| `issue-organization-credential` | `--organization <id> --environment <production\|sandbox> --operator <id>` |
| `deactivate-organization` | `--organization <id> --operator <id>` |
| `reactivate-organization` | `--organization <id> --operator <id>` |

Comando ou opção desconhecidos, opção repetida, ambiente fora de `production` e `sandbox`, nome vazio, em branco ou acima de 200 caracteres e identificador de alvo malformado são recusados antes de a ferramenta subir, com código de saída 2. A mensagem nomeia a opção, nunca o valor.

Códigos de saída: 0 no sucesso; 2 para argumento inválido; 3 para identidade recusada; 4 para recusa pelo estado (organização, operador alvo, primeiro operador, trava ocupada); 5 para falha do banco ou da trilha; 6 quando a ferramenta não sobe; 1 para falha inesperada.

## Ferramenta interna nova

Uma ferramenta interna nova fica em `ops.cli` e obtém o ator só pela `OperatorIdentity`: ela recebe o `--operator` do comando, abre a transação pelo `TenantContext` no escopo em que vai agir e chama `identity.call(operador, trabalho)` dentro dela. Nada de declarar ator por conta própria. Quando a ação é numa conta, a ferramenta abre o escopo `account` da conta, e o evento sai com `actor_type = operator`, `actor_id` do operador e `on_behalf_of` igual à conta, que o enxerga com a credencial dela; a conta irmã e outra organização não o veem. O ator e o `on_behalf_of` vêm do contexto, nunca de argumento da ação.

Antes desta ferramenta, o `okei-platform` não tinha ferramenta interna de linha de comando: a única classe com `main` era a aplicação. O reconhecimento de parada da âncora é um procedimento de SQL com a credencial administrativa do banco (`docs/dev/anchor.md`), não grava evento na trilha e não passa pela `OperatorIdentity`.
