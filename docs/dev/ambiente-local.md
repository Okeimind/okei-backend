# Ambiente local

O `compose.yaml` da raiz sobe as dependências do `okei-platform` na máquina: dois PostgreSQL 18, um S3 local (SeaweedFS), o Mailpit para e-mail e o `okei-devtools` com a TSA e a LCR de teste. A aplicação roda no host com o perfil `local`.

## Pré-requisitos

- JDK 25 (`JAVA_HOME` apontando para ele).
- Docker com o Compose v2 (`docker compose`).
- Bash, para os scripts de `scripts/`.
- Python 3 (`python3` no `PATH`), para o `scripts/check-it-reports.sh`, que lê os relatórios dos testes de integração, e para o teste dele.

## Primeira subida

Na raiz do repositório, nesta ordem:

```sh
scripts/dev-credentials.sh
scripts/dev-ports.sh
scripts/dev-pki.sh
docker compose --env-file .okei-local/ports.env up -d --wait
```

1. `scripts/dev-credentials.sh` gera senhas e chaves aleatórias em `.okei-local/compose.env` (diretório 700, arquivo 600) e, a partir dele, um arquivo por serviço do Compose em `.okei-local/compose/` e um por papel da aplicação em `.okei-local/roles/` (ver "Credenciais"). Gera também a chave mestra do KMS local (ver "Chave mestra do KMS local"). O `.okei-local/` é ignorado pelo git. Sem `--force`, o script não refaz o `compose.env` existente, mas devolve a ele e à chave mestra a permissão 600 e refaz os arquivos dos serviços e dos papéis. O `.env.example` da raiz lista os nomes das variáveis, sem valor.
2. `scripts/dev-ports.sh [projeto]` grava em `.okei-local/ports.env` (arquivo 600) o nome do projeto do Compose, em `COMPOSE_PROJECT_NAME`, e um bloco de sete portas livres (ver "Serviços e portas"). Sem o nome, vale o nome do diretório do repositório, normalizado como o Compose faz. Sem `--force`, o script não refaz o arquivo existente.
3. `scripts/dev-pki.sh` gera a AC de teste em `.okei-local/pki/`, com a porta da LCR do `ports.env`, e empacota o `okei-devtools` se o jar ainda não existir.
4. `docker compose --env-file .okei-local/ports.env up -d --wait` sobe os serviços do projeto, nas portas do arquivo, e espera todos ficarem saudáveis.

Um clone ou worktree tem um projeto: o `.okei-local/` de cada um guarda as próprias senhas, as próprias portas e o próprio material da PKI. Todo comando do Compose desse clone leva o mesmo `--env-file .okei-local/ports.env`; sem ele, o Compose usa o nome do diretório como projeto e as portas padrão.

Sem os arquivos de `.okei-local/compose/`, o Compose falha antes de subir qualquer serviço. Sem o arquivo do papel em `.okei-local/roles/`, a subida no perfil `local` é recusada, e a mensagem cita as variáveis que faltam, o arquivo e o `scripts/dev-credentials.sh`, que o grava. Quem já tinha o `compose.env` de antes dos arquivos por serviço ou por papel roda `scripts/dev-credentials.sh` de novo, sem `--force`: as senhas continuam as mesmas. Sem o diretório `.okei-local/pki/` ou `okei-devtools/target/`, o Compose recusa a montagem em vez de criar um diretório vazio; sem o jar em `target/`, o serviço `okei-devtools` sai com uma mensagem que pede o `package`. Nos três casos, rode os passos acima.

Para derrubar:

```sh
docker compose --env-file .okei-local/ports.env down       # mantém os volumes (dados dos bancos e do S3)
docker compose --env-file .okei-local/ports.env down -v    # apaga também os volumes
```

A WORM local (`.okei-local/worm` da raiz, também quando a aplicação ou os testes rodam no diretório do módulo) fica fora do Compose e sobrevive ao `down -v`. Quem apaga o volume do banco e sobe a aplicação à mão apaga também `.okei-local/worm/checkpoints/`: sem isso, o job de checkpoint do perfil `worker` encontra na WORM checkpoints que o banco novo não tem e para com `checkpoints_missing` (`docs/dev/anchor.md`). O `LocalEnvironmentIT` faz essa limpeza sozinho quando o banco é novo.

## Serviços e portas

Toda porta é publicada só em `127.0.0.1`, fora das portas padrão de cada serviço, para não colidir com o que já estiver instalado na máquina. Cada porta do host vem de uma variável, lida do `.okei-local/ports.env` pelo `--env-file`; sem a variável, vale o padrão. Variável de ambiente com o mesmo nome passa à frente do arquivo. Nenhuma variável troca o endereço `127.0.0.1`.

| Serviço | Imagem | Variável | Padrão | Uso |
|---|---|---|---|---|
| `postgres` | `postgres:18` | `OKEI_PORT_POSTGRES` | 15432 | Banco principal `okei`, administrador `okei_admin` |
| `postgres-keystore` | `postgres:18` | `OKEI_PORT_KEYSTORE` | 15433 | Banco do keystore `okei_keystore`, administrador `okei_keystore_admin` |
| `seaweedfs` | `chrislusf/seaweedfs:4.57` | `OKEI_PORT_S3` | 18333 | S3 local (`http://localhost:<porta>`, estilo de caminho, região `us-east-1`) |
| `mailpit` | `axllent/mailpit:v1.35.0` | `OKEI_PORT_SMTP` | 11025 | SMTP |
| `mailpit` | `axllent/mailpit:v1.35.0` | `OKEI_PORT_MAILPIT` | 18025 | Interface e API em `http://localhost:<porta>` |
| `okei-devtools` | `eclipse-temurin:25.0.5.1_2-jre` | `OKEI_PORT_TSA` | 18318 | TSA em `http://localhost:<porta>/tsa` |
| `okei-devtools` | `eclipse-temurin:25.0.5.1_2-jre` | `OKEI_PORT_CRL` | 18319 | LCR em `http://localhost:<porta>/crl/` |

O `scripts/dev-ports.sh` escolhe as sete portas num bloco entre 20000 e 29999, de dez em dez; o primeiro bloco tentado sai do nome do projeto. Um bloco serve quando nenhuma das sete portas atende em `127.0.0.1` e nenhum contêiner do Docker, parado ou não, a publica. Para escolher outro bloco, rode `scripts/dev-ports.sh --force` e, em seguida, `scripts/dev-pki.sh --force`. Nenhum serviço fixa `container_name`: contêineres, rede e volumes levam o nome do projeto.

Licenças das imagens: PostgreSQL (licença PostgreSQL), SeaweedFS (Apache-2.0), Mailpit (MIT), Temurin (GPLv2 com exceção de classpath, só no ambiente local).

O SeaweedFS roda em modo `mini`, com telemetria, interface de administração, WebDAV e broker de mensagens desligados. Só a porta do S3 é publicada.

## Credenciais

| Variável | Quem usa |
|---|---|
| `OKEI_DB_ADMIN_PASSWORD` | Administrador do banco principal, `okei_admin`; o Flyway do perfil `local` roda com ele |
| `OKEI_DB_API_PASSWORD`, `OKEI_DB_WORKER_PASSWORD`, `OKEI_DB_SEAL_PASSWORD`, `OKEI_DB_VALIDATOR_PASSWORD` | Papéis de runtime `app_api`, `app_worker`, `app_seal` e `app_validator` |
| `OKEI_DB_OPS_PASSWORD` | Papel `app_ops`, da ferramenta de operação (perfil `ops`, `docs/dev/operador.md`) |
| `OKEI_KEYSTORE_DB_ADMIN_PASSWORD` | Administrador do banco do keystore, `okei_keystore_admin`; as migrações de `db/keystore` rodam com ele |
| `OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD`, `OKEI_KEYSTORE_DB_APP_PASSWORD` | Papéis do keystore `ks_migrator` (dono das tabelas) e `ks_app` (runtime) |
| `OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD` | Papel do keystore `ks_maintainer`, da reescrita diária do `worker` |
| `OKEI_S3_ACCESS_KEY`, `OKEI_S3_SECRET_KEY` | Identidade de administrador do S3 local |

No perfil `local`, cada papel da aplicação lê só as credenciais que usa, em `.okei-local/roles/<papel>.env`, e conecta ao banco principal com o usuário dele:

| Papel | Usuário do banco | Variáveis |
|---|---|---|
| `api` | `app_api` | `OKEI_DB_ADMIN_PASSWORD`, `OKEI_DB_API_PASSWORD`, `OKEI_KEYSTORE_DB_ADMIN_PASSWORD`, `OKEI_KEYSTORE_DB_APP_PASSWORD`, `OKEI_S3_ACCESS_KEY`, `OKEI_S3_SECRET_KEY` |
| `worker` | `app_worker` | `OKEI_DB_ADMIN_PASSWORD`, `OKEI_DB_WORKER_PASSWORD`, `OKEI_KEYSTORE_DB_ADMIN_PASSWORD`, `OKEI_KEYSTORE_DB_APP_PASSWORD`, `OKEI_KEYSTORE_DB_MAINTAINER_PASSWORD`, `OKEI_S3_ACCESS_KEY`, `OKEI_S3_SECRET_KEY` |
| `seal` | `app_seal` | `OKEI_DB_ADMIN_PASSWORD`, `OKEI_DB_SEAL_PASSWORD`, `OKEI_KEYSTORE_DB_ADMIN_PASSWORD`, `OKEI_KEYSTORE_DB_APP_PASSWORD`, `OKEI_S3_ACCESS_KEY`, `OKEI_S3_SECRET_KEY` |
| `validator` | `app_validator` | `OKEI_DB_ADMIN_PASSWORD`, `OKEI_DB_VALIDATOR_PASSWORD` |
| `ops` | `app_ops` | `OKEI_DB_OPS_PASSWORD` |

Só o `ops` recebe a `OKEI_DB_OPS_PASSWORD`. O perfil `local` sem papel lê o arquivo do `api`. Dois papéis no mesmo processo, como em `local,api,worker`, são recusados na subida, com ou sem o perfil `local`: suba um processo por papel. A aplicação não lê o `compose.env`.

Limite: as senhas de administração, do `okei_admin` e do `okei_keystore_admin`, chegam a todo papel que aplica migrações na subida: `api`, `worker` e `seal` nos dois bancos, `validator` só no principal. O processo continua com elas depois da subida. O `ops` não aplica migração e não as recebe. A separação é do que cada processo carrega: os arquivos são todos do mesmo usuário da máquina, e um processo dele consegue abrir os outros. Fora do modo local, o perfil `local` não sobe, nenhum destes arquivos é lido, e as credenciais vêm do ambiente de cada processo.

Cada serviço lê por `env_file` só as variáveis que usa, em `.okei-local/compose/<serviço>.env`:

| Arquivo | Variáveis |
|---|---|
| `postgres.env` | `OKEI_DB_ADMIN_PASSWORD`, as quatro senhas dos papéis de runtime e a do `app_ops` |
| `postgres-keystore.env` | `OKEI_KEYSTORE_DB_ADMIN_PASSWORD` e as senhas de `ks_migrator`, `ks_app` e `ks_maintainer` |
| `seaweedfs.env` | `OKEI_S3_ACCESS_KEY`, `OKEI_S3_SECRET_KEY` |

O Mailpit e o `okei-devtools` não recebem credencial. O `LocalEnvironmentFilesTest` confere que o arquivo de cada serviço tem exatamente as variáveis citadas na definição dele e nos scripts que ele monta. O `LocalEnvironmentCredentialsTest` carrega a configuração de cada papel e confere que ele lê exatamente as variáveis da tabela, que são as citadas nas propriedades dele. O `compose.yaml` e o `application-local.yml` não têm senha literal; o `LocalEnvironmentFilesTest` confere isso, o `.env.example` sem valor e as portas só em `127.0.0.1`.

Os bancos gravam a senha no volume na primeira subida. Depois de `scripts/dev-credentials.sh --force`, recrie os volumes com `docker compose --env-file .okei-local/ports.env down -v` antes de subir de novo. Sem `--force`, o script acrescenta ao `compose.env` as variáveis que faltam, como as senhas dos papéis do keystore, e mantém as que já existem; quando ele avisa que acrescentou alguma, recrie os volumes, porque o PostgreSQL só cria os papéis com o volume vazio.

## Papéis do banco principal

A migração `V1__baseline_roles.sql` cria os papéis sem senha. No ambiente local:

1. Na primeira subida, com o volume vazio, o PostgreSQL roda `scripts/compose/postgres-runtime-roles.sh`, que cria `app_api`, `app_worker`, `app_seal`, `app_validator` e `app_ops` com as senhas de `.okei-local/compose/postgres.env`. Num volume criado antes do `app_ops`, a V22 cria o papel sem senha, e a ferramenta não conecta: recrie o volume com `docker compose --env-file .okei-local/ports.env down -v`.
2. Na primeira execução da aplicação no perfil `local`, o Flyway aplica as migrações com o administrador `okei_admin`. A V1 encontra os papéis já criados, confere os atributos e mantém as senhas. O script do Compose cria os papéis com os atributos certos, então ela não altera nenhum; um atributo a mais num deles faria a migração falhar. Ela também cria o `app_migrator` e o `app_bootstrap`, sem senha.
3. Cada papel da aplicação conecta com o usuário dele (tabela em "Credenciais").

### Checksum mismatch: recriar o banco local

Os blocos de papel da V1, da V6 e da V22 do banco principal e da V1 e da V3 do keystore foram corrigidos na origem, para a mesma cadeia rodar com um administrador sem superusuário. O checksum das cinco mudou, e o Flyway recusa a migração editada num banco que já a aplicou. A aplicação não sobe, e o log traz:

```
Migration checksum mismatch for migration version 1
```

Todo banco local criado antes disso precisa ser recriado. Em cada clone ou worktree que tenha um Compose:

```sh
docker compose --env-file .okei-local/ports.env down -v
rm -rf .okei-local/worm
docker compose --env-file .okei-local/ports.env up -d --wait
```

A WORM local sai junto porque guarda checkpoints que o banco novo não tem (`docs/dev/anchor.md`). As credenciais de `.okei-local/compose.env` e a chave mestra do KMS local não mudam. Os `*IT` com Testcontainers criam o banco a cada execução e não pedem nada.

A exceção vale só para essas cinco migrações e só para essa correção: depois dela, nenhuma migração publicada muda. O `MigrationChecksumTest` guarda a lista com o SHA-256 de cada migração, e o build recusa a edição de uma publicada. O `flyway repair` não serve aqui: ele aceita o checksum novo e deixa o banco sem as concessões que a correção acrescentou.

As pré-condições de quem migra, no banco principal e no keystore, estão em `docs/dev/implantacao-das-migracoes.md`.

## Chave mestra do KMS local

O `scripts/dev-credentials.sh` grava 32 bytes aleatórios em `.okei-local/kms/master.key`, com o diretório em 700 e o arquivo em 600. A chave que já existe nunca é refeita, nem com `--force`: outra chave mestra deixa ilegíveis as KEKs já gravadas no keystore local. Se a chave for apagada, o script gera outra e avisa que o volume do keystore precisa ser recriado (`docker compose --env-file .okei-local/ports.env down -v`). A chave não entra no `compose.env` nem nos arquivos por serviço ou por papel, porque nenhum contêiner a usa; só o processo da aplicação a lê, pelo caminho de `okei.kms.local.master-key-file` do perfil `local`. O adaptador recusa subir com o arquivo fora de `.okei-local/kms/master.key`, ausente, com tamanho diferente de 32 bytes ou com permissão para grupo ou outros (`docs/dev/keystore.md`).

## Papéis do keystore

O keystore tem migrações próprias em `db/keystore`, com histórico do Flyway separado do banco principal. A `V1__keystore.sql` cria os papéis `ks_migrator`, dono das tabelas, e `ks_app`, o runtime, sem senha. No ambiente local, o PostgreSQL do keystore roda `scripts/compose/postgres-keystore-roles.sh` na primeira subida, que cria os dois papéis com as senhas de `.okei-local/compose/postgres-keystore.env`; as migrações rodam com o administrador `okei_keystore_admin`, e a aplicação conecta como `ks_app`. O esquema e os grants estão em `docs/dev/keystore.md`.

Quem já tinha o volume do keystore de antes dos papéis recria o volume: `docker compose --env-file .okei-local/ports.env down -v`, ou só `docker volume rm` do volume `postgres-keystore-data` do projeto. A V6 do keystore converte a `signer_key` em tabela particionada só com a tabela vazia: num volume com chave já gravada, a aplicação não sobe, e a mensagem da migração manda recriar o volume (`docker compose down -v`); rode esse comando com `--env-file .okei-local/ports.env`, para que ele derrube o volume do projeto deste clone.

## Buckets do S3

Um bucket por ambiente do tenant (`production`, `sandbox`) e classe de dado (`documents`, `manifests`, `evidence-images`, `anchors`), no formato `okei-<ambiente>-<classe>`:

```
okei-production-documents        okei-sandbox-documents
okei-production-manifests        okei-sandbox-manifests
okei-production-evidence-images  okei-sandbox-evidence-images
okei-production-anchors          okei-sandbox-anchors
```

O ambiente do tenant é diferente de `okei.environment`, que diz onde a aplicação roda. Os quatro buckets `okei-sandbox-*` recebem só objetos de escopo de sandbox: a aplicação grava pelo `EnvironmentStorageAccess`, que tira o ambiente do `TenantScope` e exige a chave começando por `sandbox/` ou `production/`, igual ao escopo (guia em `docs/dev/tenant-isolation.md`, seção "Produção e sandbox"). O SeaweedFS cria os buckets na subida (opção `-bucket`), sem versionamento. O bucket de `anchors` é um bucket comum: a recusa de sobrescrita e de remoção fica no adaptador local de WORM, e não no S3.

## Aplicação no perfil local

```sh
./mvnw -pl okei-platform -am package -DskipTests
OKEI_ENVIRONMENT=local java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=local
# com a API em /v1, no papel api:
OKEI_ENVIRONMENT=local java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=local,api
```

Só o papel `api` registra a `/v1`: com `--spring.profiles.active=local` sozinho, ou com `local,worker`, a `/v1` responde 404. A API local sobe com `local,api`, e as chaves do HMAC do cursor e do balde do limite de requisições são geradas a cada subida, sem nada nos arquivos de credencial.

O `OKEI_ENVIRONMENT=local` vai no comando de execução. A subida sem `okei.environment` é recusada em qualquer perfil, e nenhum `application*.yml` do artefato define a propriedade: o perfil `local` sozinho não liga o modo local. O `scripts/dev-credentials.sh` não grava `OKEI_ENVIRONMENT` em nenhum arquivo, porque o perfil `local` importa o do papel e voltaria a ligar o modo local sozinho.

O `application-local.yml` importa o `.okei-local/roles/<papel>.env` do papel e o `.okei-local/ports.env` como arquivos de propriedades, pelo caminho relativo à raiz do repositório ou ao diretório do módulo. Variáveis de ambiente com o mesmo nome têm precedência. Cada porta usa a variável do Compose com o mesmo padrão (`${OKEI_PORT_POSTGRES:15432}`, por exemplo). O perfil:

- liga o DataSource e o Flyway (desligados no `application.yml`) e aponta para `localhost`, na porta de `OKEI_PORT_POSTGRES`;
- define em `okei.database.migration-role` e `okei.keystore.migration-role` os administradores que aplicam as migrações, `okei_admin` e `okei_keystore_admin`, para a conferência da subida (`docs/dev/implantacao-das-migracoes.md`, "Conferência na subida dos processos");
- define o banco do keystore em `okei.keystore.datasource.*` (`localhost`, porta de `OKEI_PORT_KEYSTORE`, papel `ks_app`);
- aponta a chave mestra do KMS local em `okei.kms.local.master-key-file` e o diretório da WORM local em `okei.worm.local.directory`;
- soma ao Flyway o diretório `db/local`, só deste perfil, cujo `afterMigrate.sql` grava depois de cada migrate as oito rotas de `storage_location` para os buckets do SeaweedFS, região `us-east-1`. O endpoint vem do placeholder `okei_s3_endpoint` do Flyway, que o perfil define como `http://localhost:${OKEI_PORT_S3:18333}`;
- define as chaves do S3 local e o estilo de caminho em `okei.storage.s3.*`;
- manda e-mail e SMS ao Mailpit por SMTP, em `localhost`, na porta de `OKEI_PORT_SMTP`, só no papel `worker` (`docs/dev/notificacoes.md`). O health não olha o Mailpit.

O perfil não define `okei.environment`, e nenhum outro perfil define. Modo local é o perfil `local` ou `test` ativo e, junto, `okei.environment` igual a `local` ou `test` (`LocalEnvironmentGuard.isLocalMode`), e é o único critério para ligar um adaptador local ou desligar uma guarda. O `LocalEnvironmentGuard` recusa a inicialização sem `okei.environment`, com uma mensagem que diz a propriedade e não traz valor, e em toda combinação parcial:

- sem `okei.environment`, em qualquer perfil: `--spring.profiles.active=local` sem `OKEI_ENVIRONMENT` e `--spring.profiles.active=worker` sem a propriedade não sobem;
- `okei.environment` fora da lista fechada `local`, `test`, `integration`, `staging` e `production` (`DeploymentEnvironment`). O nome é comparado como foi escrito: maiúscula ou espaço a mais também não sobe, em papel nenhum, e a mensagem não repete o valor;
- perfil `local` ou `test` com `okei.environment` diferente de `local` e `test`: `--spring.profiles.active=local --okei.environment=production` não sobe;
- `okei.environment` `local` ou `test` sem o perfil `local` nem o `test`: `--spring.profiles.active=worker --okei.environment=local` não sobe;
- bean anotado com `@LocalAdapter` fora do modo local;
- dois perfis de papel juntos, em qualquer ambiente: `--spring.profiles.active=api,worker` não sobe. Sem perfil ativo, valem os de `spring.profiles.default`.

Todo adaptador local leva `@Profile({"local", "test"})` e `@LocalAdapter`, e nenhum repete a regra: quem decide é a guarda. Teste que sobe a aplicação com `okei.environment=test` ativa também o perfil `test`. Todo teste que sobe a aplicação declara `okei.environment` (constantes em `TestEnvironments`, só no classpath de teste): `production` fora do modo local, `local` com o perfil `local` e `test` com o perfil `test`.

## TSA e LCR

O serviço `okei-devtools` roda o jar de `okei-devtools/target/` sobre o material de `.okei-local/pki/`, os dois montados só para leitura, com `serve --bind 0.0.0.0`. O `0.0.0.0` vale dentro do contêiner; no host, as portas saem só em `127.0.0.1`. O contêiner roda como root da imagem, que lê os arquivos 600 do material (conferido no macOS; no Linux o root também lê).

Endereços:

| Quem chama | TSA | LCR |
|---|---|---|
| Ferramenta ou aplicação no host, spikes | `http://localhost:<OKEI_PORT_TSA>/tsa` | URL gravada nos certificados, `http://localhost:<OKEI_PORT_CRL>/crl/...` |
| Contêiner na rede do Compose | `http://okei-devtools:18318/tsa` | Só com material gerado para `okei-devtools` (abaixo) |

A TSA e a LCR rodam no Compose ou no host, nunca nos dois ao mesmo tempo, porque usam as mesmas portas. Para rodar no host, sem Docker:

```sh
docker compose --env-file .okei-local/ports.env stop okei-devtools
java -jar okei-devtools/target/okei-devtools-*.jar serve
```

Os dois caminhos usam o mesmo material, e quem só precisa da TSA e da LCR não depende do Docker.

Nos perfis `worker` e `seal` com o perfil `local`, a `TimestampPort` fala com a TSA do Compose: o `application-local.yml` define `okei.tsa.production` e `okei.tsa.sandbox` com `http://localhost:${OKEI_PORT_TSA:18318}/tsa` e a raiz da AC de teste (`.okei-local/pki/root.crt`) como âncora de confiança. Esses dois perfis precisam da liberação do loopback no comando, `--okei.outbound.allow-loopback=true`; sem ela, a subida recusa a URL da TSA. Fora do modo local, a propriedade ligada impede a subida, e a porta exige `https` com endereço público. Os guias estão em `docs/dev/tsa.md` e `docs/dev/outbound-http.md`.

```sh
OKEI_ENVIRONMENT=local java -jar okei-platform/target/okei-platform-0.1.0-SNAPSHOT.jar \
  --spring.profiles.active=local,worker --okei.outbound.allow-loopback=true
```

Dentro do contêiner, a TSA escuta sempre em 18318 (`--tsa-port 18318`), e só a porta do host muda com `OKEI_PORT_TSA`. A LCR escuta na porta gravada no material, por isso o Compose usa `OKEI_PORT_CRL` dos dois lados do mapeamento e no healthcheck. O `scripts/dev-pki.sh` grava no material a porta de `OKEI_DEVTOOLS_CRL_PORT`; sem ela, a de `OKEI_PORT_CRL` do ambiente ou do `ports.env`; sem nenhuma, 18319. Cada clone ou worktree gera o próprio material. Depois de trocar as portas com `scripts/dev-ports.sh --force`, gere o material de novo com `scripts/dev-pki.sh --force` e recrie o serviço: sem `--force`, o `dev-pki.sh` mantém o material existente, com a porta antiga.

### Aplicação em contêiner

A URL da LCR gravada nos certificados usa `localhost`, que dentro de outro contêiner aponta para ele mesmo. Para uma aplicação que rode como contêiner na rede do Compose, gere o material com o nome do serviço:

```sh
OKEI_DEVTOOLS_CRL_HOST=okei-devtools scripts/dev-pki.sh --force
docker compose --env-file .okei-local/ports.env up -d --wait --force-recreate okei-devtools
```

Esse material só resolve dentro da rede do Compose: ferramentas no host deixam de buscar a LCR, a menos que `okei-devtools` aponte para `127.0.0.1` no `/etc/hosts`. Para voltar ao padrão, rode `scripts/dev-pki.sh --force` sem a variável. Sem `--force`, o `dev-pki.sh` mantém o material existente e informa a URL atual quando ela é diferente da pedida.

### Depois de mudar o okei-devtools

O Compose e o `dev-pki.sh` usam o jar que estiver em `okei-devtools/target/`. O `dev-pki.sh` recusa o jar mais antigo que o `pom.xml` ou que algum arquivo de `src/main` do módulo; o Compose não confere a data. Depois de mudar o módulo, empacote antes de gerar o material e de subir o Compose:

```sh
./mvnw -pl okei-devtools -am package
scripts/dev-pki.sh --force
docker compose --env-file .okei-local/ports.env up -d --wait --force-recreate okei-devtools
```

O serviço encontra o jar por `okei-devtools-*.jar` e não fixa a versão; se houver mais de um jar em `target/`, ele sai com erro e pede o `package`.

## Testes

```sh
docker compose --env-file .okei-local/ports.env up -d --wait
./mvnw -B verify
./mvnw -B -pl okei-platform -am verify -Dit.test='LocalEnvironmentIT,EnvironmentStorageIT' -Dokei.local.required=true
```

Os testes que falam com o Compose leem as portas e o nome do projeto da mesma fonte, pelo tipo `LocalPorts` (pacote `testing` dos testes do `okei-platform`): a propriedade de sistema `okei.local.port.<nome>` (`okei.local.port.postgres`, por exemplo), depois a variável `OKEI_PORT_<NOME>`, depois o `.okei-local/ports.env` e, sem nenhum, o padrão. Porta fora de 1 a 65535, texto ou duas variáveis com a mesma porta impedem o teste de começar, com uma mensagem que cita a variável. Os testes entregam as portas resolvidas ao contexto do Spring nas variáveis `OKEI_PORT_*`, e o perfil `local` conecta nelas.

Fora esses dois, os testes do `okei-platform` que sobem a aplicação não leem `.okei-local/roles/`, mesmo que os arquivos existam: o `MachineCredentialsFilter`, dos testes, tira essas credenciais da configuração. Um teste que carrega o perfil `local` sem o Compose informa as próprias, com `TestEnvironments.UNUSED_LOCAL_CREDENTIALS`; sem elas, ele é recusado na sua máquina como no CI, que não tem a pasta. O teste que usa o Compose declara `MachineCredentialsFilter.USE_MACHINE_CREDENTIALS`.

Antes de qualquer conexão com senha, o `LocalEnvironmentIT` e o `EnvironmentStorageIT` conferem pelo Docker que o contêiner que publica cada porta pertence ao projeto de `COMPOSE_PROJECT_NAME` (do ambiente, do `ports.env` ou, sem os dois, o nome do diretório normalizado). A consulta é `docker ps --filter publish=<porta> --format '{{.Label "com.docker.compose.project"}}\t{{.Label "com.docker.compose.service"}}'`, sem `sudo` e sem ler o ambiente do contêiner. O `LocalEnvironmentIT` também compara a porta de `crl.base-url` do material da PKI com `OKEI_PORT_CRL`. Os dois casos falham sempre, mesmo sem `-Dokei.local.required=true`, com estas mensagens:

- `a porta <número> do <serviço> pertence ao projeto <outro> e não ao projeto <esperado>; defina OKEI_PORT_... ou use outro projeto`;
- `a porta <número> do <serviço> responde, mas nenhum contêiner do Docker a publica; defina OKEI_PORT_... ou libere a porta`;
- `o material da PKI grava a LCR na porta <material> e o ports.env pede <ports.env>; rode scripts/dev-pki.sh --force`.

Sem o Docker na máquina, os testes só abrem a conexão TCP em cada porta, como antes, e avisam na saída que o dono não foi conferido. O `LocalEnvironmentFilesTest` falha se algum dos sete números padrão aparecer nos fontes do `okei-platform` fora do `LocalPorts` e do padrão das variáveis no `application-local.yml`.

O `LocalEnvironmentIT` roda no perfil `local`, no host, e confere: conexão com os dois bancos depois das migrações, cada papel no ar com o usuário dele no principal, um job processado pelo `worker`, os oito buckets sem versionamento, gravação e leitura de um objeto num bucket temporário, um e-mail enviado por SMTP que aparece na API do Mailpit, a LCR da intermediária baixada pela URL do material, um carimbo da TSA na porta de `OKEI_PORT_TSA` e um carimbo pedido e conferido pela `TimestampPort` nos dois ambientes, com a configuração `okei.tsa.*` do perfil `local`. Sem o Compose de pé, o teste é pulado com aviso na saída; com `-Dokei.local.required=true`, falha.

O `EnvironmentStorageIT` também roda no perfil `local`, com o Compose de pé, e confere pelo `EnvironmentStorageAccess` que cada objeto vai ao bucket do ambiente do escopo nas quatro classes, que o escopo do outro ambiente não lê o objeto nem com a chave exata, que a URL pré-assinada de PUT do sandbox grava só no bucket do sandbox e é recusada com outro bucket ou outra chave, e que sem a rota do par nada é gravado. Ele tira a rota `sandbox`/`manifests` do banco do Compose e a devolve com o mesmo id; o `afterMigrate.sql` também a regrava na próxima subida. Sem o Compose, é pulado como o `LocalEnvironmentIT`; com `-Dokei.local.required=true`, falha.

No CI, os cinco testes que falam com o Compose (`LocalEnvironmentIT`, `TsaOutboundIT`, `NotificationIT`, `SinkEnvironmentIT` e `EnvironmentStorageIT`) rodam no job `local-environment`, que segue os passos de "Primeira subida", usa `-Dokei.local.required=true` e derruba o Compose no fim. Lá, a falta de um serviço reprova em vez de pular. O job existe porque a recusa da URL pré-assinada do sandbox no bucket de produção só é provada pelo `EnvironmentStorageIT`, e ele falha se esse caso não rodar. Os casos de integração que podem ser pulados no CI ficam numa lista fechada, com o motivo (`README.md`, seção "CI"). O job `build` não roda os cinco. O `verify` local continua rodando todos, e sem `-Dokei.local.required=true` eles são pulados, com aviso, quando o Compose está fora do ar.

Os testes com Testcontainers (`*IT` do banco) usam a mesma imagem `postgres:18` e não dependem do Compose. O `StorageRoutingIT` e o `LocalStorageRoutesIT` aplicam o `db/local` e passam ao Flyway o placeholder `okei_s3_endpoint`: o primeiro com o valor da configuração do perfil `local`, o segundo com a porta do S3 do `LocalPorts`.

O prazo de subida de todo contêiner dos testes com Testcontainers é um só, definido em `ContainerStartup` (pacote `testing` dos testes do `okei-platform`): 5 minutos por padrão, trocados pela propriedade de sistema `okei.test.container-startup-timeout` ou, sem ela, pela variável de ambiente `OKEI_TEST_CONTAINER_STARTUP_TIMEOUT`, em ISO-8601 (`PT5M`) ou em segundos (`300`). Zero, negativo ou texto que não é duração impede o teste de começar. Por exemplo:

```sh
./mvnw -B -pl okei-platform -am verify -Dit.test=StorageRoutingIT -Dokei.test.container-startup-timeout=PT10M
```

Numa medição com 18 contêineres no daemon, o SeaweedFS do `StorageRoutingIT` ficou pronto em 4 a 4,4 s, sozinho e com 8 subidas ao mesmo tempo, e o PostgreSQL em 1,3 a 3,2 s. O prazo de 5 minutos só pesa quando o Docker trava. Quando o contêiner não sobe no prazo, a falha traz um diagnóstico com o estado do contêiner, o prazo e o tempo esperado, a quantidade de contêineres em execução no daemon e as últimas 50 linhas do log do contêiner. No log, o valor de toda variável de ambiente do contêiner com `PASSWORD`, `PASSWD`, `SECRET`, `ACCESS_KEY`, `TOKEN` ou `SENHA` no nome sai como `[redacted]` onde quer que apareça, também nas formas transformadas: em maiúsculas ou minúsculas, em Base64 (padrão e URL, com e sem preenchimento), em hexadecimal, com `\` antes das aspas ou da própria barra e codificado em URL. A troca pelo valor só vale para valor com 6 caracteres ou mais; um valor mais curto apareceria em palavras comuns e embaralharia o log. O Base64 do valor dentro de um texto maior (por exemplo `usuario:senha` codificado junto) não é reconhecido. Além disso, o valor de todo par com esses termos no nome sai como `[redacted]`, conheça o diagnóstico o valor ou não: `NOME=valor`, `NOME: valor`, `NOME valor` com um ou mais espaços ou tabulação, `"NOME": "valor"` em JSON e as opções de linha de comando `--nome valor`, `--nome=valor` e `-p valor`. A troca por par erra para o lado de esconder: a palavra que vem depois de um nome com um desses termos some do diagnóstico. O próprio Testcontainers também escreve o log do contêiner que falhou, sem essa troca, na saída do teste.

## Dois ambientes ao mesmo tempo

Dois clones ou worktrees sobem o Compose juntos, cada um com o próprio projeto e o próprio bloco de portas:

```sh
# no clone ou worktree A
scripts/dev-credentials.sh && scripts/dev-ports.sh okei-a && scripts/dev-pki.sh
docker compose --env-file .okei-local/ports.env up -d --wait

# no clone ou worktree B
scripts/dev-credentials.sh && scripts/dev-ports.sh okei-b && scripts/dev-pki.sh
docker compose --env-file .okei-local/ports.env up -d --wait
```

A ordem dos scripts é `dev-credentials`, `dev-ports`, `dev-pki`, porque o material da PKI grava a porta da LCR do `ports.env`. Cada `ports.env` traz o `COMPOSE_PROJECT_NAME` do seu clone (`okei-a` e `okei-b` no exemplo) e as sete variáveis de porta da tabela de "Serviços e portas". Em vez do script, as variáveis `OKEI_PORT_*` e `COMPOSE_PROJECT_NAME` também podem vir da linha de comando, desde que o `dev-pki.sh`, o Compose e os testes recebam os mesmos valores.

Os testes de cada clone leem o `ports.env` do próprio clone. Em cada um, sem nada além do arquivo:

```sh
./mvnw -B -pl okei-platform -am verify -Dit.test=LocalEnvironmentIT -Dokei.local.required=true
```

Quando a porta do arquivo é atendida pelo Compose do outro clone, o teste falha antes de conectar, com a mensagem `a porta ... pertence ao projeto okei-b e não ao projeto okei-a` (ver "Testes"). Quem passa `-p` com outro nome ao Compose cai na mesma mensagem: o nome do projeto é um só, o do `ports.env`. Quando o material da PKI foi gerado com outra porta de LCR, o teste falha com `o material da PKI grava a LCR na porta ...`, antes de baixar a LCR, e pede `scripts/dev-pki.sh --force`.

Para derrubar só o seu, use o mesmo `--env-file`: `docker compose --env-file .okei-local/ports.env down -v` apaga os contêineres, a rede e os volumes do projeto do arquivo e não toca o outro. Para limpar de vez um clone, derrube o projeto e apague o `.okei-local/ports.env`; o próximo `scripts/dev-ports.sh` escolhe um bloco novo.

## Pular os testes

O pom pai liga o `skipITs` do Failsafe ao `skipTests` (`<skipITs>${skipTests}</skipITs>`, com `skipTests` em `false` por padrão). Assim, `-DskipTests` pula o Surefire e o Failsafe juntos, e nenhum `*IT` roda, com ou sem Compose de pé:

```sh
./mvnw -B -pl okei-platform -am install -DskipTests                                   # sem *Test e sem *IT
./mvnw -B -pl okei-platform -am verify -DskipTests -DskipITs=false -Dit.test=LocalEnvironmentIT   # só os *IT pedidos
```

O `-DskipITs=false` passa à frente do valor derivado e roda só os `*IT`, sem os `*Test`. No CI, o job `build` roda `./mvnw -B -Plicense-check verify`, sem `-DskipTests` e com os `*IT` de Testcontainers, menos o `OutboxConcurrencyIT` e os que falam com o Compose, que têm jobs próprios. O `SkipTestsBuildTest` confere a ligação no pom pai e que nenhum módulo fixa outro valor.

## Docker disputado

Vários agentes podem usar o mesmo daemon do Docker ao mesmo tempo. Cada um segue este procedimento:

1. Antes de subir o Compose, confira se as portas do seu `ports.env` estão livres: `lsof -nP -iTCP:<primeira>-<última> -sTCP:LISTEN`, com a primeira e a última porta do arquivo. Com alguma ocupada por outro projeto, gere outro bloco (`scripts/dev-ports.sh --force` e `scripts/dev-pki.sh --force`). Nunca derrube o Compose de outro agente.
2. Cada clone ou worktree tem o próprio projeto, no `COMPOSE_PROJECT_NAME` do `ports.env`. Suba com `docker compose --env-file .okei-local/ports.env up -d --wait` e derrube o seu com `docker compose --env-file .okei-local/ports.env down -v` ao terminar.
3. Prefira os testes com Testcontainers, que usam portas aleatórias e não disputam as portas do Compose.
4. Quando um contêiner não sobe no prazo, repita o teste uma vez e registre a falha e o diagnóstico. Não afrouxe asserção nem aumente o prazo para fazer o teste passar; o diagnóstico mostra se o daemon estava cheio ou se o contêiner falhou.
