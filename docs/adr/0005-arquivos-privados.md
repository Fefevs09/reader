# 0005 — Arquivos privados com staging e publicação validada

Status de proposta para revisão. Data 2026-12-09.

## Contexto

Um PUT pré-assinado pode ser reutilizado, inclusive depois de a aplicação confirmar o arquivo. Uma requisição aceita antes da expiração pode terminar mais tarde. Não há transação distribuída entre JDBC e S3.

## Decisão

A linha da conta em reader_users serializa reservas, transições e liberações. A soma dos tamanhos persistidos é o consumo da conta, incluindo PENDING e FINALIZING. Cada reserva possui chaves exclusivas geradas pelo servidor. O PUT do cliente aponta para staging. A conclusão adquire um lease de cinco minutos e lê até o tamanho declarado mais um byte. O servidor verifica SHA-256, formato e dimensões e grava o mesmo buffer validado na chave final. Uma cópia posterior de staging permitiria substituir o conteúdo entre validação e cópia.

READY só é publicado sob o lock da conta e com lease válido. A chave final permanece referenciada durante essa transição. I/O de objetos ocorre fora de transações. Falha, expiração e exclusão liberam a reserva e registram chaves na outbox no mesmo commit. A exclusão da conta também faz isso quando a integração está desabilitada.

## Consequências

A exclusão física é eventual. Staging recebe margem de cinco minutos após a expiração do URL. Escritas finais interrompidas recebem margem após o lease. O worker repete exclusões e reconcilia o prefixo reservado para capturar um PUT em voo que termine depois da exclusão. Só remove chaves com formato gerenciado, antigas o suficiente e sem referência ativa nem período de proteção na consulta ao banco. Chaves nunca são reaproveitadas. O bucket e o prefixo devem ser exclusivos de um banco lógico. Instâncias que compartilham o mesmo banco devem usar o mesmo bucket. A listagem tem custo proporcional ao número de objetos do prefixo. A validação usa memória proporcional aos bytes permitidos e à imagem decodificada.

## Migração e verificação

V9 deve chegar aos bancos compartilhados **depois de V7 e V8**. Integrar essas migrations primeiro ou coordenar a numeração antes da primeira aplicação de V9. Uma V9 já aplicada pode fazer o Flyway rejeitar ou ignorar versões inferiores. Esta entrega inclui somente V9.

Os testes FileStorageIntegrationTest e PostgresFileStorageIT usam MinIO descartável com H2 e PostgreSQL e exercitam os URLs por HTTP. Os gates estão em [testes](../testing.md).
