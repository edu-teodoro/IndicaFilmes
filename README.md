# Indica Filmes

Aplicação Spring Boot para recomendar e sortear filmes com filtros por gênero, duração e década.

## Requisitos

- Java 21
- Maven 3.x
- Docker Compose (opcional, para executar com MongoDB)

## Executar localmente

O perfil `local` usa o catálogo em memória e não exige MongoDB:

```powershell
mvn spring-boot:run "-Dspring-boot.run.profiles=local"
```

Abra `http://localhost:1533`.

## Executar com MongoDB Atlas

No IntelliJ, abra **Run > Edit Configurations > IndicaFilmesApplication** e configure as variáveis
em **Environment variables**. Não use o perfil `local`.

- `MONGODB_URI`: URI do Atlas, mantida fora dos arquivos versionados.
- `MONGODB_DATABASE`: nome do banco; por padrão, `indica-filmes`.
- `ADMIN_API_KEY`: segredo único e forte para este ambiente.
- `TMDB_API_KEY`: API Key v3 do TMDB, opcional.
- `TMDB_READ_ACCESS_TOKEN`: token Bearer v4 opcional; tem precedência sobre a chave v3.
- `FALLBACK_LOCAL_ENABLED`: `false`.
- `CORS_ORIGINS`: origens do frontend, se necessário.

Use uma forma de autenticação TMDB por vez. Confirme no Atlas as permissões do usuário e a lista
de endereços de rede permitidos. URIs com caracteres especiais na senha precisam de URL encoding.
Execute a configuração pelo IntelliJ ou defina as variáveis no terminal; Maven não carrega `.env`
automaticamente.

```powershell
mvn spring-boot:run
```

Por padrão, a aplicação atende em `http://localhost:1533`. O Render fornece `PORT`
automaticamente.

## Executar com Docker Compose

O Compose usa um MongoDB local e publica a aplicação em `http://localhost:8080`. Copie
`.env.example` para `.env`, preencha os valores locais e não versione o arquivo:

```powershell
Copy-Item .env.example .env
docker compose up --build
```

## TMDB e deploy

Os endpoints públicos consultam o TMDB para enriquecer nota do público e poster, incluindo
`GET /api/v1/movies`, `/random`, `/{id}` e `/titulo/{titulo}`. Quando o TMDB fornece cada dado,
ele tem prioridade sobre o valor do banco; se o campo estiver ausente ou a consulta falhar, o
valor salvo no banco é usado como fallback. O enriquecimento não altera nem persiste os dados no
MongoDB. As consultas da listagem são executadas em paralelo com concorrência limitada.

A base de imagens é configurável pela propriedade `tmdb.image-base-url` (padrão: base pública de
posters do TMDB em tamanho `w500`). Para testar o fluxo, use um banco de teste e remova os
registros temporários em seguida.

No Render, configure `MONGODB_URI`, `MONGODB_DATABASE`, `ADMIN_API_KEY` e, se usar, uma credencial
TMDB. Mantenha `FALLBACK_LOCAL_ENABLED=false`, `SWAGGER_ENABLED=false` e configure `CORS_ORIGINS`
conforme o frontend. O health check é `/actuator/health`; valide também `/api/v1/movies`.

Nunca versione `.env`, arquivos locais do IntelliJ, URI do Atlas ou chaves. Credenciais que tenham
sido compartilhadas ou commitadas devem ser revogadas/rotacionadas; apagar o valor da versão atual
não o remove do histórico.

## API e verificações

- `GET /api/v1/movies` - listar filmes com filtros
- `GET /api/v1/movies/random` - sortear filme
- `GET /api/v1/movies/{id}` - obter filme por ID
- `GET /api/v1/movies/titulo/{titulo}` - buscar por título

Execute `mvn clean verify` para compilar e testar. O relatório JaCoCo é gerado em
`target/site/jacoco/index.html`. Os workflows do GitHub Actions usam Java 21.
