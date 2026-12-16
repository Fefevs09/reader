# Ambiente de desenvolvimento

## Ambiente verificado

- Java: JDK 21 (execução verificada com Amazon Corretto 21.0.13.1).
- Spring Boot: 4.2.0 estável. O Initializr oficial lista compatibilidade com Java 17–27; Java 21 é a versão LTS escolhida.
- Build: módulo Maven único; Maven Wrapper 3.3.4 oficial, que distribui Maven 3.10.2.
- Dependências de aplicação: Spring MVC, Security e JDBC. H2 em arquivo é o fallback local; PostgreSQL usa o perfil explícito `postgres`, driver JDBC 42.7.14 e módulo Flyway PostgreSQL 12.11.0 gerenciados pelo Spring Boot.
- Binding local: `127.0.0.1:8080` por padrão.

O projeto exige Java 21 para o build. O wrapper baixa Maven 3.10.2 quando não estiver em cache; a primeira compilação também precisa acessar Maven Central.

Em sistemas POSIX, antes de abrir o banco padrão, o aplicativo cria `.reader-local/data` com permissões `0700`, mesmo com `umask 022`. Se o diretório já existir, ele precisa ser um diretório real sem acesso a grupo ou outros; caso contrário, a inicialização falha sem alterar suas permissões. Com a aplicação parada, o dono pode corrigir uma instalação antiga:

```sh
chmod 700 .reader-local/data
```

Se existir um arquivo de banco antigo, o dono também pode restringi-lo com `chmod 600 .reader-local/data/reader.mv.db`; não é necessário quando o arquivo ainda não existe. O diretório privado protege seu conteúdo mesmo que o H2 crie o arquivo com permissões mais amplas. O aplicativo não corrige permissões de arquivos ou diretórios existentes.

Para `READER_DATABASE_URL` ou outra configuração explícita de `spring.datasource.url`, a preparação e a proteção do destino são responsabilidade de quem opera o serviço. Em sistemas sem POSIX, incluindo Windows, a criação e validação POSIX não são aplicadas: configure permissões equivalentes pelas ACLs do sistema antes de iniciar. O banco contém notas sem criptografia.

Para habilitar o perfil `legacy` ou a documentação `docs`, configure no ambiente do processo `READER_AUTH_USERNAME` e `READER_AUTH_PASSWORD`; ambos devem ser não vazios e não conter apenas espaços. O nome não pode conter `:` e tem limite de 255 unidades UTF-16; a senha tem limite de 72 bytes UTF-8. Sem ambos, o servidor inicia e o health funciona, mas o acesso Basic legado ou à documentação é recusado. No modo padrão, essas credenciais não concedem acesso às notas de produto. Use credenciais próprias em um gerenciador de segredos ou entrada interativa; não as inclua no histórico do shell ou em arquivos versionados.

Exemplo local em um shell interativo, com leitura sem eco da senha:

```sh
read -r 'READER_AUTH_USERNAME?Usuário local: '
read -rs 'READER_AUTH_PASSWORD?Senha local: '
export READER_AUTH_USERNAME READER_AUTH_PASSWORD
SPRING_PROFILES_ACTIVE=legacy ./mvnw spring-boot:run
```

O exemplo de `read` usa zsh e inicia o modo Basic legado. Em outro terminal, `curl -i -u "$READER_AUTH_USERNAME" -H 'Content-Type: application/json' -d '{"content":"Minha nota"}' http://127.0.0.1:8080/api/notes` pede a senha sem exibi-la. Consulte o `Location` retornado e use `curl -i -u "$READER_AUTH_USERNAME" http://127.0.0.1:8080/api/notes/UUID` para consultar; substitua `UUID` pelo identificador retornado e configure o usuário nesse terminal.

O banco padrão fica em `.reader-local/data/reader.mv.db` (ignorado pelo Git); o caminho é relativo ao diretório de execução. Para outro arquivo, defina `READER_DATABASE_URL`, por exemplo `jdbc:h2:file:/caminho/privado/reader`, sem credenciais na URL. Apenas uma instância deve acessar o arquivo. A primeira inicialização aplica `V1__create_notes.sql` pelo Flyway. A versão gerenciada Flyway 12.11.0 avisa que H2 2.5.252 é mais recente que H2 2.3.232, sua última versão verificada; a migration e a reabertura foram exercitadas localmente, mas o aviso permanece. Os profiles `postgres`, `legacy` e `docs` podem ser combinados conforme a finalidade. `server.address` e `server.port` podem ser sobrescritas para desenvolvimento local.

Flyway também aplica `V2__users_and_sessions.sql`, que prepara tabelas de identidade e vincula notas de produto a um UUID de usuário, V3, que guarda os dados pendentes de prova de email Google, e V4, que serializa a ativação e a exclusão de identidades no banco. A V2 preserva o dono textual existente e não transfere notas automaticamente. O modo padrão usa sessões Bearer e notas por UUID; o perfil explícito `legacy` acessa notas de dono textual. Cadastro, confirmação e recuperação usam desafios por email.

A V5 cria a tabela de pastas vazia, com donos vinculados a contas de produto. O Flyway a aplica no próximo início com H2 ou PostgreSQL. As rotas e exemplos de corpo estão no [contrato de pastas](api.md#pastas).

A V11 acrescenta `created_at`, `updated_at` e `version` em `notes`, e a tabela `note_versions`. Notas já existentes recebem `version` 1 e o instante da migration. A V12 acrescenta `reader_users.no_stress_mode`, verdadeiro para contas já existentes e para contas novas. A V13 marca notas na lixeira com `deleted_at` e `trash_seq`, e acrescenta `reader_users.trash_seq`. A V14 marca pastas na lixeira com `deleted_at`, `trash_root_id` e `trash_seq`, todos nulos ou todos preenchidos; pastas já existentes ficam fora da lixeira. A V15 guarda só o digest SHA-256 de um token de esvaziamento, o `trash_seq` da conta e a validade. `reader.trash.retention-days` (ambiente `READER_TRASH_RETENTION_DAYS`, padrão 30, faixa 1..3650) define `purgeAt` na listagem e o corte do expurgo. `reader.trash.purge-ms` (ambiente `READER_TRASH_PURGE_MS`, padrão 3600000, mínimo 1000) é o intervalo do expurgo. `reader.trash.purge-initial-delay-ms` (ambiente `READER_TRASH_PURGE_INITIAL_DELAY_MS`, padrão 60000, mínimo 1000) é a espera antes da primeira execução, para um processo que reinicia antes do intervalo ainda expurgar. `reader.trash.empty-token-seconds` (ambiente `READER_TRASH_EMPTY_TOKEN_SECONDS`, padrão 300, faixa 1..3600) é a validade do token. Valor fora da faixa impede a inicialização. `reader.account.delete-confirmation-grace-until` (ambiente `READER_ACCOUNT_DELETE_GRACE_UNTIL`, vazio por padrão) é um instante ISO-8601 até o qual `DELETE /api/me` ainda aceita a ausência de confirmação quando `no_stress_mode` está ligado. Vazio não abre carência. Valor inválido impede a inicialização. `reader.notes.versions.max-history` (ambiente `READER_NOTES_VERSIONS_MAX_HISTORY`, padrão 50, faixa 1..1000) limita quantas versões anteriores cada nota de produto conserva. Valor fora da faixa impede a inicialização. A rotação ocorre na edição e não pede confirmação.

Email é desativado por padrão. Para entrega real configure `READER_MAIL_ENABLED=true`, `READER_MAIL_FROM`, `READER_MAIL_BASE_URL` (HTTPS), `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT`, `SPRING_MAIL_USERNAME` e `SPRING_MAIL_PASSWORD` no ambiente privado. SMTP usa autenticação, STARTTLS obrigatório e timeouts configurados em `application.properties`. Os links apontam para `/email-verification?token=...` ou `/password-reset?token=...` sob a URL base: o cliente deve tratar esses caminhos e enviar o token ao endpoint POST correspondente; essa interface ainda não existe neste checkout. A entrega usa uma fila em memória limitada após o commit; falhas, fila cheia ou encerramento podem perder a mensagem, mas não alteram o `202` genérico e é possível solicitar outro link. Não coloque credenciais nem tokens em comandos, logs ou arquivos versionados.

Para habilitar Google, configure `READER_GOOGLE_CLIENT_ID` com a audiência OAuth autorizada. Sem esse valor, o desafio retorna `503`; não há chamada de rede na inicialização. Durante a validação, o servidor obtém e armazena em cache chaves públicas do JWKS oficial; indisponibilidade do provedor retorna `503` genérico. Email não autoritativo exige SMTP configurado e gera link `/google/email-confirmation?token=...` sob a URL base; o cliente deve enviá-lo ao endpoint POST correspondente. O app cliente e essa interface ainda não estão neste checkout. Testes usam apenas chaves e JWKS sintéticos locais.

## PostgreSQL local

O perfil `postgres` é explícito e não transfere nem converte automaticamente o arquivo H2 legado. Se ainda não houver um `.env`, copie o exemplo e preencha os valores privados antes de iniciar os serviços.

```sh
test -e .env || cp .env.example .env
```

Com o `.env` configurado, inicie os dois serviços e aguarde os health checks.

```sh
docker compose config -q
docker compose up --build --wait
curl -i http://127.0.0.1:8080/actuator/health
```

O Compose lê o `.env` para interpolar a configuração. Para executar Java no host, exporte as variáveis no shell. Mantenha senhas reais fora do Git. App e banco publicam portas apenas em loopback. Se alterar `READER_APP_PORT`, use essa porta também no comando `curl`. `POSTGRES_HOST_PORT` controla a porta do PostgreSQL no host. No container, o perfil PostgreSQL conecta a `db:5432` e o servidor escuta em `0.0.0.0` dentro da rede Compose.

O Compose monta o volume nomeado `postgres_data` em `/var/lib/postgresql`, que guarda os dados da imagem PostgreSQL 18.7. `docker compose down` para e remove containers e rede, preservando o volume; não use `down -v` para reiniciar. As variáveis `POSTGRES_DB`, `POSTGRES_USER` e `POSTGRES_PASSWORD` inicializam um volume vazio. Alterá-las depois não muda o usuário/senha já gravados no volume; mantenha a configuração original ou faça uma rotação explícita no PostgreSQL. A migration existente V1 cria a tabela `notes`; Flyway cria sua própria tabela de histórico. A aplicação não habilita inicialização SQL alternativa nem DDL de ORM.

Para executar o backend no host, use `docker compose up --wait db`. Se o serviço `app` estiver rodando na mesma porta que o backend local, use `docker compose stop app`. Exporte no shell `SPRING_PROFILES_ACTIVE=postgres`, `POSTGRES_HOST=127.0.0.1`, `POSTGRES_PORT` igual a `POSTGRES_HOST_PORT`, `POSTGRES_DB`, `READER_DATABASE_USERNAME` e `READER_DATABASE_PASSWORD`. O perfil também aceita `READER_DATABASE_URL` explícita. Leia a senha de forma interativa ou de um gerenciador de segredos. Depois execute `./mvnw spring-boot:run`.

No modo legado, o teste HTTP de criação e consulta exige o perfil `postgres,legacy` e a conta Basic configurada. Depois `docker compose down` deixa o volume nomeado disponível para conferência posterior.

## Documentação opcional e observabilidade

O perfil `docs` habilita `/v3/api-docs`, `/v3/api-docs.yaml` e `/swagger-ui/index.html`, protegidos pela conta HTTP Basic de operador, separada da autenticação Bearer das notas de produto. Para uso local com H2, configure as credenciais como acima e execute `SPRING_PROFILES_ACTIVE=docs ./mvnw spring-boot:run`; para PostgreSQL combine os perfis `postgres,docs`. O padrão mantém esses caminhos ausentes. A documentação cobre as rotas implementadas, sem validador remoto e sem persistência da autorização no navegador.

O console escreve logs JSON no formato ECS do Spring Boot. Para evitar exposição acidental de dados, a saída estruturada omite o texto livre de todas as mensagens, mensagens de erro e stack traces; mantém campos como nível, logger, evento, status e classe. Erros inesperados registram evento, status e classe. `LOGGING_STRUCTURED_FORMAT_CONSOLE` permite sobrescrever o formato externamente; outro formato deve garantir sua própria proteção dos dados. O banner do Spring está desativado.

`/actuator/health` mantém o estado agregado; `/actuator/health/liveness` verifica a vida do processo sem consultar o banco e `/actuator/health/readiness` inclui o banco. Todos são anônimos e omitem detalhes. Compose e Dockerfile verificam readiness.

Para integração PostgreSQL com Docker disponível, execute `./mvnw -B -ntp -Ppostgres-it clean verify`. No Docker Desktop, se necessário, defina `DOCKER_HOST` com o endpoint do contexto `desktop-linux` obtido por `docker context inspect desktop-linux`. Testcontainers cria e remove seus próprios recursos descartáveis. O `verify` padrão mantém testes H2, ArchUnit, Checkstyle e SpotBugs; o perfil também executa Failsafe e falha se nenhum teste de integração for encontrado.

Os tempos de sessão padrão são configuráveis por `READER_SESSION_ACCESS_SECONDS`, `READER_SESSION_IDLE_SECONDS`, `READER_SESSION_ABSOLUTE_SECONDS` e `READER_AUTH_RECENT_SECONDS`. `READER_AUTH_ATTEMPTS_PER_MINUTE` limita tentativas por processo, endereço direto e identidade; ele não coordena várias instâncias. O Compose aceita `SPRING_PROFILES_ACTIVE=postgres,legacy` para testar o modo legado explicitamente. Senhas e tokens não devem ser colocados em comandos ou no histórico.

## Comandos operacionais verificados

| Operação | Comando real |
| --- | --- |
| Preparar dependências | `./mvnw verify` resolve dependências e valida o projeto |
| Executar o backend | `./mvnw spring-boot:run` |
| Empacotar | `./mvnw package` |
| Executar testes | `./mvnw test` |
| Teste de integração HTTP | `./mvnw -Dtest=ReaderHealthIntegrationTest test` |
| Validação completa | `./mvnw verify` |
| Executar jar | `java -jar target/reader-0.0.1-SNAPSHOT.jar` |
| Encerrar execução local | `Ctrl-C` no processo do servidor |
| Validar configuração Compose | `docker compose config -q` |
| Iniciar apenas o PostgreSQL | `docker compose up --wait db` |
| Iniciar PostgreSQL e backend containerizados | `docker compose up --build --wait` |
| Parar containers e preservar o banco | `docker compose down` (sem `-v`) |

O workflow `.github/workflows/verify.yml` executa o profile `postgres-it` em push e pull request. Não crie um Makefile apenas para renomear comandos do wrapper.

## Inicialização e isolamento

Inicie com `./mvnw spring-boot:run` e aguarde a mensagem de inicialização do Spring. Se a inicialização recusar um diretório antigo, siga a orientação de permissões acima. Exercite `curl -i http://127.0.0.1:8080/actuator/health`; o contrato é `200` com `{"status":"UP"}`. No perfil PostgreSQL, a inicialização exige um servidor disponível; o Compose local oferece esse serviço.

Em trabalho paralelo, cada instância deve ter portas, banco/schema e armazenamento isolados quando necessário. Não limpe volumes compartilhados para resolver conflitos. Registre quem criou recursos temporários e como removê-los com segurança.

## Solução de problemas

Quando ocorrer falha, registre comando, ambiente, mensagem relevante e diagnóstico. Diferencie erro da alteração de falha preexistente ou indisponibilidade do ambiente. Corrija esta página quando o procedimento documentado estiver errado.

## Armazenamento local de arquivos

A API de arquivos é opt-in. Configure `reader.files.enabled=true`, `reader.files.endpoint` (URL interno), `reader.files.bucket`, `reader.files.access-key` e `reader.files.secret-key` em configuração local ou variáveis do Spring. O bucket privado deve existir previamente, sem versionamento, em serviço descartável próprio. Reserve todo o prefixo `reader/files/` para este banco. Conceda à aplicação listagem do prefixo e leitura, gravação e exclusão dos objetos. Um banco restaurado precisa de um bucket correspondente antes de habilitar o worker.

`reader.files.public-endpoint` define o URL alcançável pelo cliente para assinatura e usa o interno por padrão. Para o teste local pode ser outra porta ou hostname do mesmo serviço. `reader.files.path-style` é true por padrão e `reader.files.region` usa us-east-1. Credenciais podem ser fornecidas por READER_FILES_ACCESSKEY e READER_FILES_SECRETKEY conforme o binding de ambiente do Spring, ou via propriedades locais.

Sob `reader.files.`, configure quota-bytes, image-bytes, pdf-bytes, cover-bytes, thumbnail-bytes e image-pixels, cover-pixels, thumbnail-pixels. Os TTLs put-ttl-seconds e get-ttl-seconds admitem 1 a 3600 segundos. cleanup-ms define o intervalo do worker (60000 por padrão). Os limites padrão estão no [contrato de arquivos](api.md#arquivos-privados). O schema usa as migrations V9 e V10 (`note_id` opcional em `reader_files`, índice `(owner_id, note_id)`), que exigem integração posterior ou coordenação com V7/V8 antes da aplicação em bancos compartilhados.
