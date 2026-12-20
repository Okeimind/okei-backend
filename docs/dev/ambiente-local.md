# Ambiente local

O `compose.yaml` da raiz sobe as dependências do `okei-platform` na máquina: dois PostgreSQL 18, um S3 local (SeaweedFS), o Mailpit para e-mail e o `okei-devtools` com a TSA e a LCR de teste. A aplicação roda no host com o perfil `local`.

## Pré-requisitos

- JDK 25 (`JAVA_HOME` apontando para ele).
- Docker com o Compose v2 (`docker compose`).
- Bash, para os scripts de `scripts/`.

## Primeira subida

Na raiz do repositório, nesta ordem:

```sh
scripts/dev-credentials.sh
scripts/dev-pki.sh
docker compose up -d --wait
```

1. `scripts/dev-credentials.sh` gera senhas e chaves aleatórias em `.okei-local/compose.env` (diretório 700, arquivo 600) e, a partir dele, um arquivo por serviço do Compose em `.okei-local/compose/` (ver "Credenciais"). Gera também a chave mestra do KMS local (ver "Chave mestra do KMS local"). O `.okei-local/` é ignorado pelo git. Sem `--force`, o script não refaz o `compose.env` existente, mas refaz os arquivos dos serviços. O `.env.example` da raiz lista os nomes das variáveis, sem valor.
2. `scripts/dev-pki.sh` gera a AC de teste em `.okei-local/pki/` e empacota o `okei-devtools` se o jar ainda não existir.
3. `docker compose up -d --wait` sobe os serviços e espera todos ficarem saudáveis.

Sem os arquivos de `.okei-local/compose/`, o Compose falha antes de subir qualquer serviço. Quem já tinha o `compose.env` de antes dos arquivos por serviço roda `scripts/dev-credentials.sh` de novo, sem `--force`: as senhas continuam as mesmas. Sem o diretório `.okei-local/pki/` ou `okei-devtools/target/`, o Compose recusa a montagem em vez de criar um diretório vazio; sem o jar em `target/`, o serviço `okei-devtools` sai com uma mensagem que pede o `package`. Nos três casos, rode os passos acima.

Para derrubar:

```sh
docker compose down       # mantém os volumes (dados dos bancos e do S3)
docker compose down -v    # apaga também os volumes
```

## Serviços e portas

Toda porta é publicada só em `127.0.0.1`, fora das portas padrão de cada serviço, para não colidir com o que já estiver instalado na máquina.

| Serviço | Imagem | Porta no host | Uso |
|---|---|---|---|
| `postgres` | `postgres:18` | 15432 | Banco principal `okei`, administrador `okei_admin` |
| `postgres-keystore` | `postgres:18` | 15433 | Banco do keystore `okei_keystore`, administrador `okei_keystore_admin` |
| `seaweedfs` | `chrislusf/seaweedfs:4.57` | 18333 | S3 local (`http://localhost:18333`, estilo de caminho, região `us-east-1`) |
| `mailpit` | `axllent/mailpit:v1.35.0` | 11025 e 18025 | SMTP em 11025; interface e API em `http://localhost:18025` |
| `okei-devtools` | `eclipse-temurin:25.0.5.1_2-jre` | 18318 e 18319 | TSA em `http://localhost:18318/tsa`; LCR em `http://localhost:18319/crl/` |

Licenças das imagens: PostgreSQL (licença PostgreSQL), SeaweedFS (Apache-2.0), Mailpit (MIT), Temurin (GPLv2 com exceção de classpath, só no ambiente local).

O SeaweedFS roda em modo `mini`, com telemetria, interface de administração, WebDAV e broker de mensagens desligados. Só a porta do S3 é publicada.

## Credenciais

| Variável | Quem usa |
|---|---|
| `OKEI_DB_ADMIN_PASSWORD` | Administrador do banco principal; o Flyway do perfil `local` roda com ele |
| `OKEI_DB_API_PASSWORD`, `OKEI_DB_WORKER_PASSWORD`, `OKEI_DB_SEAL_PASSWORD`, `OKEI_DB_VALIDATOR_PASSWORD` | Papéis de runtime `app_api`, `app_worker`, `app_seal` e `app_validator` |
| `OKEI_KEYSTORE_DB_ADMIN_PASSWORD` | Administrador do banco do keystore; as migrações de `db/keystore` rodam com ele |
| `OKEI_KEYSTORE_DB_MIGRATOR_PASSWORD`, `OKEI_KEYSTORE_DB_APP_PASSWORD` | Papéis do keystore `ks_migrator` (dono das tabelas) e `ks_app` (runtime) |
| `OKEI_S3_ACCESS_KEY`, `OKEI_S3_SECRET_KEY` | Identidade de administrador do S3 local |

Cada serviço lê por `env_file` só as variáveis que usa, em `.okei-local/compose/<serviço>.env`:

| Arquivo | Variáveis |
|---|---|
| `postgres.env` | `OKEI_DB_ADMIN_PASSWORD` e as quatro senhas dos papéis de runtime |
| `postgres-keystore.env` | `OKEI_KEYSTORE_DB_ADMIN_PASSWORD` e as senhas de `ks_migrator` e `ks_app` |
| `seaweedfs.env` | `OKEI_S3_ACCESS_KEY`, `OKEI_S3_SECRET_KEY` |

O Mailpit e o `okei-devtools` não recebem credencial. O `LocalEnvironmentFilesTest` confere que o arquivo de cada serviço tem exatamente as variáveis citadas na definição dele e nos scripts que ele monta. O perfil `local` da aplicação continua lendo o `compose.env` inteiro. O `compose.yaml` e o `application-local.yml` não têm senha literal; o `LocalEnvironmentFilesTest` confere isso, o `.env.example` sem valor e as portas só em `127.0.0.1`.

Os bancos gravam a senha no volume na primeira subida. Depois de `scripts/dev-credentials.sh --force`, recrie os volumes com `docker compose down -v` antes de subir de novo. Sem `--force`, o script acrescenta ao `compose.env` as variáveis que faltam, como as senhas dos papéis do keystore, e mantém as que já existem; quando ele avisa que acrescentou alguma, recrie os volumes, porque o PostgreSQL só cria os papéis com o volume vazio.

## Papéis do banco principal

A migração `V1__baseline_roles.sql` cria os papéis sem senha. No ambiente local:

1. Na primeira subida, com o volume vazio, o PostgreSQL roda `scripts/compose/postgres-runtime-roles.sh`, que cria `app_api`, `app_worker`, `app_seal` e `app_validator` com as senhas de `.okei-local/compose/postgres.env`.
2. Na primeira execução da aplicação no perfil `local`, o Flyway aplica as migrações com o administrador `okei_admin`. A V1 encontra os papéis já criados, reaplica os atributos e mantém as senhas. Ela também cria o `app_migrator` e o `app_bootstrap`, sem senha.
3. A aplicação conecta como `app_api`.

## Chave mestra do KMS local

O `scripts/dev-credentials.sh` grava 32 bytes aleatórios em `.okei-local/kms/master.key`, com o diretório em 700 e o arquivo em 600. A chave que já existe nunca é refeita, nem com `--force`: outra chave mestra deixa ilegíveis as KEKs já gravadas no keystore local. Se a chave for apagada, o script gera outra e avisa que o volume do keystore precisa ser recriado (`docker compose down -v`). A chave não entra no `compose.env` nem em nenhum `compose/<serviço>.env`, porque nenhum contêiner a usa; só o processo da aplicação a lê, pelo caminho de `okei.kms.local.master-key-file` do perfil `local`. O adaptador recusa subir com o arquivo fora de `.okei-local/kms/master.key`, ausente, com tamanho diferente de 32 bytes ou com permissão para grupo ou outros (`docs/dev/keystore.md`).

## Papéis do keystore

O keystore tem migrações próprias em `db/keystore`, com histórico do Flyway separado do banco principal. A `V1__keystore.sql` cria os papéis `ks_migrator`, dono das tabelas, e `ks_app`, o runtime, sem senha. No ambiente local, o PostgreSQL do keystore roda `scripts/compose/postgres-keystore-roles.sh` na primeira subida, que cria os dois papéis com as senhas de `.okei-local/compose/postgres-keystore.env`; as migrações rodam com o administrador `okei_keystore_admin`, e a aplicação conecta como `ks_app`. O esquema e os grants estão em `docs/dev/keystore.md`.

Quem já tinha o volume do keystore de antes dos papéis recria o volume: `docker compose down -v`, ou só `docker volume rm` do volume `postgres-keystore-data` do projeto.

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
```

O `OKEI_ENVIRONMENT=local` vai no comando de execução. A subida sem `okei.environment` é recusada em qualquer perfil, e nenhum `application*.yml` do artefato define a propriedade: o perfil `local` sozinho não liga o modo local. O `scripts/dev-credentials.sh` não grava `OKEI_ENVIRONMENT` no `compose.env`, porque o perfil `local` importa esse arquivo e voltaria a ligar o modo local sozinho.

O `application-local.yml` importa `.okei-local/compose.env` como arquivo de propriedades, pelo caminho relativo à raiz do repositório ou ao diretório do módulo. Variáveis de ambiente com o mesmo nome têm precedência. O perfil:

- liga o DataSource e o Flyway (desligados no `application.yml`) e aponta para `localhost:15432`;
- define o banco do keystore em `okei.keystore.datasource.*` (`localhost:15433`, papel `ks_app`);
- aponta a chave mestra do KMS local em `okei.kms.local.master-key-file` e o diretório da WORM local em `okei.worm.local.directory`;
- soma ao Flyway o diretório `db/local`, só deste perfil, cujo `afterMigrate.sql` grava depois de cada migrate as oito rotas de `storage_location` para os buckets do SeaweedFS em `http://localhost:18333`, região `us-east-1`;
- define as chaves do S3 local e o estilo de caminho em `okei.storage.s3.*`;
- manda e-mail pelo SMTP do Mailpit em `localhost:11025`.

O perfil não define `okei.environment`, e nenhum outro perfil define. Modo local é o perfil `local` ou `test` ativo e, junto, `okei.environment` igual a `local` ou `test` (`LocalEnvironmentGuard.isLocalMode`), e é o único critério para ligar um adaptador local ou desligar uma guarda. O `LocalEnvironmentGuard` recusa a inicialização sem `okei.environment`, com uma mensagem que diz a propriedade e não traz valor, e em toda combinação parcial:

- sem `okei.environment`, em qualquer perfil: `--spring.profiles.active=local` sem `OKEI_ENVIRONMENT` e `--spring.profiles.active=worker` sem a propriedade não sobem;
- perfil `local` ou `test` com `okei.environment` diferente de `local` e `test`: `--spring.profiles.active=local --okei.environment=production` não sobe;
- `okei.environment` `local` ou `test` sem o perfil `local` nem o `test`: `--spring.profiles.active=worker --okei.environment=local` não sobe;
- bean anotado com `@LocalAdapter` fora do modo local.

Todo adaptador local leva `@Profile({"local", "test"})` e `@LocalAdapter`, e nenhum repete a regra: quem decide é a guarda. Teste que sobe a aplicação com `okei.environment=test` ativa também o perfil `test`. Todo teste que sobe a aplicação declara `okei.environment` (constantes em `TestEnvironments`, só no classpath de teste): `production` fora do modo local, `local` com o perfil `local` e `test` com o perfil `test`.

## TSA e LCR

O serviço `okei-devtools` roda o jar de `okei-devtools/target/` sobre o material de `.okei-local/pki/`, os dois montados só para leitura, com `serve --bind 0.0.0.0`. O `0.0.0.0` vale dentro do contêiner; no host, as portas saem só em `127.0.0.1`. O contêiner roda como root da imagem, que lê os arquivos 600 do material (conferido no macOS; no Linux o root também lê).

Endereços:

| Quem chama | TSA | LCR |
|---|---|---|
| Ferramenta ou aplicação no host, spikes | `http://localhost:18318/tsa` | URL gravada nos certificados, `http://localhost:18319/crl/...` no padrão |
| Contêiner na rede do Compose | `http://okei-devtools:18318/tsa` | Só com material gerado para `okei-devtools` (abaixo) |

A TSA e a LCR rodam no Compose ou no host, nunca nos dois ao mesmo tempo, porque usam as mesmas portas. Para rodar no host, sem Docker:

```sh
docker compose stop okei-devtools
java -jar okei-devtools/target/okei-devtools-*.jar serve
```

Os dois caminhos usam o mesmo material, e quem só precisa da TSA e da LCR não depende do Docker.

Nos perfis `worker` e `seal` com o perfil `local`, a `TimestampPort` fala com a TSA do Compose: o `application-local.yml` define `okei.tsa.production` e `okei.tsa.sandbox` com `http://localhost:18318/tsa` e a raiz da AC de teste (`.okei-local/pki/root.crt`) como âncora de confiança. O `http` vale só porque o ambiente é `local` e o endereço é de loopback; fora de `local` e `test`, a porta exige `https` com endereço público. O guia da porta está em `docs/dev/tsa.md`.

A porta da LCR é a gravada no material (`OKEI_DEVTOOLS_CRL_PORT`, padrão 18319), e o Compose publica `18319`. Se gerar o material com outra porta, ajuste a porta publicada e o healthcheck do serviço no `compose.yaml`.

### Aplicação em contêiner

A URL da LCR gravada nos certificados usa `localhost`, que dentro de outro contêiner aponta para ele mesmo. Para uma aplicação que rode como contêiner na rede do Compose, gere o material com o nome do serviço:

```sh
OKEI_DEVTOOLS_CRL_HOST=okei-devtools scripts/dev-pki.sh --force
docker compose up -d --wait --force-recreate okei-devtools
```

Esse material só resolve dentro da rede do Compose: ferramentas no host deixam de buscar a LCR, a menos que `okei-devtools` aponte para `127.0.0.1` no `/etc/hosts`. Para voltar ao padrão, rode `scripts/dev-pki.sh --force` sem a variável. Sem `--force`, o `dev-pki.sh` mantém o material existente e informa a URL atual quando ela é diferente da pedida.

### Depois de mudar o okei-devtools

O Compose e o `dev-pki.sh` usam o jar que estiver em `okei-devtools/target/`. O `dev-pki.sh` recusa o jar mais antigo que o `pom.xml` ou que algum arquivo de `src/main` do módulo; o Compose não confere a data. Depois de mudar o módulo, empacote antes de gerar o material e de subir o Compose:

```sh
./mvnw -pl okei-devtools package
scripts/dev-pki.sh --force
docker compose up -d --wait --force-recreate okei-devtools
```

O serviço encontra o jar por `okei-devtools-*.jar` e não fixa a versão; se houver mais de um jar em `target/`, ele sai com erro e pede o `package`.

## Testes

```sh
docker compose up -d --wait
./mvnw -B verify
./mvnw -B -pl okei-platform -am verify -Dit.test='LocalEnvironmentIT,EnvironmentStorageIT' -Dokei.local.required=true
```

O `LocalEnvironmentIT` roda no perfil `local`, no host, e confere: conexão com os dois bancos (o principal como `app_api`, depois das migrações), os oito buckets sem versionamento, gravação e leitura de um objeto num bucket temporário, um e-mail enviado por SMTP que aparece na API do Mailpit, a LCR da intermediária baixada pela URL do material, um carimbo da TSA em `http://localhost:18318/tsa` e um carimbo pedido e conferido pela `TimestampPort` nos dois ambientes, com a configuração `okei.tsa.*` do perfil `local`. Sem o Compose de pé, o teste é pulado com aviso na saída; com `-Dokei.local.required=true`, falha. O CI não sobe o Compose, e lá o teste é pulado.

O `EnvironmentStorageIT` também roda no perfil `local`, com o Compose de pé, e confere pelo `EnvironmentStorageAccess` que cada objeto vai ao bucket do ambiente do escopo nas quatro classes, que o escopo do outro ambiente não lê o objeto nem com a chave exata, que a URL pré-assinada de PUT do sandbox grava só no bucket do sandbox e é recusada com outro bucket ou outra chave, e que sem a rota do par nada é gravado. Ele tira a rota `sandbox`/`manifests` do banco do Compose e a devolve com o mesmo id; o `afterMigrate.sql` também a regrava na próxima subida. Sem o Compose, é pulado como o `LocalEnvironmentIT`; com `-Dokei.local.required=true`, falha.

Os testes com Testcontainers (`*IT` do banco) usam a mesma imagem `postgres:18` e não dependem do Compose.

O prazo de subida de todo contêiner dos testes com Testcontainers é um só, definido em `ContainerStartup` (pacote `testing` dos testes do `okei-platform`): 5 minutos por padrão, trocados pela propriedade de sistema `okei.test.container-startup-timeout` ou, sem ela, pela variável de ambiente `OKEI_TEST_CONTAINER_STARTUP_TIMEOUT`, em ISO-8601 (`PT5M`) ou em segundos (`300`). Zero, negativo ou texto que não é duração impede o teste de começar. Por exemplo:

```sh
./mvnw -B -pl okei-platform -am verify -Dit.test=StorageRoutingIT -Dokei.test.container-startup-timeout=PT10M
```

Numa medição com 18 contêineres no daemon, o SeaweedFS do `StorageRoutingIT` ficou pronto em 4 a 4,4 s, sozinho e com 8 subidas ao mesmo tempo, e o PostgreSQL em 1,3 a 3,2 s. O prazo de 5 minutos só pesa quando o Docker trava. Quando o contêiner não sobe no prazo, a falha traz um diagnóstico com o estado do contêiner, o prazo e o tempo esperado, a quantidade de contêineres em execução no daemon e as últimas 50 linhas do log do contêiner. No log, o valor de toda variável de ambiente do contêiner com `PASSWORD`, `PASSWD`, `SECRET`, `ACCESS_KEY`, `TOKEN` ou `SENHA` no nome sai como `[redacted]` onde quer que apareça, também nas formas transformadas: em maiúsculas ou minúsculas, em Base64 (padrão e URL, com e sem preenchimento), em hexadecimal, com `\` antes das aspas ou da própria barra e codificado em URL. A troca pelo valor só vale para valor com 6 caracteres ou mais; um valor mais curto apareceria em palavras comuns e embaralharia o log. O Base64 do valor dentro de um texto maior (por exemplo `usuario:senha` codificado junto) não é reconhecido. Além disso, o valor de todo par com esses termos no nome sai como `[redacted]`, conheça o diagnóstico o valor ou não: `NOME=valor`, `NOME: valor`, `NOME valor` com um ou mais espaços ou tabulação, `"NOME": "valor"` em JSON e as opções de linha de comando `--nome valor`, `--nome=valor` e `-p valor`. A troca por par erra para o lado de esconder: a palavra que vem depois de um nome com um desses termos some do diagnóstico. O próprio Testcontainers também escreve o log do contêiner que falhou, sem essa troca, na saída do teste.

## Docker disputado

Vários agentes podem usar o mesmo daemon do Docker ao mesmo tempo. Cada um segue este procedimento:

1. Antes de subir o Compose, confira se as portas fixas dele estão livres: `lsof -nP -iTCP:15432,15433,18333,11025,18025,18318,18319 -sTCP:LISTEN`. Com qualquer uma ocupada, espere e confira de novo. Nunca derrube o Compose de outro agente.
2. Suba o Compose com nome de projeto próprio, por exemplo `docker compose -p okei-<agente> up -d --wait`, e derrube o seu com `docker compose -p okei-<agente> down -v` ao terminar.
3. Prefira os testes com Testcontainers, que usam portas aleatórias e não disputam as portas do Compose.
4. Quando um contêiner não sobe no prazo, repita o teste uma vez e registre a falha e o diagnóstico. Não afrouxe asserção nem aumente o prazo para fazer o teste passar; o diagnóstico mostra se o daemon estava cheio ou se o contêiner falhou.
