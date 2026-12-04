package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.dto.MovieSearchCriteria;
import br.com.blade.indicafilme.exception.BadRequestException;
import br.com.blade.indicafilme.exception.NotFoundException;
import br.com.blade.indicafilme.model.Movie;
import br.com.blade.indicafilme.model.StatusFilme;
import br.com.blade.indicafilme.repository.MovieRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Service
public class MovieService {

    private static final Logger log = LoggerFactory.getLogger(MovieService.class);

    private final MovieRepository movieRepository;
    private final TmdbService tmdbService;
    private final Executor tmdbEnrichmentExecutor;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public MovieService(
            MovieRepository movieRepository,
            TmdbService tmdbService,
            @Qualifier("tmdbEnrichmentExecutor") Executor tmdbEnrichmentExecutor) {
        this.movieRepository = movieRepository;
        this.tmdbService = tmdbService;
        this.tmdbEnrichmentExecutor = tmdbEnrichmentExecutor;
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
        return movieRepository.findById(id).map(this::enriquecerComTmdb);
    }

    public List<Movie> findAllActive() {
        return movieRepository.findByStatus(StatusFilme.ATIVO);
    }

    public Optional<Movie> findByTitle(String titulo) {
        return movieRepository.findByTituloIgnoreCase(titulo).map(this::enriquecerComTmdb);
    }

    public Movie enriquecerComTmdb(Movie filme) {
        Movie enriquecido = copiar(filme);
        if (filme.getTitulo() == null) {
            return enriquecido;
        }

        try {
            tmdbService.buscarInfo(filme.getTitulo(), filme.getAnoLancamento())
                    .ifPresent(info -> {
                        if (info.notaPublico() != null) {
                            enriquecido.setNotaPublico(info.notaPublico());
                        }
                        if (StringUtils.hasText(info.posterUrl())) {
                            enriquecido.setPoster(info.posterUrl());
                        }
                    });
        } catch (Exception e) {
            log.warn("Falha ao enriquecer o filme '{}' com dados do TMDB ({}).",
                    filme.getTitulo(), e.getClass().getSimpleName());
        }
        return enriquecido;
    }

    public List<Movie> enriquecerListaComTmdb(List<Movie> filmes) {
        List<CompletableFuture<Movie>> futures = filmes.stream()
                .map(filme -> CompletableFuture.supplyAsync(
                        () -> enriquecerComTmdb(filme), tmdbEnrichmentExecutor))
                .toList();
        return futures.stream().map(CompletableFuture::join).toList();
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
        copia.setGeneros(filme.getGeneros());
        copia.setDuracao(filme.getDuracao());
        copia.setAnoLancamento(filme.getAnoLancamento());
        copia.setNotaDivina(filme.getNotaDivina());
        copia.setNotaPublico(filme.getNotaPublico());
        copia.setPlataformas(filme.getPlataformas());
        return copia;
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

}
