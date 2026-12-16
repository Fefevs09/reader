# Segurança e integridade

## Estado atual

O modo padrão usa Bearer opaco e consulta a sessão no banco para cada acesso; somente hashes dos tokens são guardados. O perfil `legacy` habilita Basic para notas com dono textual, isoladas das notas de produto por UUID. A conta Basic de operador para documentação não concede acesso às notas no modo produto. A aplicação liga em `127.0.0.1` por padrão; health não mostra detalhes internos. O banco contém notas em texto simples; veja [desenvolvimento](development.md) para sua proteção. Basic e Bearer exigem TLS quando usados fora da comunicação local controlada.

Sessões são persistidas e revogáveis, sem sessão HTTP nem CORS. O modo Bearer dispensa CSRF em `/api/**`; no legado a exceção aplica-se apenas ao POST de notas. O limitador de autenticação e desafios é local ao processo e não é distribuído. Confirmação de email e reset usam desafios hashados de uso único; reset bloqueia o usuário e revoga suas sessões na mesma transação. Google valida assinatura e claims com JWKS, exige nonce e identifica contas por `sub`; email externo exige prova própria e colisões não mesclam contas. Ativação e exclusão são serializadas no banco e apagam o email e o `sub` das confirmações pendentes que ficaram obsoletas.

## Controle de acesso

Quando houver dados de usuários, valide autenticação e autorização sobre cada recurso e operação. IDs fornecidos pelo cliente não demonstram propriedade. Teste usuário autorizado, não autenticado e usuário diferente do proprietário. Para compartilhamento existente, considere o nível da permissão e sua revogação.

## Entradas, credenciais e HTTP

Valide formato, tamanho e regras de negócio das entradas. Evite respostas e logs com tokens, senhas, conteúdo privado ou detalhes internos sensíveis. Use bibliotecas estabelecidas para senhas e criptografia; não crie algoritmos próprios.

CORS, CSRF, sessões, tokens e revogação dependem do modelo real de autenticação. Não desative proteções para fazer testes passarem sem investigar o cenário. Avalie limites de requisição e consumo de recursos conforme os endpoints existentes.

## Anexos, quando implementados

Controle tamanho, tipos aceitos, nomes e destinos de armazenamento. Não confie apenas na extensão ou no tipo declarado pelo cliente. Verifique autorização em upload e download, integridade e tratamento de interrupções. Não implemente anexos apenas porque esta seção existe.

## Banco e operações sensíveis

Use constraints adequadas e revise migrations com risco de perda de dados. Desenvolvimento e testes devem usar ambientes isolados. Operações destrutivas ou em produção exigem autorização correspondente e um plano concreto compatível com o risco.

## Dependências e segredos

Use o mecanismo adotado pelo projeto para detectar credenciais e vulnerabilidades. Revise impacto e compatibilidade antes de atualizar dependências. Não adicione scanners redundantes. Documente como executar as verificações em development.md e como a CI reage em quality-gates.md.

## Arquivos privados

A aplicação autentica a conta ao emitir URLs e ao consultar metadados e conteúdo. O URL pré-assinado concede acesso ao portador. Preserve sua confidencialidade em clientes, proxies e logs do serviço S3, inclusive logs HTTP de depuração. Mantenha acesso anônimo ao bucket bloqueado. O cliente só recebe PUT para staging e GET para o conteúdo READY. Exclusões tornam o arquivo indisponível na API no commit. URLs GET emitidos podem continuar válidos até a exclusão física ou o vencimento.
