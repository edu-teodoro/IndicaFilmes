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
- `TELEGRAM_BOT_TOKEN` e `TELEGRAM_CHAT_ID`: habilitam as aprovações do sync TMDB; não registre valores em arquivos versionados.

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

O catálogo é sincronizado do TMDB para o MongoDB ao iniciar e a cada seis horas. Sinopses são
atualizadas automaticamente; campos vazios também são preenchidos. Outras diferenças são enviadas
ao Telegram para aprovação, em lotes de até 10 filmes por execução.
“Usar TMDB” grava os valores propostos; “Manter banco” mantém os valores atuais. Pendências
expiram após seis horas. Sem `TELEGRAM_BOT_TOKEN` ou `TELEGRAM_CHAT_ID`, as aprovações ficam
desativadas: os preenchimentos automáticos continuam, mas as outras diferenças não são aplicadas.
O site continua funcionando normalmente.

As requisições do site exibem poster, nota e demais campos salvos no banco. Plataformas brasileiras
do TMDB são acrescentadas somente na exibição; não são persistidas e apontam para o link do país.
As consultas de plataformas da listagem são executadas em paralelo com concorrência limitada.

A base de imagens é configurável pela propriedade `tmdb.image-base-url` (padrão: base pública de
posters do TMDB em tamanho `w500`). Para testar o fluxo, use um banco de teste e remova os
registros temporários em seguida.

No Render, configure `MONGODB_URI`, `MONGODB_DATABASE`, `ADMIN_API_KEY`, as variáveis do Telegram
e, se usar, uma credencial TMDB. Mantenha `FALLBACK_LOCAL_ENABLED=false`,
`SWAGGER_ENABLED=false` e configure `CORS_ORIGINS` conforme o frontend. O health check é
`/actuator/health`; valide também `/api/v1/movies`.

### Plano gratuito do Render e keep-alive

O serviço usa o plano Free do Render. O workflow `Keep Render awake` tenta solicitar
`/api/v1/movies` a cada 10 minutos, mantendo aquecidos os beans, o pool do MongoDB e o cache
do TMDB. Configure a variável de repositório
`SITE_URL` com a URL base do serviço (sem barra final) em **Settings > Secrets and variables >
Actions > Variables**. O workflow também pode ser executado manualmente pela aba Actions.

O GitHub pode atrasar ou pular execuções agendadas; em repositórios públicos, workflows
agendados podem ser desativados após 60 dias sem atividade no repositório. Como redundância,
configure também um monitor externo gratuito para consultar `/robots.txt` a cada 5 minutos.
Mesmo com os pingers, o Render pode suspender ou reiniciar o serviço; a inicialização rápida
reduz o impacto dos reinícios, mas não garante disponibilidade contínua.

O limite gratuito é de 750 horas por mês por workspace Render. Um serviço ativo durante todo
um mês de 31 dias consome 744 horas; mantenha este como o único serviço gratuito ativo do
workspace para não exceder o limite.

Para corrigir o cadastro legado de “O Pálido Olho Azul”, conecte-se ao banco correto pelo
`mongosh` e localize o documento para confirmar seu `_id`:

```javascript
db.movies.find({ titulo: "O Pálido Olho Azul" }, { titulo: 1, anoLancamento: 1, poster: 1 }).toArray()
```

Confirme que corresponde ao filme e substitua `<ID_CONFIRMADO>` pelo `_id` encontrado:

```javascript
db.movies.updateOne(
  { _id: "<ID_CONFIRMADO>" },
  { $set: {
    titulo: "O Pálido Olho Azul",
    autor: "Scott Cooper",
    generos: ["Thriller", "Crime", "Mistério"],
    anoLancamento: 2022,
    duracao: 128,
    notaPublico: 6.8,
    poster: "https://image.tmdb.org/t/p/w500/uCV3ikPGXeHI9Jg70xHU7BVtYHO.jpg",
    sinopse: "Em West Point, um detetive investiga assassinatos com a ajuda do jovem cadete Edgar Allan Poe."
  } }
)
```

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
