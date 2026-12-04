package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.config.TmdbProperties;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
public class TmdbService {

    private static final Logger log = LoggerFactory.getLogger(TmdbService.class);

    private final TmdbProperties tmdbProperties;
    private final RestTemplate restTemplate;

    private final Cache<String, Optional<Double>> tmdbCache = Caffeine.newBuilder()
            .expireAfterWrite(1, TimeUnit.HOURS)
            .maximumSize(500)
            .build();

    public TmdbService(TmdbProperties tmdbProperties, RestTemplate restTemplate) {
        this.tmdbProperties = tmdbProperties;
        this.restTemplate = restTemplate;
    }

    public Optional<Double> buscarNotaPublico(String titulo, Integer anoLancamento) {
        String apiKey = tmdbProperties.getApiKey();
        String readAccessToken = tmdbProperties.getReadAccessToken();
        if (!StringUtils.hasText(apiKey) && !StringUtils.hasText(readAccessToken)) {
            return Optional.empty();
        }
        String cacheKey = titulo + "_" + anoLancamento;
        return tmdbCache.get(cacheKey, k -> buscarNotaPublicoInterno(titulo, anoLancamento));
    }

    @SuppressWarnings("unchecked")
    private Optional<Double> buscarNotaPublicoInterno(String titulo, Integer anoLancamento) {
        try {
            UriComponentsBuilder builder = UriComponentsBuilder
                    .fromHttpUrl(tmdbProperties.getBaseUrl() + "/search/movie")
                    .queryParam("query", titulo)
                    .queryParam("language", "pt-BR");

            String readAccessToken = tmdbProperties.getReadAccessToken();
            if (StringUtils.hasText(readAccessToken)) {
                HttpHeaders headers = new HttpHeaders();
                headers.setBearerAuth(readAccessToken);
                HttpEntity<Void> entity = new HttpEntity<>(headers);
                return buscarNota(builder, anoLancamento, entity);
            }

            builder.queryParam("api_key", tmdbProperties.getApiKey());
            return buscarNota(builder, anoLancamento, new HttpEntity<>((Void) null));
        } catch (Exception e) {
            log.warn("Falha na consulta ao TMDB para o filme '{}' ({}).", titulo, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    @SuppressWarnings("unchecked")
    private Optional<Double> buscarNota(UriComponentsBuilder builder, Integer anoLancamento, HttpEntity<Void> entity) {
        if (anoLancamento != null) {
            builder.queryParam("year", anoLancamento);
        }

        ResponseEntity<Map> responseEntity = restTemplate.exchange(
                builder.build().toUriString(), HttpMethod.GET, entity, Map.class);
        Map<String, Object> response = responseEntity.getBody();

        if (response == null) {
            return Optional.empty();
        }

        List<Map<String, Object>> results = (List<Map<String, Object>>) response.get("results");
        if (results == null || results.isEmpty()) {
            return Optional.empty();
        }

        Object voteAverage = results.get(0).get("vote_average");
        if (voteAverage == null) {
            return Optional.empty();
        }

        return Optional.of(((Number) voteAverage).doubleValue());
    }
}