package br.com.blade.indicafilme.service;

import br.com.blade.indicafilme.config.TmdbProperties;
import br.com.blade.indicafilme.model.Platform;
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
import java.util.LinkedHashMap;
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
                    return value.filter(TmdbInfo::hasData).isPresent()
                            ? SUCCESS_TTL_NANOS : EMPTY_TTL_NANOS;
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

        String cacheKey = normalizarTitulo(titulo) + "_" + anoLancamento;
        return tmdbCache.get(cacheKey, key -> buscarInfoInterno(titulo, anoLancamento));
    }

    @SuppressWarnings("unchecked")
    private Optional<TmdbInfo> buscarInfoInterno(String titulo, Integer anoLancamento) {
        try {
            UriComponentsBuilder searchBuilder = UriComponentsBuilder
                    .fromHttpUrl(tmdbProperties.getBaseUrl() + "/search/movie")
                    .queryParam("query", titulo)
                    .queryParam("language", "pt-BR");

            if (anoLancamento != null) {
                searchBuilder.queryParam("year", anoLancamento);
            }

            HttpEntity<Void> searchRequest = criarRequestEntity(searchBuilder);
            ResponseEntity<Map> searchResponse = restTemplate.exchange(
                    searchBuilder.build().encode().toUri(), HttpMethod.GET, searchRequest, Map.class);
            Map<String, Object> response = searchResponse.getBody();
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
            Object movieId = result.get("id");
            if (!(movieId instanceof Number id)) {
                log.warn("Resultado do TMDB sem id para o filme '{}'; sincronização ignorada.", titulo);
                return Optional.empty();
            }

            UriComponentsBuilder detailsBuilder = UriComponentsBuilder
                    .fromHttpUrl(tmdbProperties.getBaseUrl() + "/movie/" + id.longValue())
                    .queryParam("language", "pt-BR")
                    .queryParam("append_to_response", "credits,watch/providers");
            HttpEntity<Void> detailsRequest = criarRequestEntity(detailsBuilder);
            ResponseEntity<Map> detailsResponse = restTemplate.exchange(
                    detailsBuilder.build().encode().toUri(), HttpMethod.GET, detailsRequest, Map.class);
            Map<String, Object> details = detailsResponse.getBody();
            if (details == null || !validarCorrespondencia(details, titulo, anoLancamento)) {
                return Optional.empty();
            }

            ProviderData providers = extrairPlataformas(details.get("watch/providers"));
            TmdbInfo info = new TmdbInfo(
                    extrairNotaPublico(details),
                    extrairPosterUrl(details),
                    extrairAno(details.get("release_date")),
                    extrairGeneros(details.get("genres")),
                    extrairDuracao(details.get("runtime")),
                    extrairDiretor(details.get("credits")),
                    extrairTexto(details.get("overview")),
                    providers.plataformas(),
                    providers.link());
            return info.hasData() ? Optional.of(info) : Optional.empty();
        } catch (Exception e) {
            log.warn("Falha na consulta ao TMDB para o filme '{}' ({}).",
                    titulo, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private HttpEntity<Void> criarRequestEntity(UriComponentsBuilder builder) {
        String readAccessToken = tmdbProperties.getReadAccessToken();
        if (StringUtils.hasText(readAccessToken)) {
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(readAccessToken);
            return new HttpEntity<>(headers);
        }

        builder.queryParam("api_key", tmdbProperties.getApiKey());
        return new HttpEntity<>((Void) null);
    }

    private boolean validarCorrespondencia(
            Map<String, Object> details, String tituloBanco, Integer anoBanco) {
        String tituloOriginal = normalizarTitulo(details.get("original_title"));
        String tituloLocalizado = normalizarTitulo(details.get("title"));
        String tituloEsperado = normalizarTitulo(tituloBanco);
        if (!tituloEsperado.equals(tituloOriginal) && !tituloEsperado.equals(tituloLocalizado)) {
            log.warn("TMDB ignorado para '{}': título divergente.", tituloBanco);
            return false;
        }

        if (anoBanco != null) {
            Integer anoTmdb = extrairAno(details.get("release_date"));
            if (anoTmdb == null || Math.abs(anoBanco - anoTmdb) > 1) {
                log.warn("TMDB ignorado para '{}': ano divergente (banco={}, TMDB={}).",
                        tituloBanco, anoBanco, anoTmdb);
                return false;
            }
        }
        return true;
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
        Object averageValue = result.get("vote_average");
        Object countValue = result.get("vote_count");
        if (!(averageValue instanceof Number average) || average.doubleValue() <= 0
                || !(countValue instanceof Number count) || count.longValue() <= 0) {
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

    private Integer extrairAno(Object releaseDate) {
        if (!(releaseDate instanceof String date) || date.length() < 4) {
            return null;
        }
        try {
            int year = Integer.parseInt(date.substring(0, 4));
            return year > 0 ? year : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private List<String> extrairGeneros(Object genresValue) {
        if (!(genresValue instanceof List<?> genres)) {
            return List.of();
        }
        return genres.stream()
                .filter(Map.class::isInstance)
                .map(Map.class::cast)
                .map(genre -> genre.get("name"))
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .toList();
    }

    private Integer extrairDuracao(Object runtimeValue) {
        return runtimeValue instanceof Number runtime && runtime.intValue() > 0
                ? runtime.intValue() : null;
    }

    private String extrairDiretor(Object creditsValue) {
        if (!(creditsValue instanceof Map<?, ?> credits)
                || !(credits.get("crew") instanceof List<?> crew)) {
            return null;
        }

        LinkedHashMap<String, String> directors = new LinkedHashMap<>();
        for (Object member : crew) {
            if (member instanceof Map<?, ?> person
                    && "Director".equals(person.get("job"))
                    && person.get("name") instanceof String name
                    && StringUtils.hasText(name)) {
                directors.putIfAbsent(normalizarTitulo(name), name.trim());
            }
        }
        return directors.isEmpty() ? null : String.join(", ", directors.values());
    }

    private String extrairTexto(Object value) {
        return value instanceof String text && StringUtils.hasText(text) ? text.trim() : null;
    }

    private ProviderData extrairPlataformas(Object watchProvidersValue) {
        if (!(watchProvidersValue instanceof Map<?, ?> watchProviders)
                || !(watchProviders.get("results") instanceof Map<?, ?> regions)
                || !(regions.get("BR") instanceof Map<?, ?> brazil)) {
            return ProviderData.empty();
        }

        String link = extrairTexto(brazil.get("link"));
        LinkedHashMap<String, Platform> providers = new LinkedHashMap<>();
        for (String category : List.of("flatrate", "rent", "buy")) {
            if (!(brazil.get(category) instanceof List<?> entries)) {
                continue;
            }
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> provider
                        && provider.get("provider_name") instanceof String name
                        && StringUtils.hasText(name)) {
                    providers.putIfAbsent(normalizarTitulo(name), new Platform(name.trim(), link));
                }
            }
        }
        return new ProviderData(List.copyOf(providers.values()), link);
    }

    private String normalizarTitulo(Object value) {
        if (!(value instanceof String title)) {
            return "";
        }
        return Normalizer.normalize(title.trim().replaceAll("\\s+", " "), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT);
    }

    private record ProviderData(List<Platform> plataformas, String link) {
        private static ProviderData empty() {
            return new ProviderData(List.of(), null);
        }
    }

    public record TmdbInfo(
            Double notaPublico,
            String posterUrl,
            Integer anoLancamento,
            List<String> generos,
            Integer duracao,
            String diretor,
            String sinopse,
            List<Platform> plataformas,
            String plataformasUrl) {

        public TmdbInfo {
            generos = generos == null ? List.of() : List.copyOf(generos);
            plataformas = plataformas == null ? List.of() : List.copyOf(plataformas);
        }

        public TmdbInfo(Double notaPublico, String posterUrl) {
            this(notaPublico, posterUrl, null, List.of(), null, null, null, List.of(), null);
        }

        private boolean hasData() {
            return notaPublico != null || posterUrl != null || anoLancamento != null
                    || !generos.isEmpty() || duracao != null || sinopse != null
                    || StringUtils.hasText(diretor) || !plataformas.isEmpty()
                    || StringUtils.hasText(plataformasUrl);
        }
    }
}
