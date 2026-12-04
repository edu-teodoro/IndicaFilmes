package br.com.blade.indicafilme.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MongoEnvironmentValidatorTest {

    @Test
    void rejeitaUriAusente() {
        MongoEnvironmentValidator validator = new MongoEnvironmentValidator(new MockEnvironment());

        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void rejeitaUriSemPrefixoMongo() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("MONGODB_URI", "https://cluster.mongodb.net")
                .withProperty("MONGODB_DATABASE", "indica-filmes");
        MongoEnvironmentValidator validator = new MongoEnvironmentValidator(environment);

        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void rejeitaBancoAusente() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("MONGODB_URI", "mongodb+srv://cluster.mongodb.net/");
        MongoEnvironmentValidator validator = new MongoEnvironmentValidator(environment);

        assertThrows(IllegalStateException.class, validator::validate);
    }

    @Test
    void aceitaUriAtlasComBancoConfigurado() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("MONGODB_URI", "mongodb+srv://cluster.mongodb.net/")
                .withProperty("MONGODB_DATABASE", "indica-filmes");
        MongoEnvironmentValidator validator = new MongoEnvironmentValidator(environment);

        assertDoesNotThrow(validator::validate);
    }
}
