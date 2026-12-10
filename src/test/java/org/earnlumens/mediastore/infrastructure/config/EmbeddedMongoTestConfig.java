package org.earnlumens.mediastore.infrastructure.config;

import com.mongodb.ConnectionString;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import de.flapdoodle.reverse.TransitionWalker;
import org.springframework.boot.mongodb.autoconfigure.MongoConnectionDetails;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Points every {@code @SpringBootTest} context at a real, ephemeral local {@code mongod}
 * (one per application context, stopped when the context closes).
 * <p>
 * Only the connection details are replaced: the {@code MongoClient}, its settings
 * customizers ({@code MongoPoolConfig}) and the database factory are still built by the
 * production auto-configuration. Deliberately not tied to a profile, so a context test
 * can never reach a real database, whatever profile it is started with.
 */
@Configuration(proxyBeanMethods = false)
public class EmbeddedMongoTestConfig {

    @Bean(destroyMethod = "close")
    TransitionWalker.ReachedState<RunningMongodProcess> embeddedMongod() {
        return Mongod.instance().start(Version.Main.V7_0);
    }

    @Bean
    MongoConnectionDetails mongoConnectionDetails(TransitionWalker.ReachedState<RunningMongodProcess> embeddedMongod) {
        ServerAddress address = embeddedMongod.current().getServerAddress();
        ConnectionString connectionString = new ConnectionString(
                "mongodb://" + address.getHost() + ":" + address.getPort() + "/mediastore-test");
        return () -> connectionString;
    }
}
