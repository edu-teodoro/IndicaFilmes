package br.com.blade.indicafilme.config;

import com.mongodb.MongoClientSettings;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MongoPoolConfigurationTest {

    @Test
    void appliesConnectionTimeoutsAndPoolLimits() {
        MongoClientSettings.Builder builder = MongoClientSettings.builder();
        new MongoPoolConfiguration().mongoConnectionPoolSettingsCustomizer().customize(builder);
        MongoClientSettings settings = builder.build();

        assertEquals(5_000, settings.getClusterSettings().getServerSelectionTimeout(TimeUnit.MILLISECONDS));
        assertEquals(5_000, settings.getSocketSettings().getConnectTimeout(TimeUnit.MILLISECONDS));
        assertEquals(10_000, settings.getSocketSettings().getReadTimeout(TimeUnit.MILLISECONDS));
        assertEquals(60_000, settings.getConnectionPoolSettings().getMaxConnectionIdleTime(TimeUnit.MILLISECONDS));
        assertEquals(5, settings.getConnectionPoolSettings().getMaxSize());
        assertEquals(0, settings.getConnectionPoolSettings().getMinSize());
    }
}
