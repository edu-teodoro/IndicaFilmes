package br.com.blade.indicafilme.config;

import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration
@Profile("!local")
public class MongoEnvironmentValidator {

    private final Environment environment;

    public MongoEnvironmentValidator(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void validate() {
        String uri = environment.getProperty("MONGODB_URI",
                environment.getProperty("spring.data.mongodb.uri", ""));
        String database = environment.getProperty("MONGODB_DATABASE",
                environment.getProperty("spring.data.mongodb.database", ""));

        if (uri == null || uri.isBlank()) {
            throw new IllegalStateException(
                    "MONGODB_URI não está configurada nas variáveis de ambiente da aplicação.");
        }
        if (!uri.startsWith("mongodb://") && !uri.startsWith("mongodb+srv://")) {
            throw new IllegalStateException("MONGODB_URI inválida: deve começar com mongodb:// ou mongodb+srv://.");
        }
        if (database == null || database.isBlank()) {
            throw new IllegalStateException("MONGODB_DATABASE não está configurada.");
        }
    }
}
