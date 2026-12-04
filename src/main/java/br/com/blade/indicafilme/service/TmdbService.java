package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.config.TmdbProperties;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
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

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
public class TmdbService {

    private static final Logger log = LoggerFactory.getLogger(TmdbService.class);
    private static final long SUCCESS_TTL_NANOS = TimeUnit.HOURS.toNanos(6);
    private static final long EMPTY_TTL_NANOS = TimeUnit.MINUTES.toNanos(5);

    private final TmdbProperties tmdbProperties;
    private final RestTemplate restTemplate;

    private final Cache<String, Optional<TmdbInfo>> tmdbCache = Caffeine.newBuilder()
            .expireAfter(new Expiry<String, Optional<TmdbInfo>>() {
                @Override
                public long expireAfterCreate(String key, Optional<TmdbInfo> value, long currentTime) {
                    return expiryFor(value);
                }

                @Override
                public long expireAfterUpdate(
                        String key, Optional<TmdbInfo> value, long currentTime, long currentDuration) {
                    return expiryFor(value);
                }

                @Override
                public long expireAfterRead(
                        String key, Optional<TmdbInfo> value, long currentTime, long currentDuration) {
                    return currentDuration;
                }

                private long expiryFor(Optional<TmdbInfo> value) {
                    return value.filter(info -> info.notaPublico() != null || info.posterUrl() != null)
                            .isPresent() ? SUCCESS_TTL_NANOS : EMPTY_TTL_NANOS;
                }
            })
            .maximumSize(500)
            .build();

    public TmdbService(TmdbProperties tmdbProperties, RestTemplate restTemplate) {
        this.tmdbProperties = tmdbProperties;
        this.restTemplate = restTemplate;
    }

    public Optional<TmdbInfo> buscarInfo(String titulo, Integer anoLancamento) {
        if (!StringUtils.hasText(titulo)
                || (!StringUtils.hasText(tmdbProperties.getApiKey())
                && !StringUtils.hasText(tmdbProperties.getReadAccessToken()))) {
            return Optional.empty();
        }

        String cacheKey = titulo + "_" + anoLancamento;
        return tmdbCache.get(cacheKey, key -> buscarInfoInterno(titulo, anoLancamento));
    }

    @SuppressWarnings("unchecked")
    private Optional<TmdbInfo> buscarInfoInterno(String titulo, Integer anoLancamento) {
        try {
            UriComponentsBuilder builder = UriComponentsBuilder
                    .fromHttpUrl(tmdbProperties.getBaseUrl() + "/search/movie")
                    .queryParam("query", titulo)
                    .queryParam("language", "pt-BR");

            if (anoLancamento != null) {
                builder.queryParam("year", anoLancamento);
            }

            String readAccessToken = tmdbProperties.getReadAccessToken();
            HttpEntity<Void> requestEntity;
            if (StringUtils.hasText(readAccessToken)) {
                HttpHeaders headers = new HttpHeaders();
                headers.setBearerAuth(readAccessToken);
                requestEntity = new HttpEntity<>(headers);
            } else {
                builder.queryParam("api_key", tmdbProperties.getApiKey());
                requestEntity = new HttpEntity<>((Void) null);
            }

            ResponseEntity<Map> responseEntity = restTemplate.exchange(
                    builder.build().toUriString(), HttpMethod.GET, requestEntity, Map.class);
            Map<String, Object> response = responseEntity.getBody();
            if (response == null || !(response.get("results") instanceof List<?> results) || results.isEmpty()) {
                return Optional.empty();
            }

            List<Map<String, Object>> candidates = results.stream()
                    .filter(Map.class::isInstance)
                    .map(result -> (Map<String, Object>) result)
                    .toList();
            if (candidates.isEmpty()) {
                return Optional.empty();
            }

            Map<String, Object> result = escolherResultado(candidates, titulo);
            Double notaPublico = extrairNotaPublico(result);
            String posterUrl = extrairPosterUrl(result);
            if (notaPublico == null && posterUrl == null) {
                return Optional.empty();
            }
            return Optional.of(new TmdbInfo(notaPublico, posterUrl));
        } catch (Exception e) {
            log.warn("Falha na consulta ao TMDB para o filme '{}' ({}).", titulo, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Map<String, Object> escolherResultado(List<Map<String, Object>> candidates, String titulo) {
        String tituloNormalizado = normalizarTitulo(titulo);
        return candidates.stream()
                .filter(candidate -> tituloNormalizado.equals(normalizarTitulo(candidate.get("title")))
                        || tituloNormalizado.equals(normalizarTitulo(candidate.get("original_title"))))
                .findFirst()
                .orElse(candidates.get(0));
    }

    private Double extrairNotaPublico(Map<String, Object> result) {
        Object voteAverage = result.get("vote_average");
        Object voteCount = result.get("vote_count");
        if (!(voteAverage instanceof Number average) || average.doubleValue() <= 0
                || (voteCount instanceof Number count && count.longValue() == 0)) {
            return null;
        }
        return average.doubleValue();
    }

    private String extrairPosterUrl(Map<String, Object> result) {
        Object posterPath = result.get("poster_path");
        String imageBaseUrl = tmdbProperties.getImageBaseUrl();
        if (!(posterPath instanceof String path) || !StringUtils.hasText(path)
                || !StringUtils.hasText(imageBaseUrl)) {
            return null;
        }
        String baseUrl = imageBaseUrl.replaceAll("/+$", "");
        return baseUrl + "/" + path.replaceFirst("^/+", "");
    }

    private String normalizarTitulo(Object value) {
        if (!(value instanceof String title)) {
            return "";
        }
        return Normalizer.normalize(title, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT);
    }

    public record TmdbInfo(Double notaPublico, String posterUrl) {
    }
}
