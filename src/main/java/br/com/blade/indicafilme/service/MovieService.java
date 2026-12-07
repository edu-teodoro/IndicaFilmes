package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.dto.MovieSearchCriteria;
import br.com.blade.indicafilme.exception.BadRequestException;
import br.com.blade.indicafilme.exception.NotFoundException;
import br.com.blade.indicafilme.model.Movie;
import br.com.blade.indicafilme.model.Platform;
import br.com.blade.indicafilme.model.StatusFilme;
import br.com.blade.indicafilme.repository.MovieRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class MovieService {

    private static final Logger log = LoggerFactory.getLogger(MovieService.class);
    private static final String SYNC_COLLECTION = "tmdb_sync";
    private static final String PENDENTE = "PENDENTE";
    private static final int MAX_MENSAGENS_POR_EXECUCAO = 10;
    private static final int MAX_TEXTO_MENSAGEM = 3800;
    private static final long EXPIRACAO_HORAS = 6;
    private static final long INTERVALO_POLL_MS = 10_000;
    private static final List<String> GENEROS_SITE = List.of(
            "Ação", "Aventura", "Animação", "Comédia", "Drama", "Fantasia",
            "Ficção Científica", "Romance", "Suspense", "Terror", "Thriller");
    private static final Map<String, String> GENEROS_CANONICOS = criarGenerosCanonicos();

    private final MovieRepository movieRepository;
    private final TmdbService tmdbService;
    private final Executor tmdbEnrichmentExecutor;
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean syncRunning = new AtomicBoolean();

    private MongoTemplate mongoTemplate;
    private Executor tmdbSyncExecutor;
    private RestTemplate restTemplate;
    private String telegramBotToken = "";
    private String telegramChatId = "";
    private long telegramUpdateOffset;

    @Autowired
    public MovieService(
            MovieRepository movieRepository,
            TmdbService tmdbService,
            @Qualifier("tmdbEnrichmentExecutor") Executor tmdbEnrichmentExecutor) {
        this.movieRepository = movieRepository;
        this.tmdbService = tmdbService;
        this.tmdbEnrichmentExecutor = tmdbEnrichmentExecutor;
    }

    @Autowired(required = false)
    public void setMongoTemplate(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @Autowired(required = false)
    public void setRestTemplate(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    @Autowired(required = false)
    public void setTmdbSyncExecutor(@Qualifier("tmdbSyncExecutor") Executor tmdbSyncExecutor) {
        this.tmdbSyncExecutor = tmdbSyncExecutor;
    }

    @Value("${TELEGRAM_BOT_TOKEN:}")
    public void setTelegramBotToken(String telegramBotToken) {
        this.telegramBotToken = telegramBotToken == null ? "" : telegramBotToken.trim();
    }

    @Value("${TELEGRAM_CHAT_ID:}")
    public void setTelegramChatId(String telegramChatId) {
        this.telegramChatId = telegramChatId == null ? "" : telegramChatId.trim();
    }

    public List<Movie> filterMovies(MovieSearchCriteria filtro) {
        boolean semFiltro = estaVazio(filtro.generos())
                && estaVazio(filtro.duracoes())
                && estaVazio(filtro.decadas());

        if (semFiltro) {
            throw new BadRequestException("Ao menos um filtro deve ser informado.");
        }

        List<Movie> ativos = movieRepository.findByStatus(StatusFilme.ATIVO);

        List<Movie> resultado = ativos.stream()
                .filter(f -> estaVazio(filtro.generos()) || matchGenero(f, filtro.generos()))
                .filter(f -> estaVazio(filtro.duracoes()) || matchDuracao(f, filtro.duracoes()))
                .filter(f -> estaVazio(filtro.decadas()) || matchDecada(f, filtro.decadas()))
                .toList();

        log.info("{} filme(s) possíveis para os filtros = {}", resultado.size(), filtro);
        return resultado;
    }

    public Optional<Movie> pickRandom(List<Movie> candidatos, String excludeId) {
        if (candidatos == null || candidatos.isEmpty()) return Optional.empty();

        List<Movie> elegiveis = candidatos;
        if (excludeId != null && !excludeId.isBlank()) {
            List<Movie> semUltimo = candidatos.stream()
                    .filter(f -> !excludeId.equals(f.getId()))
                    .toList();
            if (!semUltimo.isEmpty()) {
                elegiveis = semUltimo;
            }
        }

        Movie escolhido = elegiveis.get(random.nextInt(elegiveis.size()));
        log.info("Filme sorteado: '{}'", escolhido.getTitulo());
        return Optional.of(escolhido);
    }

    public Optional<Movie> pickRandom(List<Movie> candidatos) {
        return pickRandom(candidatos, null);
    }

    public Optional<Movie> findById(String id) {
        return movieRepository.findById(id);
    }

    public List<Movie> findAllActive() {
        return movieRepository.findByStatus(StatusFilme.ATIVO);
    }

    public Optional<Movie> findByTitle(String titulo) {
        return movieRepository.findByTituloIgnoreCase(titulo);
    }

    public Movie enriquecerComTmdb(Movie filme) {
        Movie exibicao = copiar(filme);
        if (filme.getTitulo() == null) {
            return exibicao;
        }

        try {
            Optional<TmdbService.TmdbInfo> info = tmdbService.buscarInfo(
                    filme.getTitulo(), filme.getAnoLancamento());
            unirPlataformas(exibicao, info);
        } catch (Exception e) {
            log.warn("Falha ao carregar plataformas do TMDB para '{}' ({}).",
                    filme.getTitulo(), e.getClass().getSimpleName());
        }
        return exibicao;
    }

    public List<Movie> enriquecerListaComTmdb(List<Movie> filmes) {
        List<CompletableFuture<Movie>> futures = filmes.stream()
                .map(filme -> CompletableFuture.supplyAsync(
                        () -> enriquecerComTmdb(filme), tmdbEnrichmentExecutor))
                .toList();
        return futures.stream().map(CompletableFuture::join).toList();
    }

    @org.springframework.context.event.EventListener(ApplicationReadyEvent.class)
    public void sincronizarAposInicializacao() {
        if (tmdbSyncExecutor == null) {
            log.warn("Sincronização TMDB inicial indisponível: executor não configurado.");
            return;
        }
        tmdbSyncExecutor.execute(this::executarSincronizacao);
    }

    @Scheduled(fixedDelay = 21_600_000L, initialDelay = 21_600_000L)
    public void sincronizarPeriodicamente() {
        executarSincronizacao();
    }

    @Scheduled(fixedDelay = INTERVALO_POLL_MS, initialDelay = INTERVALO_POLL_MS)
    public void pollTelegram() {
        if (mongoTemplate == null) {
            return;
        }

        try {
            List<SyncState> pendencias = buscarPendencias();
            if (pendencias.isEmpty()) {
                return;
            }

            Instant agora = Instant.now();
            boolean haMensagensEnviadas = false;
            for (SyncState state : pendencias) {
                if (state.getCriadoEm() != null
                        && state.getCriadoEm().plus(EXPIRACAO_HORAS, ChronoUnit.HOURS).isBefore(agora)) {
                    state.setStatus("EXPIRADO");
                    mongoTemplate.save(state, SYNC_COLLECTION);
                    editarMensagem(state, "Decisão: EXPIRADA. Os dados do banco foram mantidos.");
                    continue;
                }
            }

            if (!telegramConfigurado()) {
                return;
            }

            for (SyncState state : pendencias) {
                if (!PENDENTE.equals(state.getStatus())) {
                    continue;
                }
                if (state.getMessageId() == null) {
                    Instant ultimoEnvio = state.getUltimoEnvioEm() == null
                            ? state.getCriadoEm() : state.getUltimoEnvioEm();
                    if (ultimoEnvio == null || ultimoEnvio.plus(1, ChronoUnit.MINUTES).isBefore(agora)) {
                        state.setUltimoEnvioEm(agora);
                        mongoTemplate.save(state, SYNC_COLLECTION);
                        enviarMensagem(state);
                    }
                }
                haMensagensEnviadas |= state.getMessageId() != null;
            }

            if (!haMensagensEnviadas) {
                return;
            }
            processarAtualizacoesTelegram(chamarTelegram("getUpdates?offset=" + telegramUpdateOffset
                    + "&timeout=0", HttpMethod.GET, null));
        } catch (Exception e) {
            log.warn("Falha no polling do Telegram ({}).", e.getClass().getSimpleName());
        }
    }

    public void sincronizarCatalogo() {
        executarSincronizacao();
    }

    private void executarSincronizacao() {
        if (!syncRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            if (mongoTemplate == null) {
                log.warn("Sincronização TMDB desativada: MongoDB indisponível.");
                return;
            }

            boolean telegramAtivo = telegramConfigurado();
            if (!telegramAtivo) {
                log.info("Aprovações TMDB via Telegram desativadas: variáveis de configuração ausentes.");
            }
            List<Movie> filmes = movieRepository.findAll();
            int mensagensEnviadas = 0;
            long ultimoEnvioNanos = 0;

            for (Movie filme : filmes) {
                if (filme.getId() == null || statePendente(filme.getId())) {
                    continue;
                }
                try {
                    Optional<TmdbService.TmdbInfo> info = tmdbService.buscarInfo(
                            filme.getTitulo(), filme.getAnoLancamento());
                    if (info.isEmpty()) {
                        continue;
                    }

                    SyncResult result = sincronizarFilme(filme, info.get());
                    if (result.propostas().isEmpty() || !telegramAtivo) {
                        continue;
                    }

                    String fingerprint = fingerprint(result.propostas());
                    SyncState state = buscarEstado(filme.getId()).orElseGet(SyncState::new);
                    List<String> fingerprints = state.getFingerprintsQuestionados() == null
                            ? new ArrayList<>() : new ArrayList<>(state.getFingerprintsQuestionados());
                    if (fingerprints.contains(fingerprint)) {
                        continue;
                    }
                    if (mensagensEnviadas >= MAX_MENSAGENS_POR_EXECUCAO) {
                        continue;
                    }
                    if (mensagensEnviadas > 0) {
                        long esperaMs = 1000 - TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime() - ultimoEnvioNanos);
                        if (esperaMs > 0) {
                            TimeUnit.MILLISECONDS.sleep(esperaMs);
                        }
                    }

                    state.setId(filme.getId());
                    state.setFingerprintAtual(fingerprint);
                    state.setFingerprintsQuestionados(fingerprints);
                    state.getFingerprintsQuestionados().add(fingerprint);
                    state.setPropostas(result.propostas());
                    state.setStatus(PENDENTE);
                    state.setCallbackId(novoCallbackId());
                    state.setCriadoEm(Instant.now());
                    state.setMessageId(null);
                    state.setMensagem(montarMensagem(filme, result.diferencas()));
                    state.setUltimoEnvioEm(Instant.now());
                    mongoTemplate.save(state, SYNC_COLLECTION);

                    enviarMensagem(state);
                    mensagensEnviadas++;
                    ultimoEnvioNanos = System.nanoTime();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    log.warn("Falha ao sincronizar '{}' ({}).",
                            filme.getTitulo(), e.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            log.warn("Falha na sincronização do catálogo TMDB ({}).", e.getClass().getSimpleName());
        } finally {
            syncRunning.set(false);
        }
    }

    private SyncResult sincronizarFilme(Movie filme, TmdbService.TmdbInfo info) {
        Map<String, Object> propostas = new LinkedHashMap<>();
        List<Diferenca> diferencas = new ArrayList<>();
        boolean alteradoAutomaticamente = false;

        if (info.notaPublico() != null) {
            double notaTmdb = arredondarNota(info.notaPublico());
            if (filme.getNotaPublico() == null) {
                filme.setNotaPublico(notaTmdb);
                alteradoAutomaticamente = true;
            } else if (arredondarNota(filme.getNotaPublico()) != notaTmdb) {
                adicionarDiferenca(propostas, diferencas, "notaPublico", "Nota pública",
                        arredondarNota(filme.getNotaPublico()), notaTmdb);
            }
        }

        if (StringUtils.hasText(info.posterUrl())) {
            if (!StringUtils.hasText(filme.getPoster())) {
                filme.setPoster(info.posterUrl());
                alteradoAutomaticamente = true;
            } else if (!filme.getPoster().equals(info.posterUrl())) {
                PosterAvailability availability = verificarPoster(filme);
                if (availability == PosterAvailability.UNAVAILABLE) {
                    filme.setPoster(info.posterUrl());
                    alteradoAutomaticamente = true;
                    log.info("Poster indisponível substituído pelo TMDB para '{}'.",
                            filme.getTitulo());
                } else if (availability == PosterAvailability.AVAILABLE) {
                    adicionarDiferenca(propostas, diferencas, "poster", "Poster",
                            filme.getPoster(), info.posterUrl());
                }
            }
        }

        if (info.anoLancamento() != null) {
            if (filme.getAnoLancamento() == null) {
                filme.setAnoLancamento(info.anoLancamento());
                alteradoAutomaticamente = true;
            } else if (!filme.getAnoLancamento().equals(info.anoLancamento())) {
                adicionarDiferenca(propostas, diferencas, "anoLancamento", "Ano",
                        filme.getAnoLancamento(), info.anoLancamento());
            }
        }

        if (info.duracao() != null) {
            if (filme.getDuracao() == null) {
                filme.setDuracao(info.duracao());
                alteradoAutomaticamente = true;
            } else if (!filme.getDuracao().equals(info.duracao())) {
                adicionarDiferenca(propostas, diferencas, "duracao", "Duração",
                        filme.getDuracao(), info.duracao());
            }
        }

        if (StringUtils.hasText(info.diretor())) {
            if (!StringUtils.hasText(filme.getAutor())) {
                filme.setAutor(info.diretor());
                alteradoAutomaticamente = true;
            } else if (!normalizarTexto(filme.getAutor()).equals(normalizarTexto(info.diretor()))) {
                adicionarDiferenca(propostas, diferencas, "autor", "Diretor",
                        filme.getAutor(), info.diretor());
            }
        }

        if (StringUtils.hasText(info.sinopse())) {
            if (!StringUtils.hasText(filme.getSinopse())) {
                filme.setSinopse(info.sinopse());
                alteradoAutomaticamente = true;
            } else if (!normalizarTexto(info.sinopse()).equals(normalizarTexto(filme.getSinopse()))) {
                adicionarDiferenca(propostas, diferencas, "sinopse", "Sinopse",
                        filme.getSinopse(), info.sinopse());
            }
        }

        if (!info.generos().isEmpty()) {
            List<String> generosBanco = filme.getGeneros() == null ? List.of() : filme.getGeneros();
            if (generosBanco.isEmpty()) {
                filme.setGeneros(generosComGrafiaDoSite(info.generos()));
                alteradoAutomaticamente = true;
            } else {
                Set<String> existentes = generosBanco.stream()
                        .map(MovieSearchCriteria::normalizar)
                        .collect(java.util.stream.Collectors.toSet());
                List<String> novos = info.generos().stream()
                        .filter(genero -> !existentes.contains(MovieSearchCriteria.normalizar(genero)))
                        .toList();
                if (!novos.isEmpty()) {
                    propostas.put("generosNovos", novos);
                    List<String> uniaoProposta = new ArrayList<>(generosBanco);
                    uniaoProposta.addAll(generosComGrafiaDoSite(novos));
                    diferencas.add(new Diferenca("Gêneros", generosBanco, uniaoProposta));
                }
            }
        }

        if (alteradoAutomaticamente) {
            movieRepository.save(filme);
        }
        return new SyncResult(propostas, diferencas);
    }

    private PosterAvailability verificarPoster(Movie filme) {
        if (restTemplate == null) {
            return PosterAvailability.UNKNOWN;
        }

        try {
            var response = restTemplate.exchange(
                    filme.getPoster(), HttpMethod.HEAD, HttpEntity.EMPTY, Void.class);
            PosterAvailability availability = classificarStatusPoster(response.getStatusCode(), filme);
            if (availability == PosterAvailability.UNKNOWN) {
                log.warn("Verificação de poster adiada (HTTP {}).", response.getStatusCode().value());
            }
            return availability;
        } catch (HttpStatusCodeException e) {
            PosterAvailability availability = classificarStatusPoster(e.getStatusCode(), filme);
            if (availability == PosterAvailability.UNKNOWN) {
                log.warn("Verificação de poster adiada ({}).", e.getClass().getSimpleName());
            }
            return availability;
        } catch (RestClientException | IllegalArgumentException e) {
            log.warn("Verificação de poster adiada ({}).", e.getClass().getSimpleName());
            return PosterAvailability.UNKNOWN;
        }
    }

    private PosterAvailability classificarStatusPoster(HttpStatusCode status, Movie filme) {
        int code = status.value();
        if (status.is2xxSuccessful()) {
            return PosterAvailability.AVAILABLE;
        }
        if (status.is4xxClientError() && code != 405 && code != 408 && code != 429) {
            log.info("Poster inválido para '{}' (HTTP {}).", filme.getTitulo(), code);
            return PosterAvailability.UNAVAILABLE;
        }
        return PosterAvailability.UNKNOWN;
    }

    private void adicionarDiferenca(
            Map<String, Object> propostas,
            List<Diferenca> diferencas,
            String campo,
            String rotulo,
            Object banco,
            Object tmdb) {
        propostas.put(campo, tmdb);
        diferencas.add(new Diferenca(rotulo, banco, tmdb));
    }

    private void processarAtualizacoesTelegram(Object responseValue) {
        if (!(responseValue instanceof Map<?, ?> response)
                || !(response.get("result") instanceof List<?> updates)) {
            return;
        }

        for (Object updateValue : updates) {
            if (!(updateValue instanceof Map<?, ?> update)) {
                continue;
            }
            long updateId = numero(update.get("update_id"), -1);
            if (update.get("callback_query") instanceof Map<?, ?> callback) {
                processarCallback(callback);
            }
            if (updateId >= 0) {
                telegramUpdateOffset = Math.max(telegramUpdateOffset, updateId + 1);
            }
        }
    }

    private void processarCallback(Map<?, ?> callback) {
        long chatIdEsperado = chatIdConfigurado();
        if (chatIdEsperado == Long.MIN_VALUE
                || !(callback.get("from") instanceof Map<?, ?> from)
                || !(callback.get("message") instanceof Map<?, ?> message)
                || !(message.get("chat") instanceof Map<?, ?> chat)
                || numero(from.get("id"), Long.MIN_VALUE) != chatIdEsperado
                || numero(chat.get("id"), Long.MIN_VALUE) != chatIdEsperado
                || !(callback.get("data") instanceof String callbackId)) {
            return;
        }

        if (callbackId.length() < 2) {
            return;
        }
        String decisionCode = callbackId.substring(callbackId.length() - 1);
        String stateCallbackId = callbackId.substring(0, callbackId.length() - 1);
        if (!"m".equals(decisionCode) && !"t".equals(decisionCode)) {
            return;
        }

        SyncState state = mongoTemplate.findOne(
                Query.query(Criteria.where("callbackId").is(stateCallbackId).and("status").is(PENDENTE)),
                SyncState.class,
                SYNC_COLLECTION);
        if (state == null) {
            return;
        }

        Object callbackIdValue = callback.get("id");
        boolean usarTmdb = "t".equals(decisionCode);
        if (usarTmdb) {
            aplicarPropostas(state);
            state.setStatus("APLICADO");
        } else {
            state.setStatus("MANTIDO");
        }
        mongoTemplate.save(state, SYNC_COLLECTION);
        editarMensagem(state, "Decisão: " + state.getStatus() + ".");
        if (callbackIdValue instanceof String queryId) {
            responderCallback(queryId);
        }
    }

    private void aplicarPropostas(SyncState state) {
        Movie filme = movieRepository.findById(state.getId())
                .orElseThrow(() -> new NotFoundException("Filme não encontrado: " + state.getId()));
        Map<String, Object> propostas = state.getPropostas();

        if (propostas.containsKey("notaPublico")) {
            filme.setNotaPublico(arredondarNota(((Number) propostas.get("notaPublico")).doubleValue()));
        }
        if (propostas.containsKey("poster")) {
            filme.setPoster((String) propostas.get("poster"));
        }
        if (propostas.containsKey("anoLancamento")) {
            filme.setAnoLancamento(((Number) propostas.get("anoLancamento")).intValue());
        }
        if (propostas.containsKey("duracao")) {
            filme.setDuracao(((Number) propostas.get("duracao")).intValue());
        }
        if (propostas.containsKey("autor")) {
            filme.setAutor((String) propostas.get("autor"));
        }
        if (propostas.containsKey("sinopse")) {
            filme.setSinopse((String) propostas.get("sinopse"));
        }
        if (propostas.get("generosNovos") instanceof List<?> generosNovos) {
            List<String> uniao = new ArrayList<>(filme.getGeneros() == null ? List.of() : filme.getGeneros());
            Set<String> existentes = uniao.stream()
                    .map(MovieSearchCriteria::normalizar)
                    .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
            for (Object genero : generosNovos) {
                if (genero instanceof String nome
                        && existentes.add(MovieSearchCriteria.normalizar(nome))) {
                    uniao.add(grafiaGenero(nome));
                }
            }
            filme.setGeneros(uniao);
        }
        movieRepository.save(filme);
    }

    private void enviarMensagem(SyncState state) {
        if (!telegramConfigurado() || restTemplate == null) {
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chat_id", chatIdConfigurado());
        body.put("text", state.getMensagem());
        body.put("reply_markup", Map.of("inline_keyboard", List.of(List.of(
                Map.of("text", "Manter banco", "callback_data", state.getCallbackId() + "m"),
                Map.of("text", "Usar TMDB", "callback_data", state.getCallbackId() + "t")))));
        try {
            Object responseValue = chamarTelegram("sendMessage", org.springframework.http.HttpMethod.POST, body);
            if (responseValue instanceof Map<?, ?> response
                    && Boolean.TRUE.equals(response.get("ok"))
                    && response.get("result") instanceof Map<?, ?> result) {
                state.setMessageId(numero(result.get("message_id"), Long.MIN_VALUE));
                if (state.getMessageId() != Long.MIN_VALUE) {
                    mongoTemplate.save(state, SYNC_COLLECTION);
                    return;
                }
            }
            log.warn("Telegram não confirmou o envio de uma aprovação TMDB.");
        } catch (Exception e) {
            log.warn("Falha ao enviar aprovação TMDB pelo Telegram ({}).",
                    e.getClass().getSimpleName());
        }
    }

    private void editarMensagem(SyncState state, String resultado) {
        if (state.getMessageId() == null || restTemplate == null || !telegramConfigurado()) {
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chat_id", chatIdConfigurado());
        body.put("message_id", state.getMessageId());
        body.put("text", truncar(state.getMensagem() + "\n\n" + resultado, MAX_TEXTO_MENSAGEM));
        body.put("reply_markup", Map.of("inline_keyboard", List.of()));
        try {
            chamarTelegram("editMessageText", org.springframework.http.HttpMethod.POST, body);
        } catch (Exception e) {
            log.warn("Falha ao atualizar mensagem de aprovação TMDB ({}).",
                    e.getClass().getSimpleName());
        }
    }

    private void responderCallback(String callbackQueryId) {
        if (restTemplate == null || !telegramConfigurado()) {
            return;
        }
        try {
            chamarTelegram("answerCallbackQuery", org.springframework.http.HttpMethod.POST,
                    Map.of("callback_query_id", callbackQueryId));
        } catch (Exception e) {
            log.warn("Falha ao confirmar clique no Telegram ({}).", e.getClass().getSimpleName());
        }
    }

    private Object chamarTelegram(String method, org.springframework.http.HttpMethod httpMethod, Object body) {
        String url = "https://api.telegram.org/bot" + telegramBotToken + "/" + method;
        org.springframework.http.HttpEntity<?> request = body == null
                ? org.springframework.http.HttpEntity.EMPTY
                : new org.springframework.http.HttpEntity<>(body);
        return restTemplate.exchange(url, httpMethod, request, Map.class).getBody();
    }

    private String montarMensagem(Movie filme, List<Diferenca> diferencas) {
        String titulo = truncar(String.valueOf(filme.getTitulo()), 200);
        String ano = filme.getAnoLancamento() == null ? "" : " (" + filme.getAnoLancamento() + ")";
        StringBuilder message = new StringBuilder(titulo).append(ano);
        for (Diferenca diferenca : diferencas) {
            String line = "\n" + diferenca.campo() + ": "
                    + truncar(formatarValor(diferenca.banco()), 200)
                    + " -> " + truncar(formatarValor(diferenca.tmdb()), 200);
            if (message.length() + line.length() > MAX_TEXTO_MENSAGEM) {
                break;
            }
            message.append(line);
        }
        return message.toString();
    }

    private String formatarValor(Object valor) {
        if (valor instanceof List<?> lista) {
            return lista.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", "));
        }
        return String.valueOf(valor);
    }

    private String fingerprint(Map<String, Object> propostas) {
        Map<String, Object> canonicalValues = new TreeMap<>(propostas);
        if (canonicalValues.get("generosNovos") instanceof List<?> generos) {
            List<String> normalizedGenres = generos.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .map(MovieSearchCriteria::normalizar)
                    .sorted()
                    .toList();
            canonicalValues.put("generosNovos", normalizedGenres);
        }
        String canonical = canonicalValues.toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível.", e);
        }
    }

    private Optional<SyncState> buscarEstado(String movieId) {
        return Optional.ofNullable(mongoTemplate.findById(movieId, SyncState.class, SYNC_COLLECTION));
    }

    private boolean statePendente(String movieId) {
        return buscarEstado(movieId).filter(state -> PENDENTE.equals(state.getStatus())).isPresent();
    }

    private List<SyncState> buscarPendencias() {
        return mongoTemplate.find(
                Query.query(Criteria.where("status").is(PENDENTE)), SyncState.class, SYNC_COLLECTION);
    }

    private boolean telegramConfigurado() {
        return StringUtils.hasText(telegramBotToken) && chatIdConfigurado() != Long.MIN_VALUE;
    }

    private long chatIdConfigurado() {
        if (!StringUtils.hasText(telegramChatId)) {
            return Long.MIN_VALUE;
        }
        try {
            return Long.parseLong(telegramChatId);
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    private String novoCallbackId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private long numero(Object value, long fallback) {
        return value instanceof Number number ? number.longValue() : fallback;
    }

    private double arredondarNota(double nota) {
        return BigDecimal.valueOf(nota).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private String normalizarTexto(String texto) {
        return Normalizer.normalize(texto.trim().replaceAll("\\s+", " "), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT);
    }

    private List<String> generosComGrafiaDoSite(List<String> generos) {
        return generos.stream().map(this::grafiaGenero).distinct().toList();
    }

    private String grafiaGenero(String genero) {
        return GENEROS_CANONICOS.getOrDefault(MovieSearchCriteria.normalizar(genero), genero);
    }

    private static Map<String, String> criarGenerosCanonicos() {
        Map<String, String> canonical = new LinkedHashMap<>();
        for (String genero : GENEROS_SITE) {
            canonical.put(MovieSearchCriteria.normalizar(genero), genero);
        }
        return Map.copyOf(canonical);
    }

    private String truncar(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength - 3) + "...";
    }

    private Movie copiar(Movie filme) {
        Movie copia = new Movie();
        copia.setId(filme.getId());
        copia.setTitulo(filme.getTitulo());
        copia.setAutor(filme.getAutor());
        copia.setSinopse(filme.getSinopse());
        copia.setMotivoRecomendacao(filme.getMotivoRecomendacao());
        copia.setPoster(filme.getPoster());
        copia.setStatus(filme.getStatus());
        copia.setGeneros(filme.getGeneros() == null ? null : new ArrayList<>(filme.getGeneros()));
        copia.setDuracao(filme.getDuracao());
        copia.setAnoLancamento(filme.getAnoLancamento());
        copia.setNotaDivina(filme.getNotaDivina());
        copia.setNotaPublico(filme.getNotaPublico());
        copia.setPlataformas(filme.getPlataformas() == null ? null : new ArrayList<>(filme.getPlataformas()));
        return copia;
    }

    private void unirPlataformas(Movie filme, Optional<TmdbService.TmdbInfo> info) {
        List<Platform> plataformas = new ArrayList<>();
        Map<String, Integer> indices = new LinkedHashMap<>();

        if (filme.getPlataformas() != null) {
            for (Platform platform : filme.getPlataformas()) {
                if (platform == null) continue;
                String nome = nomePlataformaCanonico(platform.nome());
                String chave = MovieSearchCriteria.normalizar(nome);
                if (chave == null) continue;

                Integer indiceExistente = indices.get(chave);
                if (indiceExistente == null) {
                    indices.put(chave, plataformas.size());
                    plataformas.add(new Platform(nome, platform.url()));
                } else if (!StringUtils.hasText(plataformas.get(indiceExistente).url())
                        && StringUtils.hasText(platform.url())) {
                    plataformas.set(indiceExistente, new Platform(nome, platform.url()));
                }
            }
        }

        info.filter(tmdbInfo -> StringUtils.hasText(tmdbInfo.plataformasUrl()))
                .ifPresent(tmdbInfo -> tmdbInfo.plataformas().forEach(platform -> {
                    if (platform == null) return;
                    String nome = nomePlataformaCanonico(platform.nome());
                    String chave = MovieSearchCriteria.normalizar(nome);
                    if (chave == null) return;

                    Integer indiceExistente = indices.get(chave);
                    if (indiceExistente == null) {
                        indices.put(chave, plataformas.size());
                        plataformas.add(new Platform(nome, tmdbInfo.plataformasUrl()));
                    } else if (!StringUtils.hasText(plataformas.get(indiceExistente).url())) {
                        plataformas.set(indiceExistente,
                                new Platform(nome, tmdbInfo.plataformasUrl()));
                    }
                }));

        filme.setPlataformas(plataformas);
    }

    private String nomePlataformaCanonico(String nome) {
        if (!StringUtils.hasText(nome)) {
            return null;
        }

        String normalizadoOriginal = MovieSearchCriteria.normalizar(nome.trim());
        if ("APPLE TV CHANNEL".equals(normalizadoOriginal)
                || "APPLE TV STORE".equals(normalizadoOriginal)) {
            return "Apple TV";
        }

        String limpo = nome.trim().replaceAll(
                "(?i)\\s+(standard\\s+with\\s+ads|with\\s+ads|premium|amazon\\s+channel|"
                        + "channel)$",
                "").trim();
        String normalizado = MovieSearchCriteria.normalizar(limpo);
        if (normalizado == null) {
            return null;
        }

        return switch (normalizado) {
            case "DISNEY+" -> "Disney Plus";
            case "PARAMOUNT+" -> "Paramount Plus";
            case "MAX", "HBO MAX" -> "HBO Max";
            case "PRIME VIDEO", "AMAZON VIDEO", "AMAZON" -> "Amazon Prime Video";
            case "APPLE TV" -> "Apple TV";
            case "DISNEY PLUS" -> "Disney Plus";
            case "PARAMOUNT PLUS" -> "Paramount Plus";
            case "AMAZON PRIME VIDEO" -> "Amazon Prime Video";
            case "CLARO TV+", "CLARO VIDEO" -> "Claro tv+";
            default -> limpo;
        };
    }

    public Movie save(Movie filme) {
        Movie salvo = movieRepository.save(filme);
        log.info("Filme salvo: '{}' (id={})", salvo.getTitulo(), salvo.getId());
        return salvo;
    }

    public Movie atualizarStatus(String id, StatusFilme status) {
        Movie filme = movieRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("Filme não encontrado: " + id));
        filme.setStatus(status);
        return movieRepository.save(filme);
    }

    public Movie atualizarGeneros(String id, List<String> generos) {
        if (generos == null || generos.stream().anyMatch(genero -> !StringUtils.hasText(genero))) {
            throw new BadRequestException("A lista de gêneros não pode conter valores vazios.");
        }
        Movie filme = movieRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("Filme não encontrado: " + id));
        filme.setGeneros(new ArrayList<>(generos));
        return movieRepository.save(filme);
    }

    public void deleteById(String id) {
        movieRepository.deleteById(id);
    }

    private boolean matchGenero(Movie filme, List<String> generosFiltro) {
        if (filme.getGeneros() == null) return false;
        return filme.getGeneros().stream()
                .map(MovieSearchCriteria::normalizar)
                .anyMatch(generosFiltro::contains);
    }

    private boolean matchDuracao(Movie filme, List<String> duracoesFiltro) {
        if (filme.getDuracao() == null) return false;
        int d = filme.getDuracao();
        return duracoesFiltro.stream().anyMatch(faixa -> switch (faixa) {
            case "CURTA" -> d <= 60;
            case "MEDIA" -> d >= 61 && d <= 110;
            case "LONGA" -> d > 110;
            default -> false;
        });
    }

    private boolean matchDecada(Movie filme, List<Integer> decadasFiltro) {
        if (filme.getAnoLancamento() == null) return false;
        int decadaFilme = (filme.getAnoLancamento() / 10) * 10;
        return decadasFiltro.contains(decadaFilme);
    }

    private boolean estaVazio(List<?> lista) {
        return lista == null || lista.isEmpty();
    }

    private record Diferenca(String campo, Object banco, Object tmdb) {
    }

    private record SyncResult(Map<String, Object> propostas, List<Diferenca> diferencas) {
    }

    private enum PosterAvailability {
        AVAILABLE,
        UNAVAILABLE,
        UNKNOWN
    }

    public static class SyncState {
        @Id
        private String id;
        private String callbackId;
        private String fingerprintAtual;
        private List<String> fingerprintsQuestionados = new ArrayList<>();
        private Map<String, Object> propostas = new LinkedHashMap<>();
        private String status;
        private Long messageId;
        private Instant criadoEm;
        private Instant ultimoEnvioEm;
        private String mensagem;

        public SyncState() {
        }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getCallbackId() { return callbackId; }
        public void setCallbackId(String callbackId) { this.callbackId = callbackId; }
        public String getFingerprintAtual() { return fingerprintAtual; }
        public void setFingerprintAtual(String fingerprintAtual) { this.fingerprintAtual = fingerprintAtual; }
        public List<String> getFingerprintsQuestionados() { return fingerprintsQuestionados; }
        public void setFingerprintsQuestionados(List<String> fingerprintsQuestionados) {
            this.fingerprintsQuestionados = fingerprintsQuestionados;
        }
        public Map<String, Object> getPropostas() { return propostas; }
        public void setPropostas(Map<String, Object> propostas) { this.propostas = propostas; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public Long getMessageId() { return messageId; }
        public void setMessageId(Long messageId) { this.messageId = messageId; }
        public Instant getCriadoEm() { return criadoEm; }
        public void setCriadoEm(Instant criadoEm) { this.criadoEm = criadoEm; }
        public Instant getUltimoEnvioEm() { return ultimoEnvioEm; }
        public void setUltimoEnvioEm(Instant ultimoEnvioEm) { this.ultimoEnvioEm = ultimoEnvioEm; }
        public String getMensagem() { return mensagem; }
        public void setMensagem(String mensagem) { this.mensagem = mensagem; }
    }
}
