# 0006 — Lixeira, retenção, histórico de versões de notas e confirmação de exclusão definitiva

Status: proposta
Data: 2026-12-16

## Contexto

Notas têm apenas `id`, dono (`owner` legado ou `owner_user_id`) e `content` (V1, V2), sem datas e sem edição ou exclusão (NotesController expõe só POST e GET). `DELETE /api/folders/{id}` remove a pasta de forma definitiva e retorna `409` quando há subpastas (FoldersController.delete). Pastas pertencem à conta; a FK composta `(owner_user_id, parent_id)` usa `ON DELETE CASCADE` (V5). Mutações da hierarquia bloqueiam `reader_users ... FOR UPDATE` dentro de `TransactionTemplate`. Arquivos referenciam notas por `reader_files.note_id ... ON DELETE SET NULL` (V10); o destino deles na exclusão definitiva está na [0007](0007-exclusao-de-nota-remove-arquivos.md). O worker de arquivos não usa lock distribuído e é idempotente (`FileCatalog.expire`). Não há `Clock` injetável nem infraestrutura de assinatura HMAC; tokens são aleatórios e persistidos como digest SHA-256 (ProductSessions, EmailChallenges).

Escopo aprovado: datas e edição/exclusão de notas; lixeira de notas e de pastas com subárvore; restauração; exclusão definitiva e esvaziamento; retenção com expurgo agendado; histórico de versões com leitura e restauração; rotação configurável; "no-stress mode", definido como confirmação explícita antes de toda exclusão definitiva, configurável por usuário. Notas continuam independentes da hierarquia de pastas.

## Decisão

### Modelo de dados e migrations

V11–V15, depois de V10, uma por fatia: migrations aplicadas não podem ser editadas (AGENTS.md), então o schema de cada fatia entregável é uma versão própria. V7/V8 continuam reservadas e ausentes de todas as branches; a ressalva da 0005 (V7/V8 antes de V9+ em bancos compartilhados) vale também aqui.

- **V11__note_timestamps_and_versions.sql** (S1)
  - `notes`: `created_at` e `updated_at` `TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP`; `version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1)`. Linhas existentes recebem o instante da migration.
  - `note_versions(note_id UUID NOT NULL REFERENCES notes(id) ON DELETE CASCADE, version INTEGER NOT NULL CHECK (version >= 1), content VARCHAR(10000) NOT NULL, created_at TIMESTAMP WITH TIME ZONE NOT NULL, PRIMARY KEY (note_id, version))`. Cada linha é um estado substituído; a versão atual fica só em `notes`.
- **V12__no_stress_preference.sql** (S3)
  - `ALTER TABLE reader_users ADD COLUMN no_stress_mode BOOLEAN NOT NULL DEFAULT TRUE`. Contas existentes e novas começam com o modo ligado.
- **V13__note_trash.sql** (S4)
  - `notes.deleted_at TIMESTAMP WITH TIME ZONE NULL`, `notes.trash_seq BIGINT NULL`, com `CHECK ((deleted_at IS NULL AND trash_seq IS NULL) OR (deleted_at IS NOT NULL AND trash_seq IS NOT NULL))`.
  - `reader_users.trash_seq BIGINT NOT NULL DEFAULT 0` (contador monotônico por conta).
  - Índices `notes_trash_idx (owner_user_id, deleted_at, id)` e `notes_purge_idx (deleted_at)`.
- **V14__folder_trash.sql** (S5)
  - `folders.deleted_at TIMESTAMP WITH TIME ZONE NULL`, `folders.trash_root_id UUID NULL`, `folders.trash_seq BIGINT NULL`, com `CHECK` de que os três são todos nulos ou todos preenchidos.
  - Índices `folders_trash_idx (owner_user_id, trash_root_id)` e `folders_purge_idx (deleted_at)`. `trash_root_id` não tem FK.
- **V15__trash_empty_tokens.sql** (S6)
  - `trash_empty_tokens(token_hash CHAR(64) PRIMARY KEY, owner_user_id UUID NOT NULL REFERENCES reader_users(id) ON DELETE CASCADE, max_trash_seq BIGINT NOT NULL, item_count INTEGER NOT NULL CHECK (item_count >= 0), expires_at TIMESTAMP WITH TIME ZONE NOT NULL)`.
  - Índice `trash_empty_tokens_expiry (expires_at)`.

Portabilidade H2/PostgreSQL: sem índice parcial; árvore com `WITH RECURSIVE (lista de colunas)`; paginação `OFFSET … FETCH`. Instantes gravados pela aplicação são truncados para microssegundos.

### Invariantes

1. Uma pasta ativa nunca tem ancestral na lixeira.
2. Uma nota ou pasta na lixeira é invisível nas rotas existentes (`404`), não entra em listagens nem em contagens de `sort_position`.
3. Toda mutação de nota, pasta, lixeira ou arquivo vinculado bloqueia primeiro `reader_users ... FOR UPDATE` e só então toca `notes`, `folders`, `reader_files` ou `trash_empty_tokens`. É a mesma ordem de `FileCatalog.reserve`.
4. Nenhuma nota é apagada fisicamente enquanto houver `reader_files` vinculado por `note_id`: os arquivos saem antes, na mesma transação (0007).
5. Cada ida para a lixeira recebe `trash_seq` maior que todos os anteriores da conta, porque o incremento ocorre sob o lock da conta.

### Notas

- **Criar:** grava `created_at = updated_at = agora` e `version = 1`.
- **Editar** (`PUT /api/notes/{id}`), sob o lock da conta:
  - conteúdo idêntico: `200` sem nova versão;
  - caso contrário: insere o estado atual em `note_versions`, grava o novo conteúdo com `version + 1` e aplica a rotação. Vale a última escrita.
- **Restaurar versão:** igual a uma edição cujo conteúdo é o da versão escolhida.
- **Rotação** (só por contagem): `DELETE FROM note_versions WHERE note_id=? AND version <= novaVersao - 1 - maxHistory` na mesma transação. Nunca exige confirmação.
- **Excluir** (`DELETE /api/notes/{id}`), sob o lock da conta:
  1. `UPDATE reader_users SET trash_seq = trash_seq + 1`;
  2. grava `deleted_at = agora` e `trash_seq` = novo valor.
  Arquivos vinculados não mudam. Não exige confirmação, porque é reversível.
- **Perfil legado:** as rotas novas são só do modo produto (`@Profile("!legacy")`).

### Pastas na lixeira

- **Mandar para a lixeira** (`DELETE /api/folders/{id}`), sob o lock da conta, em pasta ativa X:
  1. incrementa `reader_users.trash_seq`;
  2. coleta a subárvore ativa de X por CTE recursiva;
  3. grava `deleted_at`, `trash_root_id = X` e o novo `trash_seq` em toda ela;
  4. compacta as posições das irmãs.
  - Descendentes já na lixeira mantêm o próprio lote. A resposta é sempre `204` (o `409` por subpastas deixa de existir) e não exige confirmação.
- **Restaurar** um item raiz:
  - destino: o pai original se for `NULL` ou estiver ativo; senão, a raiz;
  - posição: fim do nível;
  - limpa `deleted_at`, `trash_root_id` e `trash_seq` do lote;
  - não há conflito de nome.
  - Pasta na lixeira que não é raiz retorna `409` com handler próprio.
- **Exclusão definitiva** de um item raiz X:
  1. move para a raiz os outros itens raiz cujo pai está no lote;
  2. `DELETE FROM folders WHERE owner_user_id=? AND id=X` (cascata pela FK). Pastas não têm notas nem arquivos.

### Exclusão definitiva, esvaziamento e arquivos

O helper package-private `TrashStore` concentra a exclusão definitiva. É chamado com o lock da conta já obtido e reconfirma o predicado.

- **Nota:**
  1. `FileCatalog.retireNote(jdbc, owner, id)` (0007);
  2. `DELETE FROM notes WHERE owner_user_id=? AND id=? AND deleted_at IS NOT NULL` (`note_versions` em cascata).
- **Vínculos com nota na lixeira:**
  - `FileCatalog.reserve` (linha 70) passa a exigir `deleted_at IS NULL` na nota: vincular arquivo novo a nota na lixeira retorna `404`;
  - `FileCatalog.list` (linha 62) **não muda**: o filtro `noteId` de nota na lixeira retorna `200`.
- **Esvaziar** (`DELETE /api/trash`), sob um único lock da conta:
  - com token válido: exclui as notas na lixeira com `trash_seq <= max_trash_seq` e os itens raiz de pasta com `trash_seq <= max_trash_seq`;
  - sem token (só com o modo desligado): exclui tudo o que está na lixeira.

### Token de esvaziamento (duas etapas)

- **Emissão:** `POST /api/trash/empty-token`, Bearer, corpo vazio. Sob o lock da conta:
  1. gera 32 bytes de `SecureRandom` em base64url, como os tokens de sessão (ProductSessions.java:117);
  2. grava em `trash_empty_tokens` somente o digest SHA-256 (padrão de ProductSessions.java:121), o dono, `max_trash_seq = reader_users.trash_seq`, `item_count` (notas na lixeira + itens raiz de pasta) e `expires_at = agora + reader.trash.empty-token-seconds`;
  3. responde `200` com `{token, expiresIn, itemCount}` e `Cache-Control: no-store`, como o nonce Google (docs/api.md:28; EmailAuthController.java:72).
  - A emissão funciona com o modo ligado ou desligado e com a lixeira vazia (`itemCount = 0`).
- **O que o token amarra:** dono e o valor de `trash_seq` da conta no momento da emissão.
  - Item enviado para a lixeira depois da emissão recebe `trash_seq` maior e é **mantido**.
  - Item restaurado entre emissão e uso não está mais na lixeira e é **ignorado**.
  - Item restaurado e enviado de novo para a lixeira recebe novo `trash_seq`, maior, e é **mantido**.
  - Item expurgado pela retenção nesse meio-tempo já não existe.
  - O contador não depende de relógio, então não sofre com diferença de relógio entre instâncias nem com o `CURRENT_TIMESTAMP` de início de transação.
- **Validade:** `reader.trash.empty-token-seconds`, padrão 300, faixa 1..3600 (como os TTLs de arquivos, FileStorage.java:57-60).
- **Repetição:** o token é idempotente até expirar, não de uso único. Reenviar o mesmo token retorna `204` e não exclui nada novo, porque o limite `trash_seq` é fixo. Assim, a retentativa depois de uma resposta perdida não falha. `TrashPurge` apaga tokens vencidos a cada execução.
- **Validação** em `DELETE /api/trash`, sob o lock da conta: busca por `(token_hash, owner_user_id)` com `expires_at > agora`. Ausente, adulterado ou malformado, de outra conta ou vencido: `412`, com o mesmo corpo. Token de outra conta é indistinguível de desconhecido, então não há oráculo.

### Retenção e expurgo

Validadas na inicialização (valor inválido lança `IllegalArgumentException`, como ProductAccountController.java:37):

| Propriedade | Padrão | Faixa |
| --- | --- | --- |
| `reader.trash.retention-days` | 30 | 1..3650 |
| `reader.trash.purge-ms` | 3600000 | >= 1000 |
| `reader.trash.empty-token-seconds` | 300 | 1..3600 |
| `reader.notes.versions.max-history` | 50 | 1..1000 |
| `reader.account.delete-confirmation-grace-until` | vazio (sem carência) | instante ISO-8601 (`Instant.parse`) ou vazio |

`TrashPurge` (`@Component @Profile("!legacy")`, com `@EnableScheduling` próprio) roda `@Scheduled(... "${reader.trash.purge-ms:3600000}")` com qualquer valor de `reader.files.enabled`:
1. `corte = agora - retention-days`.
2. Seleciona sem lock até 500 candidatos.
3. Para cada candidato: lock da conta, reconfirmação do predicado e `TrashStore`.
4. Por fim, `DELETE FROM trash_empty_tokens WHERE expires_at <= agora`.
Execuções concorrentes serializam no lock da conta; uma repetição não encontra nada. O expurgo nunca exige confirmação.

### Confirmação de exclusão definitiva ("no-stress mode")

**Preferência por usuário.** `reader_users.no_stress_mode`, padrão `TRUE` (V12), exposta como `noStressMode` em `GET /api/me` e alterável por `PATCH /api/me`.
- O padrão ligado protege por padrão. A única rota publicada afetada (`DELETE /api/me`) tem carência; as rotas da lixeira são novas; `DELETE /api/files/{id}` não está em main.
- Desligar não exige confirmação: a preferência é reversível e não destrói dados, e a exclusão de conta continua exigindo autenticação recente (ProductAccountController.java:91,97).

**Mecanismo.** Cabeçalho `X-Confirm-Delete`, com o identificador do alvo (comparação de UUID sem diferenciar maiúsculas, NoteRequestValidation.java:24) ou o token de esvaziamento. O cabeçalho é stateless, idêntico em retentativas, segue a convenção de cabeçalho próprio (`X-Content-SHA256`, docs/api.md:94) e não abre via de CSRF (Bearer sem cookie, ProductSecurityConfiguration.java:30).

**Erros**, ambos com `type: "about:blank"` e detalhe fixo, via novos `case` em ProblemResponses (hoje 412 e 428 caem no padrão, ProblemResponses.java:42,58):
- `428 Precondition Required`, `detail: "Confirm the permanent deletion with the X-Confirm-Delete header."`: o modo está ligado e o cabeçalho está ausente.
- `412 Precondition Failed`, `detail: "The deletion confirmation does not match or has expired."`: o cabeçalho está presente mas não corresponde ao alvo, ou o token é inválido, vencido ou de outra conta.
- A distinção segue a semântica HTTP: 428 pede uma condição que faltou, 412 diz que a condição enviada é falsa. Também dá ao cliente duas ações claras: mostrar a confirmação (428) ou renovar o token ou corrigir o alvo (412).
- Um cabeçalho presente é sempre validado, mesmo com o modo desligado: o cliente pediu uma exclusão protegida.

**Ordem:** `401`, depois `400` (UUID). Para exclusões que miram um id (expurgo de nota, de pasta ou de arquivo): obtém o lock da conta, lê `no_stress_mode` e então devolve `428` ou `412`. Para o token, a leitura de `no_stress_mode` e as respostas `428` e `412` acontecem depois que o lock da conta está obtido. Em `/api/me`, o `401` de recência vem por último.

**Comportamento por rota:**

| Rota | Modo ligado | Modo desligado |
| --- | --- | --- |
| `DELETE /api/trash/notes/{id}` | exige `X-Confirm-Delete: {id}`; ausente `428`, divergente `412` | dispensa; se presente e divergente, `412` |
| `DELETE /api/trash/folders/{id}` | igual | igual |
| `DELETE /api/trash` | exige `X-Confirm-Delete: {token}`; ausente `428`; inválido, vencido ou de outra conta `412`; exclui só o retrato do token | sem cabeçalho exclui tudo o que está na lixeira; com token aplica o retrato (inválido `412`) |
| `DELETE /api/files/{id}` | exige `{id}` | dispensa; presente e divergente `412` |
| `DELETE /api/me` | exige `{id da conta}` depois do fim da carência; durante a carência, ausente é aceito (`204`); divergente `412` sempre | dispensa; presente e divergente `412` |
| Expurgo agendado | nunca | nunca |
| Rotação de versões | nunca | nunca |
| `DELETE /api/notes/{id}`, `DELETE /api/folders/{id}` (lixeira) | nunca | nunca |

**Carência de `DELETE /api/me`.**
- `reader.account.delete-confirmation-grace-until` aceita um instante ISO-8601 ou vazio (sem carência). Valor inválido falha a inicialização. Em application.properties fica `reader.account.delete-confirmation-grace-until=${READER_ACCOUNT_DELETE_GRACE_UNTIL:}`, no padrão da linha 2.
- Instante em vez de booleano: a carência termina sozinha, sem novo deploy, e não pode ser esquecida ligada. Também é possível encerrá-la antes, esvaziando a propriedade e reiniciando.
- Avaliada por request com `Instant.now()`, como o restante do código, que não tem `Clock`. Os testes usam instantes no passado e no futuro.
- Só se aplica a usuários com o modo ligado e só dispensa o cabeçalho ausente.
- Aviso ao cliente: sem cabeçalho de resposta. `Warning` está obsoleto, e `Deprecation`/`Sunset` descrevem a descontinuação de um recurso, não de uma forma de chamada. O único consumidor (Swift) precisa mudar o código de qualquer jeito, com adaptação coordenada (docs/api.md:74). Em vez disso, cada exclusão aceita sem cabeçalho durante a carência registra o evento estruturado `account.delete.unconfirmed`, sem identificadores (logging ECS, application.properties:8-9). Isso deixa o operador ver se ainda há chamadas antigas antes do fim da carência.

**Operações avaliadas e não confirmáveis:** lixeira de nota e pasta (reversível), edição e restauração de versão (histórico), rotação (política de uma edição; exigir confirmação bloquearia a 51ª edição), expurgo (sem ator; a retenção documentada e `purgeAt` são o consentimento), revogação de sessões e logout (não apagam dados), `PATCH` de pasta com `null` (metadado), `expire`/`abort` de uploads (manutenção do sistema).

## Alternativas

- **Retrato por conjunto exato de ids** (tabela de itens por token): mesma semântica, mas a cópia é proporcional ao tamanho da lixeira e exige uma segunda tabela. O contador `trash_seq` tem tamanho constante.
- **Corte por instante (`max(deleted_at)`):** não exige contador, mas depende do relógio. Instâncias com relógios diferentes e o `CURRENT_TIMESTAMP` de início de transação podem pôr um item novo abaixo do corte.
- **Token stateless assinado (HMAC):** dispensa tabela, mas o repositório não tem infraestrutura de segredo. Exigiria uma propriedade secreta compartilhada entre instâncias, com rotação. A tabela dá validade e detecção de adulteração por simples busca de digest, como `auth_sessions`.
- **Reusar `auth_challenges`:** exigiria alterar o `CHECK` de `purpose` (V2:43) e não tem coluna para o retrato; também misturaria autenticação com lixeira.
- **Token de uso único:** uma resposta perdida faria a retentativa falhar com `412`; a repetição idempotente evita isso sem custo.
- **Preferência em tabela própria ou em `/api/me/preferences`:** mais estrutura para um único booleano; o perfil já lê e grava `reader_users`.
- **Carência por booleano:** exige um deploy para terminar e pode ser esquecida ligada.
- **Manter `409` de pasta, controle otimista, rotação no expurgo:** descartados como na revisão anterior.

## Consequências

- Exclusão definitiva de nota libera a cota dos arquivos no commit (0007).
- `GET /api/me` ganha `noStressMode` (aditivo). `PATCH /api/me` passa a aceitar `noStressMode`; pedidos antes válidos continuam válidos.
- Usuários com o modo ligado (todos, por padrão) passam a precisar de confirmação. `DELETE /api/me` sem cabeçalho continua funcionando até o fim da carência e depois retorna `428`.
- Esvaziar a lixeira com o modo ligado exige duas chamadas.
- `trash_empty_tokens` guarda só digests e é limpa pelo expurgo.

## Aplicação e verificação

Verificação em H2 (FoldersIntegrationTest, SchemaMigrationTest, novo teste H2 de ciclo de vida de notas, FileStorageIntegrationTest) e em PostgreSQL (PostgresNotesIT, PostgresFileStorageIT). Atualizar docs/api.md, docs/feature-map.md, docs/development.md (novas propriedades), docs/testing.md, docs/architecture.md e o índice em docs/adr/README.md.

A fatia S1 entrega V11, `POST`/`GET` com datas e `version`, `PUT` com histórico e rotação. As fatias seguintes permanecem proposta.
