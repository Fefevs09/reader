# Decisões arquiteturais

Registre decisões duradouras que tenham alternativas e consequências relevantes. Não transforme cada escolha local em um ADR.

Use nomes sequenciais como `0001-titulo-da-decisao.md`. Uma proposta deve ficar identificada como proposta até ser aceita pelo responsável autorizado. Não trate sugestões deste pacote como decisões aceitas.

## Modelo

```md
# NNNN — Título

Status: proposta | aceita | substituída
Data: AAAA-MM-DD

## Contexto
Problema concreto, restrições e referências ao código ou à tarefa.

## Decisão
Escolha feita e seus limites.

## Alternativas
Opções relevantes e motivos para não escolhê-las.

## Consequências
Benefícios, custos e riscos.

## Aplicação e verificação
Como implementar, migrar e verificar a decisão.
Se aplicável, link para o teste ou regra automatizada.
```

Quando uma decisão for substituída, preserve o histórico e faça referência ao novo ADR. Não crie agora um ADR aprovando uma arquitetura que ainda não foi investigada.

[0005 — Arquivos privados com staging e publicação validada](0005-arquivos-privados.md)

[0006 — Lixeira, retenção, histórico de versões de notas e confirmação de exclusão definitiva](0006-lixeira-retencao-e-versoes-de-notas.md) (proposta)

[0007 — Exclusão definitiva de nota remove os arquivos vinculados](0007-exclusao-de-nota-remove-arquivos.md) (proposta)
