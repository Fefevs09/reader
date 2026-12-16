# 0005 — Arquivos privados com staging e publicação validada

Status de proposta para revisão; a cláusula de exclusão de nota foi substituída pela [0007](0007-exclusao-de-nota-remove-arquivos.md). Data 2026-12-09.

## Contexto

Um PUT pré-assinado pode ser reutilizado, inclusive depois de a aplicação confirmar o arquivo. Uma requisição aceita antes da expiração pode terminar mais tarde. Não há transação distribuída entre JDBC e S3.

## Decisão

A linha da conta em reader_users serializa reservas, transições e liberações. A soma dos tamanhos persistidos é o consumo da conta, incluindo PENDING e FINALIZING. Cada reserva possui chaves exclusivas geradas pelo servidor. O PUT do cliente aponta para staging. A conclusão adquire um lease de cinco minutos e lê até o tamanho declarado mais um byte. O servidor verifica SHA-256, formato e dimensões e grava o mesmo buffer validado na chave final. Uma cópia posterior de staging permitiria substituir o conteúdo entre validação e cópia.

O vínculo opcional `note_id` foi adicionado incrementalmente na migration V10 (mantendo V9 intacta) com `REFERENCES notes(id) ON DELETE SET NULL` e índice `(owner_id, note_id)`. Na reserva, após bloquear a linha da conta em `reader_users`, o catálogo bloqueia a linha da nota pertencente ao dono em `notes` com `FOR UPDATE`: notas alheias, inexistentes ou legadas (`owner_user_id IS NULL`) falham com `404` idêntico; concorrência com exclusão de nota resolve em `404` ou vínculo `NULL`, sem `500` nem órfão (substituído pela 0007). Quando `sourceId` pertence a outra nota e `noteId` informado diverge, a reserva falha com `409`; fluxos sem `noteId` são preservados.

READY só é publicado sob o lock da conta e com lease válido. A chave final permanece referenciada durante essa transição. I/O de objetos ocorre fora de transações. Falha, expiração e exclusão do arquivo ou da conta liberam a reserva e registram chaves na outbox no mesmo commit. Excluir uma nota limpa apenas `note_id` para `NULL` via `ON DELETE SET NULL`, preservando o arquivo (inclusive durante `FINALIZING`), o acesso do dono e o consumo de cota, sem helper `retireNote` dedicado (substituído pela 0007). A exclusão da conta também enfileira os arquivos existentes na outbox quando a integração está desabilitada.

## Consequências

A exclusão física é eventual. Staging recebe margem de cinco minutos após a expiração do URL. Escritas finais interrompidas recebem margem após o lease. O worker repete exclusões e reconcilia o prefixo reservado para capturar um PUT em voo que termine depois da exclusão. Só remove chaves com formato gerenciado, antigas o suficiente e sem referência ativa nem período de proteção na consulta ao banco. Chaves nunca são reaproveitadas. O bucket e o prefixo devem ser exclusivos de um banco lógico. Instâncias que compartilham o mesmo banco devem usar o mesmo bucket. A listagem tem custo proporcional ao número de objetos do prefixo. A validação usa memória proporcional aos bytes permitidos e à imagem decodificada.

## Migração e verificação

V9 e V10 devem chegar aos bancos compartilhados **depois de V7 e V8**. Integrar essas migrations primeiro ou coordenar a numeração antes da primeira aplicação de V9/V10. Uma V9/V10 já aplicada pode fazer o Flyway rejeitar ou ignorar versões inferiores. Esta entrega inclui somente V9 e V10.

Os testes FileStorageIntegrationTest, PostgresFileStorageIT, NoteLifecycleAssertions e SchemaMigrationAssertions usam H2, PostgreSQL 18.7 e MinIO descartáveis. A exclusão definitiva de nota, o filtro de nota na lixeira e a corrida entre reserva e expurgo estão cobertos por esses testes. Os gates estão em [testes](../testing.md).
