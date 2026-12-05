package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.dto.MovieDto;
import br.com.blade.indicafilme.model.Movie;
import br.com.blade.indicafilme.model.StatusFilme;
import br.com.blade.indicafilme.repository.MovieRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MovieServiceTest {

    private MovieRepository movieRepository;
    private TmdbService tmdbService;
    private ExecutorService executor;
    private MovieService service;

    @BeforeEach
    void setUp() {
        movieRepository = mock(MovieRepository.class);
        tmdbService = mock(TmdbService.class);
        executor = Executors.newFixedThreadPool(3);
        service = new MovieService(movieRepository, tmdbService, executor);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Test
    void dadosDoTmdbSubstituemNotaEPosterSemAlterarFilmeOriginal() {
        Movie original = filme("Interestelar", 7.0, "poster-do-banco");
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(new TmdbService.TmdbInfo(8.7, "poster-do-tmdb")));

        Movie enriquecido = service.enriquecerComTmdb(original);

        assertNotSame(original, enriquecido);
        assertEquals(8.7, enriquecido.getNotaPublico());
        assertEquals("poster-do-tmdb", enriquecido.getPoster());
        assertEquals(7.0, original.getNotaPublico());
        assertEquals("poster-do-banco", original.getPoster());
    }

    @Test
    void camposAusentesNoTmdbMantemValoresDoBanco() {
        Movie original = filme("Interestelar", 7.0, "poster-do-banco");
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(new TmdbService.TmdbInfo(8.7, null)));

        Movie enriquecido = service.enriquecerComTmdb(original);

        assertEquals(8.7, enriquecido.getNotaPublico());
        assertEquals("poster-do-banco", enriquecido.getPoster());
        assertEquals(7.0, original.getNotaPublico());
    }

    @Test
    void erroDoTmdbMantemDadosDoBanco() {
        Movie original = filme("Interestelar", 7.0, "poster-do-banco");
        when(tmdbService.buscarInfo("Interestelar", 2014)).thenThrow(new IllegalStateException("offline"));

        Movie enriquecido = service.enriquecerComTmdb(original);

        assertEquals(7.0, enriquecido.getNotaPublico());
        assertEquals("poster-do-banco", enriquecido.getPoster());
        assertNotSame(original, enriquecido);
    }

    @Test
    void listaEnriqueceVariasCopiasSemModificarInstanciasDoRepositorio() {
        Movie primeiro = filme("Filme 1", 6.0, "poster-banco-1");
        Movie segundo = filme("Filme 2", 7.0, "poster-banco-2");
        Movie terceiro = filme("Filme 3", 8.0, "poster-banco-3");
        List<Movie> originais = List.of(primeiro, segundo, terceiro);
        CountDownLatch chamadasIniciadas = new CountDownLatch(3);
        AtomicInteger chamadasAtivas = new AtomicInteger();
        AtomicInteger maximoChamadasAtivas = new AtomicInteger();
        when(tmdbService.buscarInfo(anyString(), anyInt())).thenAnswer(invocation -> {
            int ativas = chamadasAtivas.incrementAndGet();
            maximoChamadasAtivas.accumulateAndGet(ativas, Math::max);
            chamadasIniciadas.countDown();
            try {
                assertTrue(chamadasIniciadas.await(2, TimeUnit.SECONDS));
                return Optional.of(new TmdbService.TmdbInfo(9.0, "poster-tmdb"));
            } finally {
                chamadasAtivas.decrementAndGet();
            }
        });

        List<Movie> resultado = service.enriquecerListaComTmdb(originais);

        assertEquals(3, resultado.size());
        assertTrue(resultado.stream().allMatch(movie -> movie.getNotaPublico() == 9.0));
        assertTrue(resultado.stream().allMatch(movie -> movie.getPoster().equals("poster-tmdb")));
        assertNotSame(primeiro, resultado.get(0));
        assertNotSame(segundo, resultado.get(1));
        assertNotSame(terceiro, resultado.get(2));
        assertEquals(List.of(6.0, 7.0, 8.0), originais.stream().map(Movie::getNotaPublico).toList());
        assertEquals(List.of("poster-banco-1", "poster-banco-2", "poster-banco-3"),
                originais.stream().map(Movie::getPoster).toList());
        assertTrue(maximoChamadasAtivas.get() > 1);
    }

    @Test
    void buscaPorTituloEnriqueceOFilme() {
        Movie original = filme("Interestelar", 7.0, "poster-do-banco");
        when(movieRepository.findByTituloIgnoreCase("Interestelar")).thenReturn(Optional.of(original));
        when(tmdbService.buscarInfo("Interestelar", 2014))
                .thenReturn(Optional.of(new TmdbService.TmdbInfo(8.7, null)));

        Movie encontrado = service.findByTitle("Interestelar").orElseThrow();

        assertNotSame(original, encontrado);
        assertEquals(8.7, encontrado.getNotaPublico());
        assertSame(original, movieRepository.findByTituloIgnoreCase("Interestelar").orElseThrow());
        assertEquals(StatusFilme.ATIVO, encontrado.getStatus());
    }

    @Test
    void aplicaOMesmoArredondamentoDeNotaParaTodosOsFilmes() {
        assertEquals("6", formatarNota(6.2));
        assertEquals("6+", formatarNota(6.5));
        assertEquals("6+", formatarNota(6.6));
        assertEquals("7", formatarNota(7.0));
    }

    private String formatarNota(double nota) {
        Movie movie = new Movie();
        movie.setNotaPublico(nota);
        return MovieDto.fromMovie(movie).getNotaPublico();
    }

    private Movie filme(String titulo, Double notaPublico, String poster) {
        Movie movie = new Movie();
        movie.setTitulo(titulo);
        movie.setAnoLancamento(2014);
        movie.setNotaPublico(notaPublico);
        movie.setPoster(poster);
        movie.setStatus(StatusFilme.ATIVO);
        return movie;
    }
}
