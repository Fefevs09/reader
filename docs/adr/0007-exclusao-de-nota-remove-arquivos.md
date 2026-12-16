# 0007 — Exclusão definitiva de nota remove os arquivos vinculados

Status: proposta
Data: 2026-12-16
Substitui: a cláusula de exclusão de nota da [0005](0005-arquivos-privados.md) (Decisão, linhas sobre `note_id` e exclusão de nota).

## Contexto

A 0005 decidiu que excluir uma nota só limpa `note_id` via `ON DELETE SET NULL`, preservando arquivo, acesso e cota. A [0006](0006-lixeira-retencao-e-versoes-de-notas.md) introduz exclusão definitiva (item da lixeira, esvaziamento e expurgo). Decisão de produto: essas exclusões apagam os arquivos vinculados por `noteId` e liberam a cota.

A cota é `SUM(byte_size)` das linhas de `reader_files`, incluindo PENDING e FINALIZING. `retire` enfileira as chaves e apaga a linha na transação do chamador. `retireAccount` é estático, exige o lock da conta e funciona sem integração S3. O bean `FileCatalog` e o worker só existem com `reader.files.enabled=true`.

## Decisão

1. **Novo `FileCatalog.retireNote(JdbcTemplate jdbc, UUID owner, UUID noteId)`**, estático como `retireAccount`: seleciona `reader_files` por `owner_id` e `note_id` e aplica `retire` a cada linha, em qualquer estado. O chamador mantém o lock da conta.
2. **Ordem sob o lock `reader_users`**, em uma transação: reconfirma a nota do dono na lixeira; `retireNote`; `DELETE FROM notes`. Os arquivos saem antes da nota; senão o `ON DELETE SET NULL` os desvincularia e eles seriam preservados.
3. **Cota:** liberada no commit dessa transação, junto com a outbox e a exclusão da nota. Sem contador, não há liberação dupla: uma repetição não encontra a linha.
4. **Nota apenas na lixeira:** os arquivos continuam acessíveis por id, listados em `GET /api/files` e no filtro `noteId` (`200`), e contados na cota. Reservar ou vincular arquivo novo a essa nota retorna `404`. Depois da exclusão definitiva, o filtro retorna `404`.
5. **Uploads em voo:** `reserve` concorrente serializa no lock da conta. PENDING concluído depois do expurgo falha com `404` e a chave de staging fica na outbox em `expiry+300 s`. FINALIZING: `ready` não acha a linha; a chave final é apagada em `lease+300 s`.
6. **Integração desabilitada:** `retireNote` só usa JDBC. As linhas saem e a cota é liberada no ato; as chaves aguardam em `file_deletions`.
7. **`ON DELETE SET NULL` em `reader_files.note_id` fica**, sem migration, como rede de segurança. Nenhum caminho do produto apaga nota com arquivo vinculado.
8. **Arquivos ligados só por `sourceId` são mantidos.** `retireNote` seleciona apenas por `note_id`. Quando a origem é retirada, o `source_id` do derivado vira `NULL` pela FK; acesso e cota do derivado não mudam.

## Alternativas

- **Preservar os arquivos (0005):** descartada por decisão de produto.
- **FK `ON DELETE RESTRICT`:** a FK da V10 não tem nome e o nome gerado difere entre H2 e PostgreSQL.
- **Exclusão S3 síncrona:** falharia com a integração desabilitada e misturaria I/O com a transação.
- **Excluir também derivados por `sourceId`:** descartada; derivados são independentes da nota.

## Consequências

- A cota é liberada no commit. Os bytes READY saem no ciclo do worker; uploads em voo saem após `lease` ou `expiry` + 300 s.
- Uploads em voo para uma nota expurgada terminam com `404`.
- Derivados por `sourceId` sobrevivem com `sourceId: null`.

## Aplicação e verificação

`TrashStore.deleteNote` chama `retireNote` antes de apagar a nota. `FileStorageIntegrationTest`, `PostgresFileStorageIT` e `NoteLifecycleAssertions` cobrem lixeira, restauração, expurgo, cota, outbox e o derivado por `sourceId`.
