package org.earnlumens.mediastore.support;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.event.CommandListener;
import de.flapdoodle.embed.mongo.commands.MongodArguments;
import de.flapdoodle.embed.mongo.commands.ServerAddress;
import de.flapdoodle.embed.mongo.config.Storage;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.distribution.Versions;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;
import de.flapdoodle.reverse.TransitionWalker;
import de.flapdoodle.reverse.transitions.Start;
import org.bson.Document;

import java.util.List;

/**
 * A real, ephemeral {@code mongod} running as a single-node <b>replica set</b>,
 * for tests whose subject only means something there (majority write concern,
 * the server's own uniqueness enforcement under concurrent writes).
 *
 * <p>The server version defaults to the one the rest of the suite uses (7.0).
 * {@code MEDIASTORE_TEST_MONGOD_VERSION} selects another one — {@code 8.0}, or
 * an exact release the embedded-mongo library can resolve — so the same tests
 * can be run against the major version in production without touching the
 * build. The version actually started is printed to the test report.
 */
public final class EmbeddedMongoReplicaSet implements AutoCloseable {

    public static final String VERSION_ENV = "MEDIASTORE_TEST_MONGOD_VERSION";

    private static final String REPLICA_SET = "rs0";

    private final TransitionWalker.ReachedState<RunningMongodProcess> mongod;
    private final String uri;
    private final String serverVersion;

    private EmbeddedMongoReplicaSet(TransitionWalker.ReachedState<RunningMongodProcess> mongod, String uri,
                                    String serverVersion) {
        this.mongod = mongod;
        this.uri = uri;
        this.serverVersion = serverVersion;
    }

    public static EmbeddedMongoReplicaSet start() {
        TransitionWalker.ReachedState<RunningMongodProcess> mongod = Mongod.builder()
                .mongodArguments(Start.to(MongodArguments.class).initializedWith(
                        MongodArguments.defaults()
                                .withUseNoJournal(false)
                                .withReplication(Storage.of(REPLICA_SET, 0))))
                .build()
                .start(requestedVersion());
        ServerAddress address = mongod.current().getServerAddress();
        String host = address.getHost() + ":" + address.getPort();
        String uri = "mongodb://" + host + "/?directConnection=true";
        String serverVersion;
        try (MongoClient admin = MongoClients.create(uri)) {
            admin.getDatabase("admin").runCommand(new Document("replSetInitiate",
                    new Document("_id", REPLICA_SET).append("members",
                            List.of(new Document("_id", 0).append("host", host)))));
            awaitPrimary(admin);
            serverVersion = admin.getDatabase("admin").runCommand(new Document("buildInfo", 1)).getString("version");
        } catch (RuntimeException e) {
            mongod.close();
            throw e;
        }
        // Recorded in the test report: which server the assertions were made against.
        System.out.println("[EmbeddedMongoReplicaSet] mongod " + serverVersion + ", replica set " + REPLICA_SET);
        return new EmbeddedMongoReplicaSet(mongod, uri, serverVersion);
    }

    private static de.flapdoodle.embed.process.distribution.Version requestedVersion() {
        String requested = System.getenv(VERSION_ENV);
        if (requested == null || requested.isBlank() || requested.trim().equals("7.0")) {
            return Version.Main.V7_0;
        }
        if (requested.trim().equals("8.0")) {
            return Version.Main.V8_0;
        }
        return Versions.withFeatures(de.flapdoodle.embed.process.distribution.Version.of(requested.trim()));
    }

    private static void awaitPrimary(MongoClient admin) {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            Document hello = admin.getDatabase("admin").runCommand(new Document("hello", 1));
            if (Boolean.TRUE.equals(hello.getBoolean("isWritablePrimary"))) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for the replica set primary", e);
            }
        }
        throw new IllegalStateException("The replica set did not elect a primary within 60 s");
    }

    public MongoClient newClient() {
        return MongoClients.create(uri);
    }

    /** A client that reports every command it sends, to assert on what goes over the wire. */
    public MongoClient newClient(CommandListener listener) {
        return MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(uri))
                .addCommandListener(listener)
                .build());
    }

    /** The version the server reports, e.g. {@code 7.0.17}. */
    public String serverVersion() {
        return serverVersion;
    }

    @Override
    public void close() {
        mongod.close();
    }
}
