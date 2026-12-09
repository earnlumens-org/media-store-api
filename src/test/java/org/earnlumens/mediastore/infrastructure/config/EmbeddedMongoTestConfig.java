package org.earnlumens.mediastore.infrastructure.config;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import de.flapdoodle.reverse.TransitionWalker;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;

import java.util.UUID;

/**
 * Hermetic embedded MongoDB backing {@code @SpringBootTest} under the {@code test} profile.
 * Ensures startup index migrations and Spring Data repositories run against an isolated,
 * ephemeral local {@code mongod} without external credentials or remote connections.
 */
@Configuration(proxyBeanMethods = false)
@Profile("test")
public class EmbeddedMongoTestConfig {

    @Bean(destroyMethod = "close")
    public TransitionWalker.ReachedState<RunningMongodProcess> testEmbeddedMongod() {
        return Mongod.instance().start(Version.Main.V7_0);
    }

    @Bean(destroyMethod = "close")
    public MongoClient mongoClient(TransitionWalker.ReachedState<RunningMongodProcess> testEmbeddedMongod) {
        ServerAddress address = testEmbeddedMongod.current().getServerAddress();
        return MongoClients.create("mongodb://" + address.getHost() + ":" + address.getPort());
    }

    @Bean
    public MongoDatabaseFactory mongoDatabaseFactory(MongoClient mongoClient) {
        String dbName = "mediastore_test_" + UUID.randomUUID().toString().replace("-", "");
        return new SimpleMongoClientDatabaseFactory(mongoClient, dbName);
    }
}
