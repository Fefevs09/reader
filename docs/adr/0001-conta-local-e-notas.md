# 0001 — Conta local e persistência de notas

Status: aceita

Para o modo padrão, a decisão de identidade foi posteriormente ampliada em [0002](0002-sessoes-de-produto.md); este registro continua descrevendo o perfil legado.

Data: 2026-12-02

## Contexto

É necessária uma primeira fatia de criação e leitura em uma única instância local, sem serviço externo ou cadastro de produto.

## Decisão

Usar uma conta configurada por processo, Spring Security HTTP Basic, JDBC e migration Flyway. H2 em arquivo permanece como fallback local legado; o perfil explícito `postgres` usa PostgreSQL. Cada nota guarda o nome do principal, e consultas filtram dono e ID no banco. Health permanece anônimo. A configuração padrão escuta em loopback. Sem credenciais, o acesso a notas fica bloqueado.

## Alternativas

Um banco externo e autenticação com contas de produto introduziriam operação e contratos fora desta primeira fatia. Armazenamento apenas em memória não preservaria notas entre reinicializações.

## Consequências

Alterar a senha mantém o acesso às notas do mesmo nome; alterar o nome não transfere propriedade. Há somente uma conta ativa por instância. H2 local e PostgreSQL preservam notas sob a mesma V1; não há conversão automática entre bancos. O volume PostgreSQL deve ser mantido e suas credenciais de inicialização preservadas. Os dados não são criptografados. HTTP Basic requer transporte protegido se houver futura exposição em rede. H2 2.5.252 gera aviso de versão não verificada pelo Flyway 12.11.0 gerenciado; migration e reabertura foram exercitadas, sem comprovar compatibilidade completa.

## Aplicação e verificação

`V1__create_notes.sql` define o schema. `NotesIntegrationTest` exercita HTTP, isolamento e reinicialização com arquivo temporário. Uma futura mudança de banco ou identidade requer decisão e migração próprias.
