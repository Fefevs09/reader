# Colaboração entre agentes

## Equipe mínima

| Papel | Responsabilidade |
| --- | --- |
| Chief of Staff | Escopo, critérios de aceite, dependências e consolidação |
| Software Architect | Investigação e decisões estruturais quando necessárias |
| Engineer | Implementação, verificações e documentação afetada |
| Reviewer / QA | Revisão independente de código, comportamento e evidências |

Segurança, banco e infraestrutura são especialidades acionadas conforme o risco, não uma exigência de oito bots em toda tarefa. As instruções particulares de cada bot ficam na sua configuração; este documento contém o acordo compartilhado.

## Ciclo

1. Chief entende o pedido, consulta o contexto e registra critérios observáveis.
2. Architect participa se houver contrato compartilhado ou decisão estrutural relevante.
3. Engineer implementa na branch/worktree atribuída e executa as verificações pertinentes.
4. Reviewer examina pedido, diff e comportamento; devolve achados concretos quando necessário.
5. Engineer corrige; Reviewer verifica os pontos afetados.
6. Chief consolida evidências e limitações e apresenta a entrega.

O ciclo deve ser proporcional. Não exija um plano extenso para correções triviais nem confunda revisão sequencial pelo próprio implementador com revisão independente.

## Repasse de tarefa

```text
Objetivo:
Repositório e branch/worktree:
Escopo e limites:
Critérios de aceite:
Decisões e dependências:
Arquivos ou módulos sob responsabilidade:
Verificações e evidências esperadas:
Estado atual e bloqueios:
```

## Paralelismo e contexto

Estabeleça contratos antes de implementar partes dependentes em paralelo. Reserve worktrees separados e evite concorrência sobre build, migrations e arquivos compartilhados. Defina um responsável pela integração e valide o estado combinado antes da entrega.

Uma thread pode representar uma feature ou correção independente. Continuação do mesmo problema pode permanecer na mesma thread. Registre decisões duradouras no repositório, não apenas no histórico do bot.

OpenBot, T3 Code e outros ambientes podem oferecer capacidades diferentes. Verifique ferramentas disponíveis, caminhos e permissões antes de delegar. Se a comunicação não existir, produza o repasse e declare que ele não foi enviado.

## Aprendizado

Quando um erro se repetir, investigue a causa. Prefira corrigir a API ou arquitetura, depois considerar análise estática, testes e ferramentas de reprodução. Atualize instruções textuais quando a decisão depender de julgamento e não puder ser expressa melhor de outra forma. Mantenha melhorias fora da tarefa como propostas, sem ampliar silenciosamente a implementação.
