# Arquitetura

## Implementado

O backend é um único módulo Maven (`dev.reader`) em Java 21 e Spring Boot 4.2.0, com Spring MVC, Security e Actuator. Criação, leitura e edição de notas usam JDBC e Flyway. H2 em arquivo é o fallback local; o perfil explícito `postgres` usa PostgreSQL. Dockerfile e Compose oferecem execução containerizada local. Consulte [ADR 0001](adr/0001-conta-local-e-notas.md) e [ADR 0002](adr/0002-sessoes-de-produto.md). Não há sincronização, anexos ou compartilhamento.

| Informação | Estado |
| --- | --- |
| Java e Spring Boot | Java 21; Spring Boot 4.2.0 |
| Build e módulos | Módulo Maven único; Maven Wrapper 3.3.4 distribui Maven 3.10.2 |
| Package e entrada | `dev.reader.ReaderApplication` |
| Web e gestão | Spring MVC; Actuator expõe health agregado e probes liveness/readiness |
| Banco e autenticação | H2 em arquivo ou PostgreSQL via perfil explícito; Flyway; sessões Bearer por UUID no padrão e conta Basic no perfil `legacy` |
| Execução containerizada | Dockerfile Java 21 e Compose com PostgreSQL 18.7; portas publicadas em loopback |
| Erros HTTP | RFC 9457 Problem Details para erros tratados e falhas inesperadas |
| Anexos | Não implementados |

As escolhas listadas descrevem o código atual. As possibilidades de evolução abaixo são orientações, não componentes existentes.

## Orientação para evolução

Preserve uma estrutura simples e proporcional ao produto. Um monólito modular e organização por funcionalidade podem ser avaliados se resolverem problemas reais; não são decisões já adotadas. Clean Architecture, DDD, arquitetura hexagonal e Spring Modulith exigem justificativa antes de adoção.

Quando houver módulos, explicite sua responsabilidade, API pública e dependências permitidas. Separe regras de negócio de detalhes HTTP e de armazenamento na medida necessária para testar e manter o sistema. Evite ciclos e acesso direto aos detalhes internos de outro módulo.

Controllers devem traduzir requisições e respostas sem acumular regras complexas. Defina transações em torno de operações de negócio coerentes. Não faça de entidades de persistência contratos públicos por conveniência.

## Decisões e verificações

Registre em ADR mudanças relevantes, alternativas, consequências e estratégia de migração. Regras estáveis de dependência podem ser verificadas com ArchUnit ou uma ferramenta equivalente já adotada. Não adicione ferramentas antes de confirmar o problema e sua compatibilidade com o build.

## Persistência e concorrência

Use o mecanismo de migrations existente, evitando duplicidade entre Flyway e Liquibase. Garanta invariantes adequadas também com constraints no banco. Avalie índices a partir de consultas reais, consultas N+1 quando JPA estiver presente e concorrência quando operações puderem disputar o mesmo recurso.

Notas guardam `created_at`, `updated_at` e `version` (migration V11). Uma edição de nota de produto que muda o conteúdo grava o estado anterior em `note_versions`, na mesma transação e sob o lock da conta, e mantém no máximo `reader.notes.versions.max-history` versões anteriores. Conteúdo idêntico não cria versão. A leitura lista essas versões anteriores e devolve uma versão, inclusive a atual. Restaurar copia o conteúdo escolhido para uma versão nova e não reescreve o histórico; restaurar a versão atual não cria linha. Notas do perfil legado não têm edição nem histórico. `DELETE /api/notes/{id}` move a nota para a lixeira (V13). Ela deixa de aparecer nas rotas de `/api/notes`. A exclusão definitiva, com a confirmação de `no_stress_mode`, remove a nota e os arquivos vinculados por `noteId` na mesma transação ([ADR 0007](adr/0007-exclusao-de-nota-remove-arquivos.md)). A [ADR 0006](adr/0006-lixeira-retencao-e-versoes-de-notas.md) registra o desenho maior. Esvaziar a lixeira usa um token com o `trash_seq` da conta, e o expurgo agendado remove o que passou da retenção. `DELETE /api/me` confirma com o id da conta quando `no_stress_mode` está ligado, salvo até `reader.account.delete-confirmation-grace-until`. Cada conta tem `no_stress_mode` ligado por padrão (V12). Com ele ligado, excluir um arquivo, uma nota, uma pasta, a lixeira ou a conta em definitivo exige `X-Confirm-Delete`. A leitura dessa preferência ocorre com o lock da conta já obtido.

Pastas pertencem a uma conta de produto e referenciam opcionalmente uma pasta pai da mesma conta. A chave estrangeira composta garante essa relação no banco. `sort_position` ordena cada nível e o índice por proprietário, pai, posição e identificador atende a listagem paginada; cor e ícone são opcionais. As mutações da hierarquia bloqueiam a linha da conta dentro da transação para que movimentações concorrentes não possam formar um ciclo e para serializar criação, movimentação, ordenação e exclusão individual. `DELETE /api/folders/{id}` move a subárvore ativa para a lixeira (V14). Restaurar uma raiz devolve a subárvore ao pai original, se ele estiver ativo, ou à raiz da conta. A exclusão definitiva dessa raiz remove a subárvore e preserva, na raiz da lixeira, pastas que já estavam na lixeira em separado. A exclusão da própria conta remove toda a hierarquia vinculada a ela.

Não adote atualização automática e descontrolada do schema em produção. Para alterações incompatíveis, documente a sequência de implantação e a recuperação possível; uma migration nem sempre admite rollback seguro.

## Observabilidade

Logs e métricas devem ajudar a explicar falhas e verificar fluxos. Avalie health checks e correlação de requisições conforme a necessidade. Não exponha tokens, conteúdo privado de notas ou endpoints administrativos sem proteção.

O armazenamento privado opt-in mantém metadados, reservas, vínculo opcional com `notes` (`ON DELETE SET NULL`) e outbox em JDBC (migrations V9 e V10) e bytes em S3 compatível. O ciclo PENDING → FINALIZING → READY, a serialização sob lock da conta e da nota e a reconciliação de objetos estão na [ADR 0005](adr/0005-arquivos-privados.md).
