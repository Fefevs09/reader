# Mapa de funcionalidades

## Uso

Este mapa conecta a linguagem do usuário ao código e às verificações. Funcionalidades candidatas ausentes não constituem backlog autorizado.

| Funcionalidade candidata | Estado | Módulo/arquivos | Contrato | Como verificar |
| --- | --- | --- | --- | --- |
| Saúde do serviço | Implementado e verificado | `src/main/resources/application.properties`, `src/test/java/dev/reader/ReaderHealthIntegrationTest.java` | `GET /actuator/health` | `./mvnw -Dtest=ReaderHealthIntegrationTest test` |
| Notas | Parcial: criar, consultar, editar, versões, lixeira, esvaziamento e expurgo | `src/main/java/dev/reader/NotesController.java`, `src/main/java/dev/reader/NoteEditController.java`, `src/main/java/dev/reader/NoteVersionsController.java`, `src/main/java/dev/reader/NoteTrashController.java`, `src/main/java/dev/reader/TrashPurge.java`, migrations V11, V13 e V15 | `POST/GET/PUT/DELETE /api/notes`, versões, `/api/trash` e `/api/trash/empty-token` | `./mvnw -Dtest=NoteLifecycleTest,NotesIntegrationTest test` |
| Conta local | Parcial: uma conta configurada, sem cadastro | `src/main/java/dev/reader/LocalSecurityConfiguration.java` | HTTP Basic | `./mvnw -Dtest=NotesIntegrationTest test` |
| Pastas e subpastas | Implementado e verificado | `src/main/java/dev/reader/FoldersController.java`, `src/main/java/dev/reader/FolderTrashController.java`, migrations V5 e V14 | `GET/POST /api/folders`, `GET/PATCH/DELETE /api/folders/{id}`, `PUT /api/folders/{id}/parent`, `POST /api/trash/folders/{id}/restore`, `DELETE /api/trash/folders/{id}` | `./mvnw -Dtest=FoldersIntegrationTest test` |
| Sincronização | Ausente | — | — | Sem sincronização implementada |
| Arquivos privados | Implementado, opt-in | FileStorage, FileCatalog, FilesController, V9, V10, V12 | [API](api.md#arquivos-privados) | FileStorageIntegrationTest e PostgresFileStorageIT |
| Anexos | Ausente | — | — | Sem endpoint implementado |
| Compartilhamento | Ausente | — | — | Sem endpoint implementado |

## Manutenção

Para funcionalidades confirmadas, registre os fluxos principais, invariantes, dependências e testes correspondentes. Use estados claros: implementado e verificado, implementado sem verificação, parcial, planejado com referência à tarefa ou ausente.

Remova candidatos irrelevantes após a auditoria. Não marque um comportamento como verificado apenas porque existe uma classe ou endpoint. Atualize somente as entradas afetadas pela tarefa e use links relativos para arquivos reais.
