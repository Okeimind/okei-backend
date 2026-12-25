# Gatilhos do banco principal

Parte das regras do banco principal está em gatilhos: a trilha e o checkpoint só crescem, a conclusão dos controles leva a hora do banco, o outbox exige o evento de trilha e os envelopes seguem as máquinas de estado. Os papéis de runtime não mexem neles. Quem tem a credencial do `app_migrator`, dono das tabelas, ou a do administrador desliga um gatilho, o troca, o remove ou muda o corpo da função dele, e o dado passa a entrar sem a regra. A migração `V23__control_run.sql` diz isso no comentário dela.

O `worker` confere em execução se essas definições ainda são as das migrações (`ops.internal.guard`). A conferência aponta o desvio. Ela não o impede nem o desfaz.

## O que é conferido

A lista fixa está em `MainTriggers`: 27 gatilhos em 16 tabelas de `public`, com 19 funções. Dessas, 18 são executadas pelos gatilhos, e a `status_transition_allowed` é chamada pelas guardas de `envelope`, `document`, `signer` e `signing_link`.

| Tabelas | O que os gatilhos impõem |
|---|---|
| `envelope`, `document`, `signer`, `signing_link`, `signature_field`, `file` | Máquinas de estado e imutabilidade (`docs/dev/envelopes.md`) |
| `audit_event`, `audit_chain` | Trilha encadeada e só de acréscimo (`docs/dev/audit.md`) |
| `audit_checkpoint`, `audit_checkpoint_leaf`, `audit_anchor_halt`, `audit_anchor_halt_ack` | Checkpoint e parada da âncora só de acréscimo (`docs/dev/anchor.md`) |
| `api_credential` | A revogação gravada não volta a nulo nem muda de instante (`docs/dev/tenant-isolation.md`) |
| `notification` | A linha nasce enviada ou recusada, e nunca já expurgada (`docs/dev/tenant-isolation.md`) |
| `outbox_event` | Evento de trilha correspondente (`docs/dev/outbox.md`) |
| `control_run` | Hora do banco e nenhuma remoção (`docs/dev/anchor.md`) |

De cada tabela, são lidos todos os gatilhos do `pg_trigger`, menos os internos do sistema, das chaves estrangeiras. O achado tem um de quatro itens:

- `trigger`: gatilho a mais numa dessas tabelas, ou um da lista que falta ou tem outro momento, evento, nível, condição, função ou adiamento. O estado (`tgenabled`) esperado é `O`, o que o `CREATE TRIGGER` deixa: desligado (`D`), só em réplica (`R`) e sempre (`A`) são desvio.
- `trigger_function`: função da lista que falta, ou com outra definição ou outro dono. A definição é comparada pelo SHA-256 da saída inteira do `pg_get_functiondef`: nomes, modos, tipos e padrões dos parâmetros, retorno, linguagem, volatilidade, `STRICT`, `LEAKPROOF`, paralelismo, custo, `SECURITY`, ajustes e corpo. O corpo sozinho não basta: a `status_transition_allowed` recriada com os nomes `p_from` e `p_to` trocados tem o mesmo corpo e aceita as transições ao contrário. O `SECURITY` e os ajustes (`proconfig`) também são lidos à parte, e o dono só à parte, porque a definição não o traz. A função usada em duas tabelas aparece nas duas, e a função chamada aparece em todas as tabelas de quem a chama. Outra função de `public` com o mesmo nome e outros argumentos também é desvio, porque poderia receber a chamada.
- `rule`: regra (`CREATE RULE`) em qualquer tabela de `public`, dentro ou fora da lista, comum, particionada ou partição. Uma regra troca ou acrescenta comandos antes de o gatilho agir, sem tocar nele. Só passa a `_RETURN` das visões. Numa tabela fora da lista, o rótulo é `other`.
- `role`: papel que pode pôr a própria sessão em `session_replication_role = replica`, em que os gatilhos com `tgenabled` `O` não disparam. O rótulo da tabela é `none`.

O item `role` olha os papéis da aplicação (`ExpectedRoleMemberships`), o dono do banco e os membros diretos do `app_migrator`, que são quem migra. Nenhum deles pode ser superusuário, nem ter `SET` ou `ALTER SYSTEM` no parâmetro, dado direto, a `PUBLIC` ou por filiação, em qualquer salto. Quem responde é a `has_parameter_privilege` do PostgreSQL, perguntada também de cada papel de que ele é membro: sozinha, ela só vê o que é herdado, e um membro sem herança chega ao privilégio com `SET ROLE`. O administrador do Compose local é superusuário, e por isso o `worker` local acusa esse item (`docs/dev/implantacao-das-migracoes.md`). Ali o achado do administrador esconde o de qualquer outro papel, porque a série e a linha são as mesmas; quem confere papel por papel é o `MainTriggerCatalogIT`.

A leitura usa a conexão do próprio `worker`, com o papel `app_worker`, e só tabelas e funções de `pg_catalog`, que todo papel lê. Cada item é lido numa transação própria, com `search_path` e `quote_all_identifiers` fixados por `SET LOCAL`: os dois mudam o texto que o banco devolve, e um valor gravado no banco ou no papel faria todas as funções parecerem alteradas. Não há grant, migração nem dado de tenant envolvido.

## Quando roda e o que publica

A conferência roda na subida do `worker` e depois a cada `okei.main-trigger-guard.interval`, uma instância por vez, com a trava `main-trigger-guard` do ShedLock por até 10 minutos. O padrão é 24 h. Fora do modo local, o `worker` não sobe com o intervalo abaixo de 1 h ou acima de 1 dia (`docs/dev/anchor.md`, seção "Limites dos agendamentos de segurança"). Se outra instância está com a trava, a rodada é pulada e vale a seguinte. A trava gravada além dos 10 minutos, por um relógio do banco adiantado, é cortada na tentativa seguinte, e a rodada sai até 11 minutos depois (`docs/dev/anchor.md`, seção "Trava presa e o pior tempo sem rodar").

Fora do modo local, o `worker` não sobe sem a conferência. Ela não é configuração automática, e `spring.autoconfigure.exclude` não a tira. Se faltar o banco ou o laço de tarefas de que ela precisa, com `okei.jobs.enabled=false` por exemplo, o `WorkerStartupCheck` recusa a subida e cita o `MainTriggerGuardJob`. A recusa é pela falta da conferência. Um achado não impede a subida: sai na métrica e no log.

| Métrica | Tipo | Rótulos |
|---|---|---|
| `okei.main.trigger.guard.findings` | gauge | `table` e `item`: `trigger`, `trigger_function` e `rule` em cada uma das 16 tabelas, `rule` em `other` e `role` em `none`; 1 com desvio, 0 sem ele; a série não existe antes da primeira conferência concluída |
| `okei.main.trigger.guard.failures` | contador | nenhum; rodadas em que alguma leitura falhou |
| `okei.main.trigger.guard.last.success` | gauge | nenhum; instante da última conferência concluída, com ou sem achado |

Cada achado sai também numa linha de log `ERROR`, `main_trigger_changed: table <tabela> fails <item>`. Nem o log nem a métrica trazem a definição, o corpo, o hash ou o nome do objeto alterado, que é escolhido por quem altera. Para ver o que mudou, compare o catálogo (`\d+ <tabela>`, que mostra também as regras, e `\sf <função>` no `psql`) com a migração. Para as regras de tabelas fora da lista, consulte `pg_rules`.

O achado do item `role` também não traz o nome do papel. Para saber qual é, o administrador roda no banco principal:

```sql
SELECT r.rolname AS papel, s.rolname AS vem_de, s.rolsuper AS superusuario,
       has_parameter_privilege(s.oid, 'session_replication_role', 'SET') AS set,
       has_parameter_privilege(s.oid, 'session_replication_role', 'ALTER SYSTEM') AS alter_system
  FROM pg_roles r
  JOIN pg_roles s ON pg_has_role(r.oid, s.oid, 'MEMBER')
 WHERE (r.rolname LIKE 'app\_%'
        OR r.oid = (SELECT datdba FROM pg_database WHERE datname = current_database())
        OR EXISTS (SELECT 1 FROM pg_auth_members m
                    WHERE m.member = r.oid AND m.roleid = 'app_migrator'::regrole))
   AND (s.rolsuper
        OR has_parameter_privilege(s.oid, 'session_replication_role', 'SET, ALTER SYSTEM'))
 ORDER BY 1, 2;
```

`papel` é o que a conferência acusa, e `vem_de` é ele mesmo ou o papel de que ele é membro e que tem o privilégio. Quem migra é membro dos papéis da aplicação: um privilégio que chega a um deles aparece também na linha do administrador, com o mesmo `vem_de`, e é nesse papel que se tira o privilégio. Um superusuário aparece como membro de todos, e a linha que importa é a dele com ele mesmo. O `MainTriggerGuardIT` roda esta consulta com o texto daqui.

Os quatro itens são lidos cada um com a própria consulta e a própria conexão. Se a leitura de um falha, os desvios dos outros saem do mesmo jeito, na métrica e no log, e a rodada conta uma vez em `failures`, sem avançar o `last.success`. A falha sai no log pela classe da exceção e não derruba o `worker`; a rodada seguinte tenta de novo.

O 0 só sai de uma rodada que leu os quatro itens. Antes da primeira, e depois de uma que falhou, as séries sem desvio não existem: a ausência quer dizer que não há resposta. O desvio já apontado num item que a rodada não leu continua em 1.

A rodada que nem começa não conta em `failures`: a trava com outra instância, o banco que não responde ao pedido da trava ou o agendador parado deixam o contador em 0 e as séries sem valor novo. Quem mostra isso é a idade do `last.success`, com teto de 27 h, como nos outros controles diários: o intervalo de 24 h mais 3 h de folga. Enquanto o processo não concluiu nenhuma, a série não existe, e a regra usa a idade da subida (`docs/dev/anchor.md`, seção "Última execução concluída de cada controle").

O `last.success` só existe depois da primeira conclusão do processo: a conferência não grava nada no banco, e por isso roda em toda subida. Com mais de uma instância, cada uma publica o que ela mesma viu, e basta uma com 1 para haver desvio. A regra do alerta fica no monitoramento, fora deste código, e ainda não está configurada.

## Como mudar um gatilho ou uma função da lista

A migração que cria, muda ou remove um gatilho de `public`, ou muda a função de um, leva no mesmo commit:

1. a linha em `MainTriggers`, com o SHA-256 da definição nova se a função mudou;
2. o mesmo valor, escrito à mão, em `MainTriggerExpectations`, no teste;
3. a tabela, se é a primeira vez que ela tem gatilho, em `MainTriggerExpectations.TABLES` e nas duas tabelas deste guia, a do que os gatilhos impõem e a do que acusa o dado alterado;
4. as contagens de gatilhos, tabelas, funções e séries, em `MainTriggersTest`, `MainTriggerCatalogIT`, `MainTriggerGuardMetricsTest`, `MainTriggerGuardDocsTest`, neste guia e no README.

Se a função passa a chamar outra de `public`, a chamada entra em `MainTriggers.CALLS`, e a função chamada entra na lista de funções das duas classes, com os tipos dos argumentos.

O SHA-256 é o da definição que o banco escreve, num PostgreSQL 18 com a migração aplicada. Uma versão maior do PostgreSQL pode escrevê-la de outro jeito, e aí os valores mudam junto com a imagem do banco:

```sql
SELECT encode(sha256(convert_to(
         pg_get_functiondef('public.control_run_database_time()'::regprocedure), 'UTF8')), 'hex');
```

O `MainTriggerCatalogIT` lê o catálogo do banco migrado e reprova o gatilho de `public` que não está na lista. A falha cita o nome e a tabela e traz prontas as linhas do gatilho e da função dele, com o SHA-256, como o banco as escreve. Confira cada linha contra a migração antes de copiar: ela diz o que está no banco, e não se está certo. Um gatilho que a conferência não precisa vigiar entra na lista de exceção desse teste, com o motivo por escrito. Ela está vazia. Entrada sem uso, nas duas listas, também reprova.

O PostgreSQL não registra a chamada feita dentro de um corpo em PL/pgSQL. O mesmo teste procura, no `prosrc` de cada função da lista, o nome das outras funções de `public`, segue as que encontra e reprova a que não está na lista. A busca é pelo nome: um nome citado só num comentário do corpo também reprova, e nesse caso o comentário muda. Um nome montado em tempo de execução, com `EXECUTE`, escapa.

Ele também reprova qualquer regra numa tabela de `public`. Uma migração que precise de regra muda antes esta conferência.

Durante a implantação, um `worker` da versão anterior acusa a definição nova até ser trocado.

## O que ela não vê

- O dado gravado enquanto um gatilho esteve desligado e foi religado antes da rodada seguinte. A conferência olha a definição no momento da leitura, e não o que entrou na tabela.
- A janela numa transação só. O dono das tabelas desliga o gatilho, ou troca a função, grava ou apaga e desfaz a mudança antes do `COMMIT`. Nenhuma outra sessão chega a ver o desvio, e rodar a conferência mais vezes não muda isso.
- A janela entre duas rodadas, de até um dia no padrão. O desvio feito logo depois de uma rodada só aparece na seguinte.
- `ALTER TABLE ... ALTER COLUMN ... TYPE ... USING`, que reescreve os dados da tabela por uma expressão sem disparar os gatilhos de linha nem os desligar.
- A troca da tabela por uma cópia com o mesmo nome, outros dados e os mesmos gatilhos recriados. A conferência compara nomes e definições.
- A herança (`INHERITS`), a definição das colunas e as políticas de RLS. A linha gravada direto numa tabela filha não passa pelos gatilhos da tabela mãe e aparece em quem lê a mãe sem `ONLY`, como fazem hoje as leituras da trilha. Esta conferência não lê nenhuma das três.
- O que um superusuário de fora da lista de papéis faz sem mudar a definição. Com `session_replication_role = replica`, os gatilhos não disparam na sessão dele, e o catálogo continua igual. Ele também pode deixar o parâmetro gravado num papel ou no banco (`ALTER ROLE ... SET`, `ALTER DATABASE ... SET`) ou na configuração do servidor, e a conferência não lê essas configurações.
- O papel de fora da lista que chega ao `app_migrator` a dois saltos ou mais. O item `role` olha os membros diretos. Com `SET` no `session_replication_role`, um papel desses põe a sessão em `replica` e grava ou apaga como dono das tabelas. O privilégio no parâmetro só um superusuário dá, antes.
- A função de outro esquema chamada por uma da lista. As da lista têm `search_path` fixo e hoje só chamam `public` e `pg_catalog`.
- As restrições e os grants das mesmas tabelas. Esta conferência não os lê; os testes da compilação conferem os das migrações, como fazem com as políticas de RLS.
- O próprio `worker` parado ou trocado. A idade do `last.success` é o que mostra a conferência que deixou de rodar.

### O que cobre esses casos

Quem faz isso é o dono das tabelas ou o administrador, que também reescreve as linhas. Contra ele, a defesa é a que está fora do banco, e só a trilha tem uma.

| Tabelas | O que acusa o dado alterado |
|---|---|
| `audit_event`, `audit_chain`, `audit_checkpoint`, `audit_checkpoint_leaf` | A verificação completa contra a WORM (`WormVerifier`, em `docs/dev/anchor.md`). Ela recalcula o hash de cada evento, compara com a folha do checkpoint e compara o checkpoint com o objeto da WORM. Vale para o evento coberto por um checkpoint. O gravado depois do último pode ser trocado sem deixar sinal até o checkpoint seguinte, e a janela é de até 5 minutos com a âncora funcionando |
| `audit_anchor_halt`, `audit_anchor_halt_ack` | Nada acusa a parada apagada ou o reconhecimento falso. Enquanto a divergência de conteúdo existir, a conferência diária da âncora grava a parada de novo |
| `envelope`, `document`, `signer`, `signing_link`, `signature_field`, `file` | Nada. Nenhum job compara o estado com a trilha |
| `api_credential` | Nada. Nenhum job compara a credencial com a trilha |
| `notification` | Nada. Nenhum job compara a linha com a trilha nem com o provedor |
| `outbox_event` | Nada. A entrega que confere o evento da trilha antes de cada envio ainda não existe |
| `control_run` | Nada. O dado falso só afeta o alerta de idade dos controles |

A verificação completa não é agendada: alguém a roda. A conferência diária da âncora compara com a WORM só o conteúdo dos checkpoints, e não relê os eventos. A lacuna entre eles ela mede pelo `genTime` da linha do banco, e não por uma data lida da WORM: quem altera a linha muda também essa medida, e o que acusa a alteração é a comparação do conteúdo.

### Por que não `ENABLE ALWAYS`

Com `ENABLE ALWAYS`, os gatilhos disparariam também numa sessão em `replica`. Disparariam também quando a replicação lógica aplica as linhas, o que serviços gerenciados usam para atualizar o PostgreSQL ou trocar de instância, e a cópia pararia na regra de um dado que já passou por ela. Quem consegue pôr uma sessão em `replica` já é superusuário ou recebeu de um o privilégio, e por isso a conferência olha os papéis.

## Testes

- `MainTriggersTest`: a lista do código é a escrita no teste, e as chamadas dela são as dos corpos das migrações.
- `MainTriggerGuardTest`: cada atributo e cada parte da definição mudados sozinhos são desvio, sobre um catálogo simulado, e o SQL só cita `pg_catalog`.
- `MainTriggerGuardIT`: o banco migrado passa; gatilho desligado, só em réplica, trocado, removido, função com outro corpo ou outra parte da definição, regra e papel que põe a sessão em réplica, com o dano mostrado antes. Os ataques aos objetos são do administrador sem superusuário, e `SET session_replication_role = replica` dá `permission denied` a ele e aos papéis da aplicação.
- `MainTriggerCatalogIT`: todo gatilho de `public` está numa das listas, toda função chamada está na lista, nenhuma entrada sobra, nenhuma tabela tem regra e nenhum papel pode pôr a sessão em réplica.
- `MainTriggerGuardJobIT`: a rodada da subida com o `app_worker`, a trava entre duas instâncias, a falha e a rodada seguinte.
- `MainTriggerGuardRequiredIT`: a aplicação inteira no `worker`, com a conferência, sem ela e no modo local.
- `MainTriggerGuardConfigTest` e `MainTriggerGuardMetricsTest`: onde existe, a cadência, os limites e as séries.
