# Tarefa pontual — auditoria inicial do backend

**Status parcial.** A auditoria documental de `~/Developer/reader` foi concluída. Desde então, uma base executável (Java 21, Spring Boot 4.2.0, Maven Wrapper, Spring MVC e Actuator) foi criada e verificada. Esta auditoria ainda não foi retomada para avaliar o estado executável segundo todos os objetivos abaixo; faça isso quando a tarefa for atribuída. Ela não bloqueia outras tarefas.

## Objetivo

Identificar o estado real do backend e adaptar a documentação para que agentes consigam compreender, executar e verificar o projeto. Nesta auditoria, faça apenas investigação e apresente propostas; a implementação das melhorias será uma etapa separada.

## Instrução para o Chief

Inspecione o backend do Reader dentro de `~/Developer/reader`. Selecione especialistas apenas onde houver benefício e informe quando uma capacidade necessária estiver indisponível. Não invente resultados, módulos ou configurações.

Investigue build e versões, organização do código, persistência, migrations, contratos HTTP, autenticação, isolamento de usuários, testes, análise estática, ambiente e CI. Aprofunde os pontos conforme evidências e risco; não produza um inventário superficial de ferramentas.

## Entregas

1. Diagnóstico com referências a arquivos e distinção entre fatos, hipóteses e informações ausentes.
2. Comandos reais para preparar, executar e verificar o backend; identifique quais foram executados e seus resultados.
3. Problemas priorizados por impacto, risco, esforço aproximado e dependências.
4. Avaliação das regras existentes e das correções recorrentes que podem ser automatizadas.
5. Proposta incremental de melhorias, com critérios de aceite por etapa.
6. Divisão de responsabilidades e oportunidades reais de paralelismo, se necessárias.
7. Lista das atualizações documentais necessárias para refletir o repositório.

## Critérios de aceite

- Cada achado relevante apresenta evidência ou é explicitamente uma hipótese.
- As propostas usam a stack e os padrões reais como ponto de partida.
- Funcionalidades ausentes não são classificadas como bugs sem requisito correspondente.
- Ferramentas propostas têm finalidade clara, sem redundância gratuita.
- O roadmap começa pelas melhorias de maior benefício e não pressupõe reescrita.
- Nenhuma implementação ou operação de produção é apresentada como executada.

Após apresentar o diagnóstico, aguarde a escolha das melhorias a implementar. Essa pausa vale apenas para esta tarefa de auditoria; não cria uma exigência permanente de aprovação para alterações futuras já autorizadas.
