# Indica Filmes

Aplicação Spring Boot para recomendar e sortear filmes com filtros por gênero, duração e década.

## Requisitos

- Java 21
- Maven 3.x
- Docker Compose (opcional, para executar com MongoDB)

## Executar localmente sem MongoDB

O perfil `local` usa o catálogo em memória. A configuração necessária está versionada em
`src/main/resources/application.yml`; `application-local.yml` é opcional para preferências locais
e não deve conter configurações necessárias para o funcionamento do projeto.

```powershell
mvn spring-boot:run "-Dspring-boot.run.profiles=local"
```

Por padrão, a aplicação fica disponível em `http://localhost:1533`. A variável `SERVER_PORT` pode
sobrescrever essa porta.

## Executar com MongoDB

Sem o perfil `local`, a aplicação usa MongoDB. Configure as variáveis no ambiente antes de iniciar
(um arquivo `.env` não é carregado automaticamente pelo Maven):

```powershell
$env:MONGODB_URI = [redacted]
$env:ADMIN_API_KEY = [redacted]
# Opcional: defina uma chave real se for usar a integração com TMDB.
# $env:TMDB_API_KEY = "sua-chave-tmdb"
$env:CORS_ORIGINS = "http://localhost:3000"
mvn spring-boot:run
```

`MONGODB_URI` é necessário para conectar ao banco. `ADMIN_API_KEY` protege os endpoints
administrativos; `TMDB_API_KEY` e `CORS_ORIGINS` são opcionais. A porta padrão continua sendo
1533, salvo configuração de `SERVER_PORT`.

## Executar com Docker Compose

O Compose inicia a aplicação e o MongoDB; publica a aplicação em `http://localhost:8080`.
Crie um `.env` local com `ADMIN_API_KEY` e, opcionalmente, `TMDB_API_KEY`, sem versionar esses
valores:

```powershell
docker compose up --build
```

## API e verificações

- `GET /api/v1/movies` - listar filmes com filtros
- `GET /api/v1/movies/random` - sortear filme
- `GET /api/v1/movies/{id}` - obter filme por ID
- `GET /api/v1/movies/titulo/{titulo}` - buscar por título

Execute `mvn clean verify` para compilar e testar. O relatório JaCoCo é gerado em
`target/site/jacoco/index.html`. Os workflows do GitHub Actions usam Java 21; a análise SonarCloud
é opcional e depende de `SONAR_TOKEN`, `SONAR_PROJECT_KEY` e `SONAR_ORGANIZATION`.

Mais detalhes de variáveis, Docker e deploy estão em [docs/DEPLOY.md](docs/DEPLOY.md).
