package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.config.TmdbProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

class TmdbServiceTest {

    @Test
    void usaApiKeyV3ComoParametroDeConsulta() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        TmdbProperties properties = new TmdbProperties();
        properties.setApiKey("test-v3-key");
        TmdbService service = new TmdbService(properties, restTemplate);

        server.expect(requestTo(containsString("api_key=test-v3-key")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"results\":[{\"vote_average\":8.2}]}",
                        MediaType.APPLICATION_JSON));

        assertEquals(8.2, service.buscarNotaPublico("The Matrix", 1999).orElseThrow());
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
                .andRespond(withSuccess("{\"results\":[{\"vote_average\":8.2}]}",
                        MediaType.APPLICATION_JSON));

        assertEquals(8.2, service.buscarNotaPublico("The Matrix", 1999).orElseThrow());
        server.verify();
    }
}
