package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.config.TmdbProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.net.SocketTimeoutException;
import java.util.List;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TmdbServiceTest {

    @Test
    void usaApiKeyV3EAConsultaDetalhadaParaRetornarNotaEPoster() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-v3-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(allOf(containsString("api_key=test-v3-key"),
                        containsString("year=1999"), containsString("language=pt-BR"))))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"results":[{"id":603,"title":"The Matrix"}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(allOf(containsString("/movie/603"),
                        containsString("api_key=test-v3-key"), containsString("append_to_response"))))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"title":"The Matrix","original_title":"The Matrix","release_date":"1999-03-30",
                        "vote_average":8.2,"vote_count":100,"poster_path":"/matrix.jpg"}
                        """, MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("The Matrix", 1999).orElseThrow();
        assertEquals(8.2, info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/matrix.jpg", info.posterUrl());
        assertEquals(1999, info.anoLancamento());
        server.verify();
    }

    @Test
    void prefereTokenV4SemEnviarChaveNaQuery() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-v3-key");
        properties.setReadAccessToken("test-v4-token");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(not(containsString("api_key="))))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        "{\"results\":[{\"id\":603,\"title\":\"The Matrix\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(allOf(containsString("/movie/603"), not(containsString("api_key=")))))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        "{\"title\":\"The Matrix\",\"release_date\":\"1999-03-30\","
                                + "\"vote_average\":8.2,\"vote_count\":10}",
                        MediaType.APPLICATION_JSON));

        assertEquals(8.2, service.buscarInfo("The Matrix", 1999).orElseThrow().notaPublico());
        server.verify();
    }

    @Test
    void devolveNotaMesmoQuandoNaoHaPoster() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=The%20Matrix")))
                .andRespond(withSuccess(
                        "{\"results\":[{\"id\":603,\"title\":\"The Matrix\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/603")))
                .andRespond(withSuccess(
                        "{\"title\":\"The Matrix\",\"vote_average\":8.2,"
                                + "\"vote_count\":10,\"poster_path\":\"\"}",
                        MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("The Matrix", null).orElseThrow();
        assertEquals(8.2, info.notaPublico());
        assertNull(info.posterUrl());
        server.verify();
    }

    @Test
    void devolvePosterMesmoQuandoNotaPublicoEInvalida() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=Interestelar")))
                .andRespond(withSuccess(
                        "{\"results\":[{\"id\":157336,\"title\":\"Interestelar\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/157336")))
                .andRespond(withSuccess(
                        "{\"title\":\"Interestelar\",\"vote_average\":0,"
                                + "\"vote_count\":10,\"poster_path\":\"/poster.jpg\"}",
                        MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("Interestelar", null).orElseThrow();
        assertNull(info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", info.posterUrl());
        server.verify();
    }

    @Test
    void ignoraNotaSemMediaPositivaOuVotos() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=Zero")))
                .andRespond(withSuccess(
                        "{\"results\":[{\"id\":1,\"title\":\"Zero\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/1")))
                .andRespond(withSuccess(
                        "{\"title\":\"Zero\",\"vote_average\":0,\"vote_count\":10}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("query=NoVotes")))
                .andRespond(withSuccess(
                        "{\"results\":[{\"id\":2,\"title\":\"NoVotes\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/2")))
                .andRespond(withSuccess(
                        "{\"title\":\"NoVotes\",\"vote_average\":8.2,\"vote_count\":0}",
                        MediaType.APPLICATION_JSON));

        assertTrue(service.buscarInfo("Zero", null).isEmpty());
        assertTrue(service.buscarInfo("NoVotes", null).isEmpty());
        server.verify();
    }

    @Test
    void escolheTituloEquivalenteIgnorandoAcentos() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=Am%C3%A9lie")))
                .andRespond(withSuccess("""
                        {"results":[
                          {"id":1,"title":"Unrelated"},
                          {"id":2,"original_title":"Amelie"}
                        ]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/2")))
                .andRespond(withSuccess("""
                        {"title":"Amélie","original_title":"Le Fabuleux Destin d'Amélie Poulain",
                        "vote_average":8.1,"vote_count":20,"poster_path":"/right.jpg"}
                        """, MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("Amélie", null).orElseThrow();
        assertEquals(8.1, info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/right.jpg", info.posterUrl());
        server.verify();
    }

    @Test
    void rejeitaTituloOuAnoDivergentesNaConsultaDeDetalhes() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=O%20P%C3%A1lido")))
                .andRespond(withSuccess("{\"results\":[{\"id\":1,\"title\":\"O Pálido Olho Azul\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/1")))
                .andRespond(withSuccess("{\"title\":\"Unrelated\",\"release_date\":\"2022-01-01\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("query=Outro%20Filme")))
                .andRespond(withSuccess("{\"results\":[{\"id\":2,\"title\":\"Outro Filme\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/2")))
                .andRespond(withSuccess(
                        "{\"title\":\"Outro Filme\",\"release_date\":\"2019-01-01\"}",
                        MediaType.APPLICATION_JSON));

        assertTrue(service.buscarInfo("O Pálido Olho Azul", 2022).isEmpty());
        assertTrue(service.buscarInfo("Outro Filme", 2022).isEmpty());
        server.verify();
    }

    @Test
    void extraiCamposIndependentesEProvedoresDoBrasil() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=Filme")))
                .andRespond(withSuccess("{\"results\":[{\"id\":10,\"title\":\"Filme\"}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(allOf(containsString("/movie/10"), containsString("append_to_response"))))
                .andRespond(withSuccess("""
                        {"title":"Filme","release_date":"2001-01-01","runtime":120,"overview":" Sinopse ",
                        "poster_path":"/poster.jpg",
                        "genres":[{"name":"Drama"},{"name":"Ação"}],
                        "credits":{"crew":[{"job":"Director","name":"Nome 1"},{"job":"Director","name":"Nome 2"}]},
                        "watch/providers":{"results":{"BR":{"link":"https://justwatch.example/filme",
                        "flatrate":[{"provider_name":"Streaming"}],
                        "rent":[{"provider_name":"Aluguel"}],"buy":[{"provider_name":"Compra"}]}}}}
                        """, MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("Filme", 2001).orElseThrow();
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", info.posterUrl());
        assertEquals(2001, info.anoLancamento());
        assertEquals(List.of("Drama", "Ação"), info.generos());
        assertEquals(120, info.duracao());
        assertEquals("Nome 1, Nome 2", info.diretor());
        assertEquals("Sinopse", info.sinopse());
        assertEquals("https://justwatch.example/filme", info.plataformasUrl());
        assertEquals(3, info.plataformas().size());
        server.verify();
    }

    @Test
    void localizaOPalidoOlhoAzulComPosterW500() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(allOf(containsString("query=O%20P%C3%A1lido%20Olho%20Azul"),
                        containsString("year=2022"), containsString("language=pt-BR"))))
                .andRespond(withSuccess("""
                        {"results":[{"id":800939,"title":"O Pálido Olho Azul",
                        "original_title":"The Pale Blue Eye"}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/movie/800939")))
                .andRespond(withSuccess("""
                        {"title":"O Pálido Olho Azul","original_title":"The Pale Blue Eye",
                        "release_date":"2022-12-22","vote_average":6.8,"vote_count":1000,
                        "poster_path":"/uCV3ikPGXeHI9Jg70xHU7BVtYHO.jpg"}
                        """, MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("O Pálido Olho Azul", 2022).orElseThrow();
        assertEquals(6.8, info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/uCV3ikPGXeHI9Jg70xHU7BVtYHO.jpg", info.posterUrl());
        server.verify();
    }

    @Test
    void falhaDoTmdbResultaEmInfoVaziaSemPropagarExcecao() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("/search/movie")))
                .andRespond(withServerError());

        assertTrue(service.buscarInfo("The Matrix", null).isEmpty());
        server.verify();
    }

    @Test
    void timeoutDoTmdbResultaEmInfoVaziaSemPropagarExcecao() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("/search/movie")))
                .andRespond(withException(new SocketTimeoutException("timeout")));

        assertTrue(service.buscarInfo("The Matrix", null).isEmpty());
        server.verify();
    }

    @Test
    void semCredenciaisNaoFazChamadaHttp() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbService service = new TmdbService(new TmdbProperties(), restTemplate);

        assertFalse(service.buscarInfo("The Matrix", null).isPresent());
        server.verify();
    }
}
