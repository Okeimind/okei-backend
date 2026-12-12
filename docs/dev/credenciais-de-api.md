# Credenciais de API

A API autentica o integrador por chave de API. Este guia descreve o formato da chave, o gerador e o que o banco guarda. A tabela `api_credential`, a política de RLS e a função `resolve_credential` estão em `docs/dev/tenant-isolation.md`.

## Formato da chave

```text
ak_live_<key_id>.<segredo>    credencial de produção
ak_test_<key_id>.<segredo>    credencial de sandbox
```

| Parte | Tamanho | Alfabeto | Origem |
|---|---|---|---|
| prefixo | 8 caracteres | `ak_live_` ou `ak_test_` | o ambiente da credencial |
| `key_id` | 32 caracteres | hexadecimal minúsculo (`0-9`, `a-f`) | 16 bytes do `SecureRandom` |
| separador | 1 caractere | `.` | fixo |
| segredo | 43 caracteres | base64url sem preenchimento (`A-Z`, `a-z`, `0-9`, `-`, `_`) | 32 bytes (256 bits) do `SecureRandom` |

A chave inteira tem 84 caracteres e casa com `^ak_(live|test)_[0-9a-f]{32}\.[A-Za-z0-9_-]{43}$`. O ponto não aparece no `key_id` nem no segredo, então a chave se divide sem ambiguidade: prefixo fixo, `key_id` até o ponto, segredo depois dele.

O prefixo é sempre o do ambiente que o gerador recebe: `production` dá `ak_live_` e `sandbox` dá `ak_test_`. Qualquer outro ambiente é recusado com `IllegalArgumentException` e mensagem fixa. O prefixo só mostra o ambiente. Quem decide o ambiente da requisição é a credencial gravada no banco; a autenticação da API, que chega depois deste gerador, confere que o prefixo bate com ele.

O `key_id` é público. Ele localiza a credencial e aparece na listagem, mas não autentica. Ele vem do gerador criptográfico, sem contador, relógio nem UUIDv7: um identificador previsível em parte deixaria um atacante adivinhar os `key_id` das credenciais seguintes.

## O que o banco guarda

O banco guarda o `key_id` e o SHA-256 do segredo, na coluna `secret_sha256` (`bytea` de 32 bytes, com `CHECK`). O hash é calculado sobre os 43 caracteres do segredo em ASCII, como aparecem na chave. O segredo e a chave inteira não vão para nenhuma coluna de nenhuma tabela.

Com 256 bits de entropia no segredo, um hash lento (bcrypt, scrypt, Argon2) não acrescenta defesa: a defesa contra adivinhação é o tamanho do segredo. O SHA-256 basta, e a comparação cabe em cada requisição.

## Gerador

O módulo `iam` expõe na raiz do pacote:

| Tipo | Papel |
|---|---|
| `ApiKeys` | Interface do gerador: `generate(environment)` devolve um `GeneratedApiKey`. |
| `GeneratedApiKey` | Ambiente, `key_id`, chave inteira e hash do segredo. |
| `ApiKey` | A chave inteira. `reveal()` devolve o texto, para entregar uma única vez a quem pediu a credencial. |
| `SecretHash` | Os 32 bytes do SHA-256 do segredo. `bytes()` devolve uma cópia. |

A implementação é a `SecureApiKeyGenerator`, em `iam.internal`. Ela sorteia o `key_id` e o segredo com `SecureRandom`, apaga do array os bytes do segredo depois de codificá-los e não escreve em log, nem em caso de recusa.

O `toString()` de `ApiKey`, `SecretHash` e `GeneratedApiKey` não mostra a chave, o segredo, o hash nem o `key_id`; o de `GeneratedApiKey` mostra só o ambiente. `ApiKey` e `SecretHash` não redefinem `equals`: a comparação do segredo fica com o `SecretComparator`, o comparador único do `iam`, que compara os dois resumos com `MessageDigest.isEqual`.

Chave de teste nasce por código a cada execução, pelo gerador de produção. Nenhum fonte, recurso ou documento traz chave literal, nem de exemplo.

## Regras de build

O `ArchitectureTest` tem três regras para o módulo `iam`, cada uma com iscas em `archfixtures`:

- o `iam` tira valor aleatório só do `SecureRandom`: a regra recusa dependência de `Random`, `SplittableRandom`, `ThreadLocalRandom`, `RandomGenerator` e `RandomGeneratorFactory`, a chamada a `Math.random` e o `UuidV7Generator` do `shared`;
- o `iam` não depende da web nem do Spring Security: a regra recusa `org.springframework.web`, `org.springframework.http`, `org.springframework.boot.web`, `org.springframework.security`, `jakarta.servlet`, o Tomcat, o módulo `api` e o `okei-devtools`. O filtro HTTP da autenticação fica fora do `iam` e usa o formato, o gerador e o comparador dele;
- o segredo é comparado só pelo comparador único (regra 12): a regra recusa, no `iam`, comparação de bytes por `Arrays` (`equals`, `compare`, `compareUnsigned`, `mismatch`) e por `ByteBuffer`, inclusive no comparador; `MessageDigest.isEqual` fora do `SecretComparator`; e comparação de texto (`String.equals` e afins, `Objects.equals`) na classe que recorta o texto da chave com `Matcher.group`.

O `TenantSqlScanTest` recusa a chamada da `resolve_credential` fora do `iam`, nas fontes e nas classes, com isca.

O `iam` é um pacote do `okei-platform`, e o enforcer do `okei-platform` recusa o `okei-devtools` nos escopos `compile` e `runtime`.
