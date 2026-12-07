package br.com.blade.indicafilme;

import br.com.blade.indicafilme.exception.ApiError;
import br.com.blade.indicafilme.exception.GlobalExceptionHandler;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "springdoc.api-docs.enabled=false",
        "springdoc.swagger-ui.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class StaticResourceNotFoundTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void returnsApiErrorWithNotFoundForMissingApiDocsResource() throws Exception {
        mockMvc.perform(get("/api-docs"))
                .andExpect(status().isNotFound())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().contentTypeCompatibleWith("application/json"));
    }

    @Test
    void cardImageIsServedAsPublicStaticResource() throws Exception {
        mockMvc.perform(get("/image/indica-filmes-card.png"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().contentTypeCompatibleWith("image/png"));
    }

    @Test
    void resourceNotFoundHandlerKeepsApiErrorBody() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api-docs");
        var response = new GlobalExceptionHandler().handleStaticResourceNotFound(
                new NoResourceFoundException(HttpMethod.GET, "/api-docs"), request);

        assertEquals(404, response.getStatusCode().value());
        assertInstanceOf(ApiError.class, response.getBody());
    }
}
