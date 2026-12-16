# Estratégia de testes

## Execução atual

`ReaderHealthIntegrationTest` inicia a aplicação em porta aleatória e faz requisições HTTP reais. Verifica `200`, JSON `UP`, ausência de detalhes/componentes e que `/actuator/info` não está exposto. Execute com `./mvnw -Dtest=ReaderHealthIntegrationTest test` ou inclua no `./mvnw verify`.

`NotesIntegrationTest` inicia aplicações em portas aleatórias usando um arquivo H2 em diretório temporário. Exercita criação e consulta, validação, autenticação, isolamento entre usuários, alteração de senha, reinício e health sem credencial. Execute `./mvnw -Dtest=NotesIntegrationTest test`; `./mvnw clean verify` executa a suíte completa.

`NoteLifecycleTest` exercita, em H2, o JSON com datas e `version`, a edição, o histórico, a rotação com `reader.notes.versions.max-history=2`, a leitura e a restauração de versões, a lixeira de notas, o token de esvaziamento, o expurgo com arquivos desligados, a rejeição de limite inválido na inicialização e a ausência de edição no perfil legado. `PostgresNotesIT` repete o fluxo de produto e o legado, e acrescenta as corridas do expurgo e do esvaziamento. `SchemaMigrationTest` e `PostgresNotesIT` conferem que notas anteriores à V11 permanecem com `version` 1 e datas preenchidas.

`DefaultDatabaseDirectoryTest` comprova criação privada e recusa sem alteração de um diretório permissivo em sistemas POSIX. `LocalAccountConfigurationTest` cobre nome de usuário PostgreSQL incompatível com U+0000. `NotesIntegrationTest` verifica Problem Details nos erros `400`, `401`, `404`, `405`, `406`, `415` e `500`, além dos cabeçalhos `WWW-Authenticate`, `Allow` e `Accept` quando aplicáveis.

`DocsIntegrationTest` exercita a documentação opt-in e sua autenticação; `SafeLoggingTest` verifica ausência de mensagens e causas de exceções nos logs. `ArchitectureTest`, Checkstyle e SpotBugs participam do `verify`. Com Docker, `./mvnw -B -ntp -Ppostgres-it clean verify` acrescenta `PostgresNotesIT` via Failsafe, incluindo indisponibilidade do banco e probes. O profile falha se nenhum teste de integração executar.

`ProductFlowTest` e `PostgresNotesIT` inserem contas sintéticas verificadas no banco isolado e exercitam login, notas de dois donos, perfil, `noStressMode`, sessões, revogação, replay de refresh, concorrência e exclusão recente. `SchemaMigrationTest` e `PostgresNotesIT` conferem que contas anteriores à V12 ficam com `no_stress_mode` verdadeiro. `FileStorageIntegrationTest` e `PostgresFileStorageIT` cobrem a confirmação de `DELETE /api/files/{id}`. `EmailAuthIntegrationTest` usa entrega fake para cadastro, reenvio e reset, sem mensagens externas. `ProductRateLimitTest` exercita o limite local e `Retry-After`. `NotesIntegrationTest` mantém o fluxo Basic sob o perfil explícito `legacy`.

`GoogleAuthIntegrationTest` usa RSA e servidor JWKS locais, além de entrega fake: verifica assinatura, claims, nonce, contas autoritativas e externas, conflitos e isolamento. `GoogleDisabledTest` cobre configuração ausente. Nenhuma conta Google real é usada nos testes.

`FoldersIntegrationTest` exercita a API HTTP de pastas com H2. O mesmo fluxo roda em `PostgresNotesIT`, incluindo isolamento entre contas, validação, movimentação concorrente, lixeira da subárvore, restauração, exclusão definitiva e remoção da hierarquia ao excluir a conta. Para rodar apenas o fluxo em H2, execute `./mvnw -Dtest=FoldersIntegrationTest test`.

## Seleção por impacto

| Mudança | Verificação esperada quando aplicável |
| --- | --- |
| Regra de negócio | Testes unitários de resultados e casos de borda |
| Endpoint ou DTO | Status, validação, serialização e contrato HTTP |
| Consulta ou persistência | Integração com o mecanismo real de banco |
| Autorização | Acesso permitido e negado, incluindo outro usuário |
| Migration | Aplicação sobre schema representativo e integridade dos dados |
| Concorrência ou sincronização | Conflitos, duplicidade, ordem e recuperação conforme contrato |
| Integração externa | Sucesso, falha, timeout e política de repetição adotada |
| Documentação | Links, coerência e comandos; testes de aplicação só se afetados |

Não é necessário executar todas as categorias em toda tarefa. Uma alteração simples não precisa de uma nova suíte sem benefício real.

## Práticas

- Prefira testes determinísticos, dados isolados e asserções sobre comportamento observável.
- Use mocks para isolar dependências quando adequado; eles não comprovam integração real com banco ou rede.
- Evite carregar o contexto inteiro do Spring para testes que dispensam esse custo.
- Não use esperas arbitrárias para mascarar problemas de concorrência.
- Acrescente teste de regressão quando ele capturar o defeito corrigido de forma útil.
- Não use percentual de cobertura como prova de correção.

JUnit e ferramentas Spring podem ser suficientes para muitos cenários. Testcontainers, WireMock, jqwik e outras ferramentas só devem ser adicionadas para uma necessidade identificada, sem duplicar recursos existentes.

## Execução real

Para alterações de comportamento HTTP, execute o backend e exercite o cenário quando o ambiente permitir. Os testes H2 comprovam o contrato HTTP local e a reabertura do arquivo. Para PostgreSQL, suba o Compose, verifique health, crie nota, reinicie/recrie apenas a aplicação, consulte a nota e pare com `docker compose down` sem remover o volume. Isso não substitui teste com o cliente Swift.

## Evidências

Informe comando executado, resultado, cenários relevantes e verificações não realizadas. Classifique falhas como introduzidas, preexistentes ou ainda sem diagnóstico, sustentando a classificação com evidências. Não repita a suíte completa sem necessidade após verificações suficientes, salvo mudanças adicionais ou dúvidas não resolvidas.

## Arquivos

O gate padrão requer Docker para o teste H2 + MinIO real via Testcontainers. O gate postgres-it também inicia PostgreSQL real e repete o contrato de arquivos em PostgresFileStorageIT. Use Java 21 e os comandos `./mvnw -B -ntp clean verify` e `./mvnw -B -ntp -Ppostgres-it clean verify`. Os serviços, bancos e buckets desses testes são descartáveis. Em Docker Desktop sem socket padrão, exporte DOCKER_HOST com o endpoint Unix do contexto ativo e TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock. Os testes compartilhados cobrem envio e recuperação byte a byte (API e GET assinado) de IMAGE JPEG/PNG, PDF válido, COVER e THUMBNAIL, autorização (`401`/`404`/`409`/`403`), falha real de escrita S3 com recuperação e consistência de cota/limpeza sem afetar ativos, filtro/isolamento/conflito de `noteId`, exclusão de nota inclusive durante `FINALIZING`, exclusão de conta e corrida PostgreSQL entre reserva com `noteId` e exclusão de nota.
