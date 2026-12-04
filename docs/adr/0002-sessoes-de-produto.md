# 0002 — Identidade e sessões de produto

Status: aceita, implementação parcial

## Contexto

Notas precisam pertencer a usuários identificados por UUID. As notas de dono textual anteriores precisam permanecer acessíveis de forma explícita, sem associação automática a um usuário de produto.

## Decisão

O modo padrão usa Bearer opaco de 256 bits, com digest SHA-256 persistido e consulta ao banco em cada acesso. Refresh rotaciona os dois tokens; o histórico identifica reuso e revoga a sessão em transação antes da resposta. Login usa hash de senha PBKDF2 adaptativo; limites de tentativas locais antecedem a verificação. O instante da autenticação não muda no refresh. A V2 conserva o dono legado ou aponta para um usuário, com exatamente um dono.

O perfil `legacy` habilita Basic para notas legadas em uma cadeia separada. O Basic de operador para `docs` não autentica a API de produto. Não há transferência automática de notas.

## Consequências e continuação

O limitador é por processo e não cobre múltiplas instâncias. A consulta ao banco torna revogação observável em novos pedidos, ao custo de uma consulta por autenticação. A exclusão de conta recente elimina as notas de produto e os relacionamentos daquela conta; as notas legadas permanecem intactas.

Cadastro por email cria conta sem senha; confirmação define senha e reset revoga sessões transacionalmente. Desafios persistem somente como digests, com finalidade e validade. SMTP é opt-in e entrega depois do commit; falhas não revelam a existência da conta. Google usa JWKS e nonce, identifica pelo `sub` e exige prova de email externo sem mesclar contas existentes. Consulte [desenvolvimento](../development.md) e [API](../api.md).
