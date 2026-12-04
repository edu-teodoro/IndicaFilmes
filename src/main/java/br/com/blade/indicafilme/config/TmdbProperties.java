package br.com.blade.indicafilme.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "tmdb")
public class TmdbProperties {

    private String apiKey;
    private String readAccessToken;
    private String baseUrl = "https://api.themoviedb.org/3";

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }

    public String getReadAccessToken() { return readAccessToken; }
    public void setReadAccessToken(String readAccessToken) { this.readAccessToken = readAccessToken; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
}
