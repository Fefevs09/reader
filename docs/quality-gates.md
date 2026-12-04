# Quality gates e integração

## Estado

Nenhum pipeline foi inspecionado ou configurado por esta documentação. Confirme os jobs reais, os comandos e quais verificações bloqueiam integração.

## Verificações proporcionais

| Escopo | Evidência esperada |
| --- | --- |
| Alteração de código | Compilação e testes pertinentes |
| Regra arquitetural | Verificação da restrição afetada, quando existente |
| API | Contrato e comportamento HTTP afetados |
| Persistência | Integração e migrations afetadas |
| Autorização | Casos de acesso permitido e negado |
| Configuração de execução | Inicialização e comportamento no ambiente correspondente |

Formatação, análise estática e testes estáveis devem compor o processo conforme o build adotado. Adicione scans de segurança e verificações de compatibilidade onde houver ferramenta e política definidas. Evite verificações duplicadas que aumentem custo sem cobertura útil.

## Risco e revisão

- Baixo: mudança localizada sem impacto de contrato ou dados. Faça verificação focada.
- Médio: comportamento de negócio, API ou persistência. Acrescente integração pertinente e revisão independente quando disponível.
- Alto: autenticação, autorização, perda de dados, migrations destrutivas ou produção. Faça revisão técnica aprofundada e obtenha autorização correspondente antes da operação sensível.

Classifique pelo impacto real, não apenas pela quantidade de arquivos. A aprovação necessária para executar uma operação sensível não impede preparar código, testes e um plano revisável dentro do escopo autorizado.

## Integração

Não desative gates, proteções ou testes para permitir merge. Ao integrar branches, execute as verificações afetadas no resultado combinado. Diferencie falha de código, falha preexistente e indisponibilidade de infraestrutura. Automerge e deploy só podem ser habilitados se houver autorização e condições técnicas explícitas.

## Relato de entrega

Informe mudança, critérios atendidos, comandos e resultados, limitações e referência ao diff. Use aprovado, reprovado ou não executado para as verificações. Inclua apenas decisões e riscos relevantes à alteração.
