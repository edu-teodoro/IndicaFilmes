package br.com.blade.indicafilme.config;

import org.springframework.boot.autoconfigure.mongo.MongoClientSettingsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
public class MongoPoolConfiguration {

    @Bean
    MongoClientSettingsBuilderCustomizer mongoConnectionPoolSettingsCustomizer() {
        return builder -> builder
                .applyToClusterSettings(settings ->
                        settings.serverSelectionTimeout(5, TimeUnit.SECONDS))
                .applyToSocketSettings(settings -> settings
                        .connectTimeout(5, TimeUnit.SECONDS)
                        .readTimeout(10, TimeUnit.SECONDS))
                .applyToConnectionPoolSettings(settings -> settings
                        .maxSize(5)
                        .minSize(0)
                        .maxConnectionIdleTime(60, TimeUnit.SECONDS));
    }
}
