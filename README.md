# Reader

Backend inicial do Reader para o cliente Swift. A base executável usa Java 21, Spring Boot 4.2.0 e Maven Wrapper 3.3.4, que distribui Maven 3.10.2.

## Requisitos

- JDK 21 (o wrapper baixa sua própria distribuição Maven).
- Acesso ao Maven Central na primeira compilação.

## Executar localmente

O modo local padrão usa H2 em arquivo. Em POSIX, o aplicativo cria um diretório privado para o banco e recusa diretórios existentes acessíveis por outros usuários. Para executar PostgreSQL com Compose, configurar um PostgreSQL já existente ou corrigir uma instalação H2 antiga, consulte [desenvolvimento](docs/development.md).

```sh
./mvnw spring-boot:run
```

O servidor escuta apenas em `127.0.0.1:8080`. Confira a saúde com:

```sh
curl -i http://127.0.0.1:8080/actuator/health
```

O contrato é `HTTP 200` e `{"status":"UP"}`. Health é o único endpoint de gestão exposto, com probes de liveness e readiness; detalhes e componentes de saúde não são retornados. A API permite criar e consultar notas com uma conta local configurada; veja [API](docs/api.md) e [configuração](docs/development.md).

Para verificar testes e empacotar:

```sh
./mvnw verify
java -jar target/reader-0.0.1-SNAPSHOT.jar
```

O jar usa o mesmo endereço de loopback por padrão. `server.address` e `server.port` podem ser sobrescritos por propriedades Spring se necessário em um ambiente local controlado.

## Estado do produto

O modo padrão usa sessões Bearer e isola notas pelo UUID do usuário. Cadastro por email, recuperação de senha, entrada opcional com Google e gestão de sessões estão disponíveis; email e Google dependem de configuração externa. O perfil explícito `legacy` mantém o acesso Basic às notas antigas. Sincronização, anexos e compartilhamento não estão implementados.

Consulte [desenvolvimento](docs/development.md), [arquitetura](docs/architecture.md), [API](docs/api.md) e [testes](docs/testing.md) para os detalhes confirmados.
