# Contratos de API

## Estado atual

O cliente informado é Swift. Endpoints implementados:

| Método e caminho | Autenticação | Resposta |
| --- | --- | --- |
| `GET /actuator/health` | Nenhuma | `200 OK`, JSON `{"status":"UP"}` |
| `GET /actuator/health/liveness` | Nenhuma | Estado do processo, sem consulta ao banco |
| `GET /actuator/health/readiness` | Nenhuma | Estado de prontidão incluindo o banco; `503` se indisponível |
| `POST /api/notes` | Bearer; Basic no perfil `legacy` | `201 Created`, JSON `{"id":"UUID","content":"...","createdAt":"…","updatedAt":"…","version":1}`, cabeçalho `Location: /api/notes/{id}` |
| `GET /api/notes/{id}` | Bearer; Basic no perfil `legacy` | `200 OK` com o mesmo JSON da criação |
| `PUT /api/notes/{id}` | Bearer | `{content}`; `200` com a nota; conteúdo idêntico não cria versão |
| `GET /api/notes/{id}/versions?page=0&size=30` | Bearer | `200` com `{items:[{version,createdAt}],page,size,hasNext}` |
| `GET /api/notes/{id}/versions/{version}` | Bearer | `200` com `{noteId,version,content,createdAt}` |
| `POST /api/notes/{id}/versions/{version}/restore` | Bearer | Corpo vazio; `200` com a nota em nova versão |
| `DELETE /api/notes/{id}` | Bearer | `204`; move a nota para a lixeira. Não exige confirmação |
| `GET /api/trash?page=0&size=30` | Bearer | `200` com `{items,page,size,hasNext}` |
| `POST /api/trash/notes/{id}/restore` | Bearer | `200` com a nota |
| `DELETE /api/trash/notes/{id}` | Bearer; `X-Confirm-Delete: {id}` se no-stress | `204`; exclusão definitiva da nota e dos arquivos vinculados |
| `POST /api/trash/folders/{id}/restore` | Bearer | `200` com a pasta no destino |
| `DELETE /api/trash/folders/{id}` | Bearer; `X-Confirm-Delete: {id}` se no-stress | `204`; exclusão definitiva da subárvore |
| `POST /api/trash/empty-token` | Bearer | `200` com `{token,expiresIn,itemCount}` e `Cache-Control: no-store` |
| `DELETE /api/trash` | Bearer; `X-Confirm-Delete: {token}` se no-stress | `204`; exclui o retrato do token, ou tudo se no-stress estiver desligado e o cabeçalho ausente |
| `GET /api/folders?page=0&size=30&parentId=<UUID>` | Bearer | `200` com `{items,page,size,hasNext}`; lista raízes sem `parentId` ou filhos diretos com ele |
| `POST /api/folders` | Bearer | `{name,parentId?,color?,icon?}`; `201` com a pasta e `Location: /api/folders/{id}` |
| `GET /api/folders/{id}` | Bearer | `200` com a pasta |
| `PATCH /api/folders/{id}` | Bearer | Objeto não vazio com qualquer combinação de `{name,color,icon}`; omitidos preservam e `null` limpa cor/ícone |
| `PUT /api/folders/{id}/parent` | Bearer | `{parentId}`; `200` com a pasta após a movimentação |
| `PUT /api/folders/{id}/position` | Bearer | `{position}`; `200` com a pasta após reordenação dentro do nível |
| `DELETE /api/folders/{id}` | Bearer | `204`; move a pasta e toda a subárvore ativa para a lixeira |
| `POST /api/auth/login` | Nenhuma | `{email,password}`; `200` com tokens ou `401` |
| `POST /api/auth/refresh` | Nenhuma | `{refreshToken}`; rotaciona ambos os tokens ou retorna `401` |
| `POST /api/auth/register` | Nenhuma | `{email}`; `202` genérico, sem senha pré-plantada |
| `POST /api/auth/email-verification/resend` | Nenhuma | `{email}`; `202` genérico |
| `POST /api/auth/email-verification/confirm` | Nenhuma | `{token,password}`; valida email, define senha e retorna `204` |
| `POST /api/auth/password-reset/request` | Nenhuma | `{email}`; `202` genérico |
| `POST /api/auth/password-reset/confirm` | Nenhuma | `{token,newPassword}`; redefine senha, revoga sessões e retorna `204` |
| `POST /api/auth/google/challenge` | Nenhuma | `200` com `{nonce,expiresIn}`; nonce de uso único, válido por 300 segundos |
| `POST /api/auth/google` | Nenhuma | `{idToken}`; `200` com sessão ou `202` quando é necessária prova de email externo |
| `POST /api/auth/google/email-confirmation` | Nenhuma | `{token}` do email; `200` com a primeira sessão |
| `POST /api/auth/logout` | Bearer | `204`; revoga a sessão atual |
| `GET /api/me` | Bearer | `{id,email,emailVerified,displayName,noStressMode}` |
| `PATCH /api/me` | Bearer | Objeto não vazio com `displayName` e/ou `noStressMode`; retorna o perfil |
| `DELETE /api/me` | Bearer recente; `X-Confirm-Delete: {id da conta}` se no-stress e a carência acabou | `204`; exclui a conta e seus dados próprios |
| `GET /api/me/sessions` | Bearer | Lista sessões próprias sem tokens ou hashes |
| `DELETE /api/me/sessions/{id}` | Bearer | `204` para sessão própria; `404` para alheia ou ausente |

Login e refresh retornam `{tokenType:"Bearer",accessToken,expiresIn,refreshToken}` e `Cache-Control: no-store`. O access token dura até dez minutos; o refresh limita inatividade a 30 dias e a sessão a 90 dias. Reuso de refresh anterior revoga a sessão, inclusive o access token mais novo. Renovação não altera o instante de autenticação exigido para excluir a conta; a janela padrão é dez minutos. Com `noStressMode` ligado, `DELETE /api/me` sem `X-Confirm-Delete` igual ao id da conta retorna `428`, e um valor diferente retorna `412`. Durante `reader.account.delete-confirmation-grace-until`, um instante ISO-8601 no futuro, a ausência do cabeçalho ainda exclui a conta e registra `account.delete.unconfirmed` sem identificadores do usuário. Valor vazio não abre carência; valor inválido impede a inicialização. Com `noStressMode` desligado, o cabeçalho não é exigido. Um cabeçalho divergente retorna `412` mesmo na carência e com o modo desligado. A preferência é lida depois do lock da conta. Senhas são verificadas com PBKDF2, com limite de 1024 bytes UTF-8. Tentativas de login e refresh são limitadas em memória por endereço direto e identidade; `429` inclui `Retry-After`.

Cadastro e reenvio não diferenciam contas existentes e ausentes pela resposta. O primeiro registro cria conta sem senha; a senha é escolhida após a prova de email. Confirmação expira em 24 horas e recuperação em 30 minutos; confirmações são de uso único e invalidam desafios irmãos da mesma finalidade. Uma nova solicitação não invalida links anteriores. Senhas não podem ser em branco e precisam de pelo menos 8 unidades UTF-16 e no máximo 1024 bytes UTF-8, sem U+0000 ou substitutos isolados. A recuperação não cria senha para conta somente externa. Email é opt-in: sem entrega configurada, solicitações continuam retornando `202`, mas os links não são enviados.

Para Google, obtenha um nonce e inclua-o no ID token assinado enviado ao backend. O servidor valida assinatura, emissor, audiência, expiração, `sub`, `azp` quando aplicável e nonce; chaves são obtidas do JWKS oficial somente na validação. Gmail verificado e contas Workspace verificadas com `hd` podem criar sessão diretamente. Outros emails exigem confirmação por SMTP em até 24 horas. A identidade é vinculada pelo `sub`; email já usado por outra conta retorna `409` com orientação para o método original, sem mesclagem. Tokens e nonce são enviados com `Cache-Control: no-store`. Sem client ID ou quando a verificação está indisponível, a resposta é `503` genérica.

No POST envie `Content-Type: application/json` e `{"content":"..."}`. O conteúdo deve ser uma string JSON, é preservado como recebido, deve conter algum caractere diferente de espaço em branco e ter no máximo 10.000 unidades UTF-16. JSON inválido, UUID fora do formato canônico ou conteúdo ausente, não textual, em branco ou longo demais retorna `400`; mídia diferente de JSON retorna `415`. Sem credencial válida, as rotas de notas retornam `401`; UUID válido inexistente ou pertencente a outro usuário retorna `404`. O identificador é gerado pelo servidor.

Datas são strings ISO-8601 em UTC com precisão de microssegundos. `version` começa em 1 e cresce a cada edição ou restauração; números nunca são reutilizados. `PUT` aplica as mesmas validações do `POST` (`400`, `415`), é idempotente para conteúdo idêntico, e vale a última escrita. São mantidas as `reader.notes.versions.max-history` versões anteriores mais recentes (padrão 50); versões rotacionadas retornam `404`, e a rotação nunca pede confirmação. A listagem mostra só essas versões anteriores, da mais nova para a mais antiga, com paginação base zero, tamanho padrão 30 e máximo 100. `GET` de `{version}` devolve o conteúdo daquela versão; o número da versão atual devolve o conteúdo atual, com `createdAt` igual ao `updatedAt` da nota. `{version}` deve ser inteiro positivo, senão `400`. Restaurar grava o conteúdo escolhido como nova versão e não reescreve linhas do histórico. Restaurar a versão atual responde `200` sem criar versão. Edição e histórico estão disponíveis só no modo de produto. Nota na lixeira retorna `404` em todas as rotas de `/api/notes`; um segundo `DELETE` retorna `404`.

## Lixeira

`DELETE /api/notes/{id}` move a nota para a lixeira e devolve `204`. `DELETE /api/folders/{id}` move a pasta e as subpastas ativas para a lixeira e devolve `204`, sem confirmação. A listagem traz as notas e as raízes de pasta da conta, mais recentes primeiro (`deletedAt DESC`, depois `id`), com a mesma paginação das pastas. Cada item é `{type:"NOTE"|"FOLDER",id,deletedAt,purgeAt,name,content}`: `name` só em `FOLDER` e `content` só em `NOTE`. `purgeAt` é `deletedAt` mais `reader.trash.retention-days` (padrão 30). Uma pasta aparece uma vez, representando a subárvore excluída com ela.

Restaurar uma nota devolve a nota com conteúdo, datas, histórico e vínculos de arquivos. Restaurar uma pasta devolve a subárvore ao pai original, se ele estiver ativo; se a pasta era raiz ou o pai está na lixeira, o destino é a raiz (`parentId` nulo), no fim do nível. Nomes repetidos são permitidos. Restaurar uma pasta que está dentro de outra pasta na lixeira retorna `409` com detalhe próprio. A exclusão definitiva de uma pasta raiz, com a mesma confirmação de `DELETE /api/files/{id}`, remove a subárvore. Pastas enviadas à lixeira antes e em separado permanecem e passam a `parentId` nulo. A exclusão definitiva de uma nota, com a mesma confirmação, apaga a nota, o histórico e os arquivos com o mesmo `noteId`, e libera a cota deles no mesmo commit. Arquivos ligados apenas por `sourceId` são mantidos e passam a `sourceId: null`. Enquanto a nota está na lixeira, esses arquivos continuam acessíveis, contam na cota e aparecem em `GET /api/files?noteId=` (`200`), mas vincular um arquivo novo a ela retorna `404`.

`POST /api/trash/empty-token` devolve `{token,expiresIn,itemCount}` com `Cache-Control: no-store`. Só o digest SHA-256 do token fica gravado, junto com o `trash_seq` da conta naquele momento. `expiresIn` vem de `reader.trash.empty-token-seconds` (padrão 300). `itemCount` é o total de notas e de raízes de pasta na lixeira, inclusive quando é zero, com no-stress ligado ou desligado. `DELETE /api/trash` com esse token apaga somente as notas e as raízes de pasta que continuam na lixeira com `trash_seq` menor ou igual ao retrato. Itens enviados à lixeira depois, inclusive os restaurados e enviados de novo, permanecem. O mesmo token pode ser reenviado até expirar e devolve `204` sem apagar nada novo. Com no-stress ligado, a ausência do cabeçalho devolve `428` e não apaga nada; um token aleatório, alterado, vencido ou de outra conta devolve `412`, com o mesmo corpo. Com no-stress desligado, a ausência do cabeçalho esvazia toda a lixeira; um token válido aplica o retrato e um token inválido devolve `412`. A preferência é lida depois do lock da conta. O expurgo agendado (`reader.trash.purge-ms`, padrão 3600000, mínimo 1000) não pede confirmação. A primeira execução espera `reader.trash.purge-initial-delay-ms` (padrão 60000, mínimo 1000). Ele remove itens com `deleted_at` anterior à retenção, aposenta os arquivos da nota e apaga tokens vencidos.

Chaves JSON repetidas são rejeitadas com `400`; campos adicionais únicos são ignorados. Conteúdo com U+0000 ou unidades substitutas UTF-16 isoladas retorna `400`; pares válidos, como emojis, são preservados. Detalhes e componentes de saúde não são retornados. Health é o único endpoint Actuator exposto; descoberta está desativada e `/actuator`, `/actuator/info` e `/actuator/metrics` não estão disponíveis. A aplicação liga em `127.0.0.1` por padrão.

## Pastas

Pastas têm `id`, `name`, `parentId`, `color`, `icon` e `position`; opcionais sem valor são retornados como `null`. Cor aceita `#RRGGBB` e é normalizada para maiúsculas; ícone aceita identificador ASCII minúsculo iniciado por letra. Criar ou mover anexa ao fim do nível. Reordenação usa posição base zero entre irmãs; listagem usa `sort_position ASC, id ASC`, paginação base zero, tamanho padrão configurável por `READER_FOLDERS_DEFAULT_PAGE_SIZE` (padrão 30, máximo 100). `parentId` ausente lista raízes; informado lista somente filhos diretos.

Cada resposta de pasta contém `{id,name,parentId,color,icon,position}`; `parentId`, `color` e `icon` são `null` quando ausentes. A listagem retorna `{items,page,size,hasNext}` e ordena por posição, depois UUID. Para criar uma subpasta, envie o UUID da pasta pai no `POST`. Para criar na raiz, omita `parentId` ou envie `null`. Para mover para a raiz, envie `{"parentId":null}` explicitamente no `PUT`. A movimentação leva as subpastas junto, preserva os identificadores e pode ser repetida para o mesmo destino.

O nome aceita de 1 a 200 unidades UTF-16 após remover espaços em branco das extremidades, sem U+0000 ou substitutos isolados. Nomes repetidos são permitidos. Campos extras ou tipos inválidos retornam `400`. As operações exigem UUIDs canônicos e retornam `404` tanto para pasta ou pai inexistente quanto para recurso de outra conta. Mover para a própria pasta ou para uma descendente retorna `409`. `DELETE` move a pasta e todas as subpastas ativas para a lixeira e retorna `204`. Pastas na lixeira retornam `404` em todas as rotas de `/api/folders`, não aparecem em listagens e não ocupam posição. A exclusão da conta também remove toda a hierarquia da conta.

As rotas de pastas estão disponíveis no modo de produto. O contrato atual das notas é independente da hierarquia.

## Erros

Erros HTTP usam `Content-Type: application/problem+json` no formato RFC 9457, com `type: "about:blank"`, título, status e detalhes públicos fixos. O corpo não inclui exceções, consultas SQL ou conteúdo interno. `401` mantém `WWW-Authenticate`; `405` mantém `Allow`; `415` mantém `Accept` quando disponível. Respostas `406` também usam Problem Details. Falhas inesperadas retornam `500` genérico; o diagnóstico fica apenas no log do servidor.

No modo Bearer, `/api/**` é stateless e dispensa CSRF; não há autenticação por cookie. No perfil `legacy`, CSRF é dispensado apenas para `POST /api/notes`; outras escritas podem receber `403` antes do MVC. Métodos não suportados que chegam ao MVC retornam `405` com `Allow`.

## Contrato vigente

O perfil opcional `docs` expõe OpenAPI e Swagger UI autenticados; veja [desenvolvimento](development.md). A documentação gerada cobre as operações implementadas.

Para cada operação relevante, identifique método e caminho, autenticação, entradas, respostas, validações, erros e efeitos persistidos. Defina paginação, datas, identificadores, campos opcionais e limites de forma consistente com a implementação e o cliente.

## Compatibilidade com Swift

Antes de alterar um contrato público, verifique os consumidores conhecidos. Avalie remoção e renomeação de campos, mudança de tipos, novos valores de enum, tratamento de null e alterações de status. Quando o cliente não puder ser inspecionado, declare essa lacuna.

Mudanças incompatíveis precisam de uma estratégia explícita: adaptação coordenada, compatibilidade temporária ou versionamento conforme a necessidade. Não acople serialização pública às alterações internas de entidades de persistência.

## Erros e repetição

Preserve o formato Problem Details RFC 9457 já implementado. Respostas devem permitir tratamento pelo cliente sem expor dados sensíveis.

Documente idempotência e tratamento de requisições repetidas onde o comportamento exigir isso. Não introduza políticas de retry ou resolução de conflitos sem definir os efeitos esperados.

## Validação

Verifique serialização, validação de entrada, códigos HTTP, autorização e comportamento do consumidor quando disponível. Atualize especificação e testes junto da implementação. Registre limitações da verificação ponta a ponta.

## Arquivos privados

Com `reader.files.enabled=true` no modo de produto, todos os caminhos abaixo exigem Bearer. O identificador é UUID gerado pelo servidor. Metadados contêm `id, category, mediaType, size, sha256, sourceId, noteId, state`. O campo opcional `sourceId` referencia outro arquivo da conta e passa a `null` se a origem for excluída. O campo opcional `noteId` referencia uma nota de produto da mesma conta. Enquanto a nota está na lixeira, o arquivo continua acessível, conta na cota e aparece no filtro `noteId` (`200`), mas a reserva de arquivo novo com essa nota retorna `404`. Quando a nota é excluída em definitivo, os arquivos com esse `noteId` são excluídos como em `DELETE /api/files/{id}`, inclusive reservas PENDING e FINALIZING; uma conclusão em andamento retorna `404`, e o filtro passa a retornar `404`. Arquivos ligados apenas por `sourceId` são mantidos e passam a `sourceId: null`. Capa e miniatura são arquivos enviados pelo cliente.

| Método e caminho | Entrada e resultado |
| --- | --- |
| GET /api/files/quota | 200 com usedBytes (inclui reservas) e limitBytes |
| GET /api/files | 200 com array de metadados da conta, ordenado por UUID. Parâmetro opcional `noteId` filtra por nota do mesmo dono |
| POST /api/files?category=IMAGE | Corpo binário. Envie Content-Type, Content-Length e X-Content-SHA256. `sourceId` e `noteId` são parâmetros opcionais. 201 com metadados READY |
| POST /api/files/uploads | JSON com category, mediaType, size em bytes, sha256 e campos opcionais `sourceId` e `noteId`. 201 com id, url, signedHeaders e expiresAt |
| POST /api/files/{id}/complete | Corpo vazio após PUT bem-sucedido. 200 com metadados READY |
| GET /api/files/{id} | 200 com metadados |
| DELETE /api/files/{id} | Com no-stress ligado, exige `X-Confirm-Delete: {id}` (`428` ausente, `412` divergente). 204. Libera cota no commit e agenda a exclusão dos objetos |
| GET /api/files/{id}/content | 200 com bytes READY em streaming, Content-Length, Content-Type validado, Content-Disposition attachment, Cache-Control private, no-store e X-Content-Type-Options nosniff |
| POST /api/files/{id}/download-url | 200 com id, url, signedHeaders e expiresAt para GET de um arquivo READY |

O checksum é o SHA-256 dos bytes originais em 64 dígitos hexadecimais minúsculos. Faça o PUT diretamente no URL retornado, com os mesmos bytes e todos os valores de signedHeaders. HTTP define Host a partir do URL e Content-Length pelo tamanho do corpo. Content-Type precisa corresponder ao assinado. Preserve o caminho e a query assinados. O servidor compara tamanho e checksum e valida o formato antes de publicar. O PUT expira em 5 minutos por padrão. O cliente deve solicitar a conclusão antes desse prazo. Uma falha de validação ou de leitura do staging consome a reserva e exige nova iniciação.

| Categoria | MIME aceito | Limite padrão | Largura e altura máximas |
| --- | --- | --- | --- |
| IMAGE | image/png, image/jpeg | 10 MiB | 4096 px |
| PDF | application/pdf | 25 MiB | — |
| COVER | image/png, image/jpeg | 2 MiB | 2048 px |
| THUMBNAIL | image/png, image/jpeg | 512 KiB | 512 px |

Cota padrão de 512 MiB por conta. O GET assinado dura 2 minutos por padrão e retorna o tipo validado, attachment e private, no-store gravados no objeto. Um portador do URL pode usá-lo sem Bearer enquanto o objeto existir e a assinatura for válida.

Erros da API usam Problem Details. 400 indica parâmetros, tamanho real ou checksum inválidos. 401 exige autenticação. 404 cobre identificador ausente, alheio, origem alheia ou `noteId` ausente, alheio ou de nota legada. 409 indica cota insuficiente, reserva vencida, staging ausente, estado incompatível ou `noteId` informado divergente da nota já vinculada ao `sourceId`. 413 indica excesso de bytes declarados. 415 indica MIME, formato, dimensões ou conteúdo estrutural inválidos. 428 indica confirmação ausente; 412, confirmação divergente. 503 indica falha de acesso ao S3. Respostas do próprio endpoint S3 seguem o contrato desse serviço. `noStressMode` começa `true` em toda conta. Desligá-lo não exige confirmação. Com ele ligado, `DELETE /api/files/{id}` sem `X-Confirm-Delete` igual ao id retorna `428` e não altera o arquivo nem a cota; um valor diferente retorna `412`. A comparação do UUID não diferencia maiúsculas. Com o modo desligado, o cabeçalho é opcional, mas um valor divergente ainda retorna `412`.
