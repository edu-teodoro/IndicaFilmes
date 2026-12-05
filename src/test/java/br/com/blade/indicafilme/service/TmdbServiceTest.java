package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.config.TmdbProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.net.SocketTimeoutException;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TmdbServiceTest {

    @Test
    void usaApiKeyV3ComoParametroDeConsultaERetornaNotaEPoster() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-v3-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(allOf(
                        containsString("api_key=test-v3-key"),
                        containsString("year=1999"),
                        containsString("language=pt-BR"))))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"results":[{"title":"The Matrix","vote_average":8.2,"vote_count":100,
                        "poster_path":"/matrix.jpg"}]}
                        """, MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("The Matrix", 1999).orElseThrow();
        assertEquals(8.2, info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/matrix.jpg", info.posterUrl());
        server.verify();
    }

    @Test
    void prefereTokenV4EEnviaBearer() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-v3-key");
        properties.setReadAccessToken("test-v4-token");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(not(containsString("api_key="))))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-v4-token"))
                .andRespond(withSuccess(
                        "{\"results\":[{\"vote_average\":8.2,\"vote_count\":10}]}",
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
                        "{\"results\":[{\"title\":\"The Matrix\",\"vote_average\":8.2,"
                                + "\"vote_count\":10,\"poster_path\":\"\"}]}",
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
                        "{\"results\":[{\"title\":\"Interestelar\",\"vote_average\":0,"
                                + "\"vote_count\":10,\"poster_path\":\"/poster.jpg\"}]}",
                        MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("Interestelar", null).orElseThrow();
        assertNull(info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", info.posterUrl());
        server.verify();
    }

    @Test
    void ignoraNotaQuandoMediaOuQuantidadeDeVotosSaoInvalidos() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=Zero")))
                .andRespond(withSuccess(
                        "{\"results\":[{\"title\":\"Zero\",\"vote_average\":0,\"vote_count\":10}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("query=NoVotes")))
                .andRespond(withSuccess(
                        "{\"results\":[{\"title\":\"NoVotes\",\"vote_average\":8.2,\"vote_count\":0}]}",
                        MediaType.APPLICATION_JSON));

        assertTrue(service.buscarInfo("Zero", null).isEmpty());
        assertTrue(service.buscarInfo("NoVotes", null).isEmpty());
        server.verify();
    }

    @Test
    void prefereResultadoComTituloEquivalenteIgnorandoAcentos() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("query=Am%C3%A9lie")))
                .andRespond(withSuccess("""
                        {"results":[
                          {"title":"Unrelated","vote_average":2.0,"vote_count":5,"poster_path":"/wrong.jpg"},
                          {"original_title":"Amelie","vote_average":8.1,"vote_count":20,"poster_path":"/right.jpg"}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("Amélie", null).orElseThrow();
        assertEquals(8.1, info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/right.jpg", info.posterUrl());
        server.verify();
    }

    @Test
    void localizaOPalidoOlhoAzulComTituloLocalizadoEAnoCorreto() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(allOf(
                        containsString("query=O%20P%C3%A1lido%20Olho%20Azul"),
                        containsString("year=2022"),
                        containsString("language=pt-BR"))))
                .andRespond(withSuccess("""
                        {"results":[{"title":"O Pálido Olho Azul","original_title":"The Pale Blue Eye",
                        "vote_average":6.8,"vote_count":1000,
                        "poster_path":"/x98eB1JokifNYRcgyxyMf4TQbsO.jpg"}]}
                        """, MediaType.APPLICATION_JSON));

        TmdbService.TmdbInfo info = service.buscarInfo("O Pálido Olho Azul", 2022).orElseThrow();
        assertEquals(6.8, info.notaPublico());
        assertEquals("https://image.tmdb.org/t/p/w500/x98eB1JokifNYRcgyxyMf4TQbsO.jpg", info.posterUrl());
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
