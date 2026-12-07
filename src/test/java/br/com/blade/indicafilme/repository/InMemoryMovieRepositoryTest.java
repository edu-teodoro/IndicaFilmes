package br.com.blade.indicafilme.repository;

import br.com.blade.indicafilme.model.Movie;
import br.com.blade.indicafilme.model.StatusFilme;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryMovieRepositoryTest {

    @Test
    void iniciaComCatalogoEPermiteCrud() {
        InMemoryMovieRepository repository = new InMemoryMovieRepository();
        long totalInicial = repository.count();

        Movie movie = new Movie();
        movie.setTitulo("Filme de teste");
        movie.setStatus(StatusFilme.ATIVO);

        Movie salvo = repository.save(movie);

        assertEquals(totalInicial + 1, repository.count());
        assertTrue(repository.findById(salvo.getId()).isPresent());

        repository.deleteById(salvo.getId());

        assertFalse(repository.findById(salvo.getId()).isPresent());
        assertEquals(totalInicial, repository.count());
    }

    @Test
    void catalogoTemMetadadosCorretosParaOPalidoOlhoAzul() {
        Movie movie = new InMemoryMovieRepository().findById("11").orElseThrow();

        assertEquals("O Pálido Olho Azul", movie.getTitulo());
        assertEquals("Scott Cooper", movie.getAutor());
        assertEquals(2022, movie.getAnoLancamento());
        assertEquals(128, movie.getDuracao());
        assertEquals(6.8, movie.getNotaPublico());
        assertTrue(movie.getPoster().endsWith("/uCV3ikPGXeHI9Jg70xHU7BVtYHO.jpg"));
    }
}
