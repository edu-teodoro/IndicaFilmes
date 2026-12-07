package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.dto.MovieDto;
import br.com.blade.indicafilme.dto.MovieSearchCriteria;
import br.com.blade.indicafilme.model.Movie;
import br.com.blade.indicafilme.model.Platform;
import br.com.blade.indicafilme.model.StatusFilme;
import br.com.blade.indicafilme.repository.MovieRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MovieServiceTest {

    private MovieRepository movieRepository;
    private TmdbService tmdbService;
    private MongoTemplate mongoTemplate;
    private RestTemplate telegram;
    private ExecutorService executor;
    private Map<String, MovieService.SyncState> syncStates;
    private MovieService service;

    @BeforeEach
    void setUp() {
        movieRepository = mock(MovieRepository.class);
        tmdbService = mock(TmdbService.class);
        mongoTemplate = mock(MongoTemplate.class);
        telegram = mock(RestTemplate.class);
        executor = Executors.newFixedThreadPool(3);
        syncStates = new ConcurrentHashMap<>();
        service = new MovieService(movieRepository, tmdbService, executor);
        service.setMongoTemplate(mongoTemplate);
        service.setRestTemplate(telegram);
        when(mongoTemplate.findById(anyString(), eq(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenAnswer(invocation -> syncStates.get(invocation.getArgument(0)));
        when(telegram.exchange(anyString(), eq(HttpMethod.HEAD), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(ResponseEntity.ok().build());
        when(mongoTemplate.save(any(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenAnswer(invocation -> {
                    MovieService.SyncState state = invocation.getArgument(0);
                    syncStates.put(state.getId(), state);
                    return state;
                });
        mockTelegramSendResponse();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void notaArredondadaEmUmaCasaConsidera741E743Iguais() {
        Movie filme = filme("Interestelar", 2014, 7.41, "poster-banco");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(7.43, null, null, List.of(), null, null, null, List.of(), null)));
        habilitarTelegram();

        service.sincronizarCatalogo();

        assertEquals(7.41, filme.getNotaPublico());
        verify(movieRepository, never()).save(any(Movie.class));
        verify(telegram, never()).exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class));
        assertTrue(syncStates.isEmpty());
    }

    @Test
    void camposVaziosSaoPreenchidosAutomaticamente() {
        Movie filme = filme("Interestelar", 2014, null, null);
        filme.setAutor(null);
        filme.setSinopse(null);
        filme.setGeneros(new ArrayList<>());
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(7.43, "poster-tmdb", 2014,
                        List.of("acao", "Mystery"), 169, "Christopher Nolan", "sinopse TMDB",
                        List.of(), null)));
        habilitarTelegram();

        service.sincronizarCatalogo();

        assertEquals(7.4, filme.getNotaPublico());
        assertEquals("poster-tmdb", filme.getPoster());
        assertEquals(169, filme.getDuracao());
        assertEquals("Christopher Nolan", filme.getAutor());
        assertEquals("sinopse TMDB", filme.getSinopse());
        assertEquals(List.of("Ação", "Mystery"), filme.getGeneros());
        verify(movieRepository).save(filme);
        assertTrue(syncStates.isEmpty());
    }

    @Test
    void sinopseDivergenteGeraPropostaSemAlterarBanco() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        filme.setSinopse("Sinopse original");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(null, null, null, List.of(), null, null,
                        "Sinopse TMDB", List.of(), null)));
        habilitarTelegram();

        service.sincronizarCatalogo();

        assertEquals("Sinopse original", filme.getSinopse());
        assertEquals("Sinopse TMDB", syncStates.get("movie-1").getPropostas().get("sinopse"));
        assertTrue(syncStates.get("movie-1").getMensagem().contains("Sinopse"));
        verify(movieRepository, never()).save(any(Movie.class));
    }

    @Test
    void posterCom404EPreenchidoAutomaticamenteSemTelegram() {
        Movie filme = filme("Seven", 1995, 7.0, "https://image.tmdb.org/poster-inexistente.jpg");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Seven", 1995))
                .thenReturn(Optional.of(info(null, "https://image.tmdb.org/poster-atual.jpg",
                        null, List.of(), null, null, null, List.of(), null)));
        when(telegram.exchange(eq("https://image.tmdb.org/poster-inexistente.jpg"),
                eq(HttpMethod.HEAD), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND));

        service.sincronizarCatalogo();

        assertEquals("https://image.tmdb.org/poster-atual.jpg", filme.getPoster());
        verify(movieRepository).save(filme);
        verify(telegram, times(1)).exchange(eq("https://image.tmdb.org/poster-inexistente.jpg"),
                eq(HttpMethod.HEAD), any(HttpEntity.class), eq(Void.class));
        assertTrue(syncStates.isEmpty());
    }

    @Test
    void posterComHttp200PreservaValorEContinuaExigindoAprovacao() {
        Movie filme = filme("Interestelar", 2014, 7.0, "https://images.example/poster.jpg");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(null, "https://image.tmdb.org/poster-atual.jpg",
                        null, List.of(), null, null, null, List.of(), null)));
        when(telegram.exchange(eq("https://images.example/poster.jpg"),
                eq(HttpMethod.HEAD), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(ResponseEntity.ok().build());
        habilitarTelegram();

        service.sincronizarCatalogo();

        assertEquals("https://images.example/poster.jpg", filme.getPoster());
        assertEquals("https://image.tmdb.org/poster-atual.jpg",
                syncStates.get("movie-1").getPropostas().get("poster"));
        verify(movieRepository, never()).save(any(Movie.class));
        verify(telegram, times(1)).exchange(eq("https://images.example/poster.jpg"),
                eq(HttpMethod.HEAD), any(HttpEntity.class), eq(Void.class));
    }

    @Test
    void timeoutNaVerificacaoDePosterNaoAlteraNemCriaProposta() {
        Movie filme = filme("Interestelar", 2014, 7.0, "https://images.example/poster.jpg");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(null, "https://image.tmdb.org/poster-atual.jpg",
                        null, List.of(), null, null, null, List.of(), null)));
        when(telegram.exchange(eq("https://images.example/poster.jpg"),
                eq(HttpMethod.HEAD), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(new ResourceAccessException("timeout", new SocketTimeoutException()));
        habilitarTelegram();

        service.sincronizarCatalogo();

        assertEquals("https://images.example/poster.jpg", filme.getPoster());
        verify(movieRepository, never()).save(any(Movie.class));
        verify(telegram, never()).exchange(anyString(), eq(HttpMethod.POST),
                any(HttpEntity.class), eq(Map.class));
        assertTrue(syncStates.isEmpty());
    }

    @Test
    void posterVazioPreenchidoSemVerificacaoHead() {
        Movie filme = filme("Interestelar", 2014, 7.0, null);
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(null, "https://image.tmdb.org/poster-atual.jpg",
                        null, List.of(), null, null, null, List.of(), null)));

        service.sincronizarCatalogo();

        assertEquals("https://image.tmdb.org/poster-atual.jpg", filme.getPoster());
        verify(telegram, never()).exchange(anyString(), eq(HttpMethod.HEAD),
                any(HttpEntity.class), eq(Void.class));
        verify(movieRepository).save(filme);
    }

    @Test
    void sinopseEquivalenteNormalizadaNaoEAlterada() {
        Movie filme = filme("Interestelar", 2014, null, null);
        filme.setSinopse("Uma história muito boa");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(null, null, null, List.of(), null, null,
                        " uma HISTORIA   muito boa ", List.of(), null)));
        habilitarTelegram();

        service.sincronizarCatalogo();

        assertEquals("Uma história muito boa", filme.getSinopse());
        verify(movieRepository, never()).save(any(Movie.class));
    }

    @Test
    void divergenciaCriaUmaPendenciaComOsValoresPropostos() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        filme.setNotaDivina(9.2);
        filme.setMotivoRecomendacao("motivo preservado");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(8.26, "poster-tmdb", null, List.of(), null, null, null,
                        List.of(), null)));
        habilitarTelegram();

        service.sincronizarCatalogo();

        MovieService.SyncState state = syncStates.get("movie-1");
        assertEquals("PENDENTE", state.getStatus());
        assertEquals(8.3, state.getPropostas().get("notaPublico"));
        assertEquals("poster-tmdb", state.getPropostas().get("poster"));
        assertEquals(2, state.getMessageId());
        assertTrue(state.getMensagem().contains("Interestelar (2014)"));
        assertTrue(state.getMensagem().contains("7.0 -> 8.3"));
        assertTrue(state.getMensagem().contains("poster-banco -> poster-tmdb"));
        assertEquals(9.2, filme.getNotaDivina());
        assertEquals("motivo preservado", filme.getMotivoRecomendacao());
    }

    @Test
    void naoPerguntaNovamenteMesmoConjuntoDeValores() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(8.26, null, null, List.of(), null, null, null, List.of(), null)));
        habilitarTelegram();

        service.sincronizarCatalogo();
        MovieService.SyncState state = syncStates.get("movie-1");
        state.setStatus("MANTIDO");

        service.sincronizarCatalogo();

        verify(telegram, times(1)).exchange(
                anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class));
        assertEquals(1, state.getFingerprintsQuestionados().size());
        assertEquals(7.0, filme.getNotaPublico());
    }

    @Test
    void limitaDezMensagensDeAprovacaoPorExecucao() {
        List<Movie> filmes = IntStream.range(0, 11)
                .mapToObj(index -> {
                    Movie filme = filme("Filme " + index, 2000, 6.0, "poster");
                    filme.setId("movie-" + index);
                    return filme;
                })
                .toList();
        when(movieRepository.findAll()).thenReturn(filmes);
        when(tmdbService.buscarInfo(anyString(), any()))
                .thenReturn(Optional.of(info(8.0, null, null, List.of(), null, null, null, List.of(), null)));
        habilitarTelegram();

        service.sincronizarCatalogo();

        assertEquals(10, syncStates.size());
        assertFalse(syncStates.containsKey("movie-10"));
        verify(telegram, times(10)).exchange(
                anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class));
    }

    @Test
    void generoAprovadoFazUniaoSemAcentoOuDiferencaDeMaiusculas() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        filme.setGeneros(List.of("drama", "Thriller"));
        filme.setSinopse("Sinopse original");
        filme.setNotaDivina(9.2);
        filme.setMotivoRecomendacao("Motivo preservado");
        MovieService.SyncState state = pendingState("movie-1", "cbid123", Map.of(
                "generosNovos", List.of("ação", "Mistério"),
                "sinopse", "Sinopse TMDB"));
        state.setMessageId(77L);
        syncStates.put("movie-1", state);
        when(movieRepository.findById("movie-1")).thenReturn(Optional.of(filme));
        when(mongoTemplate.find(any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenReturn(List.of(state));
        when(mongoTemplate.findOne(any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenReturn(state);
        when(telegram.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(updates(10, 12345, 12345, "cbid123t")));
        habilitarTelegram();

        service.pollTelegram();

        verify(mongoTemplate).findOne(any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync"));
        assertEquals(List.of("drama", "Thriller", "Ação", "Mistério"), filme.getGeneros());
        assertEquals("Sinopse TMDB", filme.getSinopse());
        assertEquals(9.2, filme.getNotaDivina());
        assertEquals("Motivo preservado", filme.getMotivoRecomendacao());
        assertEquals("APLICADO", state.getStatus());
        verify(movieRepository).save(filme);
    }

    @Test
    void expiraAposSeisHorasSemAlterarOsDadosDoBanco() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        MovieService.SyncState state = pendingState("movie-1", "expired1", Map.of("notaPublico", 9.0));
        state.setCriadoEm(Instant.now().minus(6, ChronoUnit.HOURS).minusSeconds(1));
        state.setMessageId(77L);
        state.setMensagem("Interestelar (2014)\nNota pública: 7.0 -> 9.0");
        when(mongoTemplate.find(any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenReturn(List.of(state));
        habilitarTelegram();

        service.pollTelegram();

        assertEquals("EXPIRADO", state.getStatus());
        assertEquals(7.0, filme.getNotaPublico());
        verify(movieRepository, never()).save(any(Movie.class));
        verify(telegram).exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class));
        verify(telegram, never()).exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class));
    }

    @Test
    void naoConsultaTelegramQuandoNaoHaPendencias() {
        habilitarTelegram();

        service.pollTelegram();

        verify(telegram, never()).exchange(
                anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(Map.class));
    }

    @Test
    void ignoraCliqueDeOutroChatOuUsuario() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        MovieService.SyncState state = pendingState("movie-1", "cbid123", Map.of("notaPublico", 9.0));
        state.setMessageId(77L);
        when(mongoTemplate.find(any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenReturn(List.of(state));
        when(telegram.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(updates(10, 12345, 99999, "cbid123t")));
        habilitarTelegram();

        service.pollTelegram();

        assertEquals("PENDENTE", state.getStatus());
        assertEquals(7.0, filme.getNotaPublico());
        verify(mongoTemplate, never()).findOne(
                any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync"));
        verify(movieRepository, never()).save(any(Movie.class));
    }

    @Test
    void cliqueRepetidoAplicaPropostaUmaUnicaVez() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        filme.setNotaDivina(9.4);
        filme.setMotivoRecomendacao("reason intacto");
        MovieService.SyncState state = pendingState("movie-1", "cbid123", Map.of(
                "notaPublico", 8.6, "poster", "poster-tmdb"));
        state.setMessageId(77L);
        state.setMensagem("Interestelar (2014)\nNota pública: 7.0 -> 8.6");
        MovieService.SyncState outraPendencia = pendingState("movie-2", "other123", Map.of());
        outraPendencia.setMessageId(78L);
        when(movieRepository.findById("movie-1")).thenReturn(Optional.of(filme));
        when(mongoTemplate.find(any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenAnswer(invocation -> state.getStatus().equals("PENDENTE")
                        ? List.of(state, outraPendencia) : List.of(outraPendencia));
        when(mongoTemplate.findOne(any(Query.class), eq(MovieService.SyncState.class), eq("tmdb_sync")))
                .thenAnswer(invocation -> state.getStatus().equals("PENDENTE") ? state : null);
        when(telegram.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(updates(10, 12345, 12345, "cbid123t")));
        habilitarTelegram();

        service.pollTelegram();
        service.pollTelegram();

        assertEquals(8.6, filme.getNotaPublico());
        assertEquals("poster-tmdb", filme.getPoster());
        assertEquals(9.4, filme.getNotaDivina());
        assertEquals("reason intacto", filme.getMotivoRecomendacao());
        assertEquals("APLICADO", state.getStatus());
        verify(movieRepository, times(1)).save(filme);
    }

    @Test
    void plataformasDoBancoMantemUrlEExtrasUsamLinkUnicoDoTmdb() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        filme.setPlataformas(List.of(new Platform("Netflix", "https://banco.example/netflix")));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(null, null, null, List.of(), null, null, null,
                        List.of(new Platform("netflix", "https://tmdb.example"),
                                new Platform("Apple TV", "https://tmdb.example")),
                        "https://justwatch.example/interestelar")));

        Movie exibido = service.enriquecerComTmdb(filme);

        assertEquals("https://banco.example/netflix", exibido.getPlataformas().get(0).url());
        assertEquals(new Platform("Apple TV", "https://justwatch.example/interestelar"),
                exibido.getPlataformas().get(1));
        assertEquals(1, filme.getPlataformas().size());
        verify(movieRepository, never()).save(any(Movie.class));
    }

    @Test
    void limpaPlanosEAliasesSemDuplicarNemTrocarUrlDoBanco() {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        filme.setPlataformas(List.of(
                new Platform("Netflix", null),
                new Platform("Netflix Standard with Ads", "https://banco.example/netflix"),
                new Platform("Disney+", "https://banco.example/disney"),
                new Platform("Claro video", "https://banco.example/claro")));
        List<Platform> tmdbPlatforms = List.of(
                new Platform("Netflix Standard with Ads", "https://tmdb.example"),
                new Platform("Amazon Prime Video with Ads", "https://tmdb.example"),
                new Platform("Paramount+ Amazon Channel", "https://tmdb.example"),
                new Platform("Telecine Amazon Channel", "https://tmdb.example"),
                new Platform("Paramount Plus Premium", "https://tmdb.example"),
                new Platform("Disney Plus", "https://tmdb.example"),
                new Platform("Max", "https://tmdb.example"),
                new Platform("Prime Video", "https://tmdb.example"),
                new Platform("Apple TV Channel", "https://tmdb.example"),
                new Platform("Apple TV Store", "https://tmdb.example"),
                new Platform("Claro tv+", "https://tmdb.example"),
                new Platform("Claro video", "https://tmdb.example"));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(null, null, null, List.of(), null, null, null,
                        tmdbPlatforms, "https://justwatch.example/interestelar")));

        Movie exibido = service.enriquecerComTmdb(filme);

        assertEquals(List.of(
                "Netflix", "Disney Plus", "Claro tv+", "Amazon Prime Video", "Paramount Plus",
                "Telecine", "HBO Max", "Apple TV"),
                exibido.getPlataformas().stream().map(Platform::nome).toList());
        assertEquals("https://banco.example/netflix", exibido.getPlataformas().get(0).url());
        assertEquals("https://banco.example/disney", exibido.getPlataformas().get(1).url());
        assertEquals("https://banco.example/claro", exibido.getPlataformas().get(2).url());
        assertTrue(exibido.getPlataformas().subList(3, 8).stream()
                .allMatch(platform -> platform.url().equals("https://justwatch.example/interestelar")));
        assertEquals("Disney+", filme.getPlataformas().get(2).nome());
        assertEquals(4, filme.getPlataformas().size());
        verify(movieRepository, never()).save(any(Movie.class));
    }

    @Test
    void atualizaSomenteGenerosDoFilme() {
        Movie filme = filme("Senhor dos Anéis", 2001, 8.8, "poster-banco");
        filme.setAutor("Peter Jackson");
        filme.setSinopse("Sinopse preservada");
        filme.setMotivoRecomendacao("Motivo preservado");
        filme.setNotaDivina(9.2);
        filme.setPlataformas(List.of(new Platform("Netflix", "https://banco.example/netflix")));
        when(movieRepository.findById("movie-1")).thenReturn(Optional.of(filme));
        when(movieRepository.save(filme)).thenReturn(filme);

        Movie atualizado = service.atualizarGeneros(
                "movie-1", List.of("Fantasia", "Aventura", "Drama"));

        assertEquals(List.of("Fantasia", "Aventura", "Drama"), atualizado.getGeneros());
        assertEquals("Senhor dos Anéis", atualizado.getTitulo());
        assertEquals("Peter Jackson", atualizado.getAutor());
        assertEquals(2001, atualizado.getAnoLancamento());
        assertEquals("Sinopse preservada", atualizado.getSinopse());
        assertEquals("Motivo preservado", atualizado.getMotivoRecomendacao());
        assertEquals(9.2, atualizado.getNotaDivina());
        assertEquals(8.8, atualizado.getNotaPublico());
        assertEquals("poster-banco", atualizado.getPoster());
        assertEquals(StatusFilme.ATIVO, atualizado.getStatus());
        assertEquals(List.of(new Platform("Netflix", "https://banco.example/netflix")),
                atualizado.getPlataformas());
        verify(movieRepository).save(filme);
    }

    @Test
    void semVariaveisTelegramPreencheCamposVaziosSemCriarAprovacoes() {
        Movie filme = filme("Interestelar", 2014, 7.0, null);
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(8.0, "poster-tmdb", null, List.of(), null, null, null,
                        List.of(), null)));

        service.sincronizarCatalogo();

        assertEquals("poster-tmdb", filme.getPoster());
        assertEquals(7.0, filme.getNotaPublico());
        verify(movieRepository).save(filme);
        verify(tmdbService).buscarInfo("Interestelar", 2014);
        verify(telegram, never()).exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(Map.class));
        assertTrue(syncStates.isEmpty());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void tokenTelegramNuncaApareceEmLog(CapturedOutput output) {
        Movie filme = filme("Interestelar", 2014, 7.0, "poster-banco");
        when(movieRepository.findAll()).thenReturn(List.of(filme));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(info(8.0, null, null, List.of(), null, null, null, List.of(), null)));
        service.setTelegramBotToken("test-only-secret-token");
        service.setTelegramChatId("12345");
        when(telegram.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new IllegalStateException("test-only-secret-token"));

        service.sincronizarCatalogo();

        assertFalse(output.getOut().contains("test-only-secret-token"));
    }

    @Test
    void enriquecimentoDeExibicaoNaoSubstituiNotaNemPosterDoBanco() {
        Movie original = filme("Interestelar", 2014, 7.0, "poster-do-banco");
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(new TmdbService.TmdbInfo(8.7, "poster-do-tmdb")));

        Movie exibido = service.enriquecerComTmdb(original);

        assertNotSame(original, exibido);
        assertEquals(7.0, exibido.getNotaPublico());
        assertEquals("poster-do-banco", exibido.getPoster());
        assertEquals(7.0, original.getNotaPublico());
        assertEquals("poster-do-banco", original.getPoster());
    }

    @Test
    void filtroDeGeneroExtraIgnoraAcentosEMaiusculas() {
        Movie filme = filme("O Pálido Olho Azul", 2022, 6.8, "poster");
        filme.setGeneros(List.of("Mistério"));
        when(movieRepository.findByStatus(StatusFilme.ATIVO)).thenReturn(List.of(filme));

        List<Movie> resultado = service.filterMovies(
                new MovieSearchCriteria(List.of("mIsTeRiO"), null, null));

        assertEquals(List.of(filme), resultado);
    }

    @Test
    void aplicaOMesmoArredondamentoDeNotaParaTodosOsFilmes() {
        assertEquals("6", formatarNota(6.2));
        assertEquals("6+", formatarNota(6.5));
        assertEquals("6+", formatarNota(6.6));
        assertEquals("7", formatarNota(7.0));
    }

    private void habilitarTelegram() {
        service.setTelegramBotToken("test-only-token");
        service.setTelegramChatId("12345");
    }

    private void mockTelegramSendResponse() {
        when(telegram.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(ResponseEntity.ok(Map.of("ok", true, "result", Map.of("message_id", 2L))));
    }

    private Map<String, Object> updates(long updateId, long userId, long chatId, String data) {
        return Map.of("ok", true, "result", List.of(Map.of(
                "update_id", updateId,
                "callback_query", Map.of(
                        "id", "query-1",
                        "from", Map.of("id", userId),
                        "message", Map.of(
                                "message_id", 77L,
                                "chat", Map.of("id", chatId)),
                        "data", data))));
    }

    private MovieService.SyncState pendingState(String id, String callbackId, Map<String, Object> proposals) {
        MovieService.SyncState state = new MovieService.SyncState();
        state.setId(id);
        state.setCallbackId(callbackId);
        state.setPropostas(proposals);
        state.setStatus("PENDENTE");
        state.setCriadoEm(Instant.now());
        state.setMensagem("Interestelar (2014)");
        return state;
    }

    private TmdbService.TmdbInfo info(
            Double rating,
            String poster,
            Integer year,
            List<String> genres,
            Integer runtime,
            String director,
            String synopsis,
            List<Platform> platforms,
            String providersUrl) {
        return new TmdbService.TmdbInfo(rating, poster, year, genres, runtime, director,
                synopsis, platforms, providersUrl);
    }

    private String formatarNota(double nota) {
        Movie movie = new Movie();
        movie.setNotaPublico(nota);
        return MovieDto.fromMovie(movie).getNotaPublico();
    }

    private Movie filme(String titulo, Integer ano, Double notaPublico, String poster) {
        Movie movie = new Movie();
        movie.setId("movie-1");
        movie.setTitulo(titulo);
        movie.setAnoLancamento(ano);
        movie.setNotaPublico(notaPublico);
        movie.setPoster(poster);
        movie.setStatus(StatusFilme.ATIVO);
        movie.setGeneros(List.of("Drama"));
        movie.setPlataformas(List.of());
        return movie;
    }
}
