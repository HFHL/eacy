package com.eacy.api;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;

public final class TestDatabase {
    private TestDatabase() {}

    public static EmbeddedPostgres start() throws IOException {
        return EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", "127.0.0.1")
                .setServerConfig("synchronous_commit", "on")
                .start();
    }

    public static ConfigurableApplicationContext application(String url, WebApplicationType type) {
        return application(url, type, "", "", "");
    }

    public static ConfigurableApplicationContext application(String url, WebApplicationType type,
                                                              String issuer, String audience, String publicKey) {
        // Hikari binds after the primary DataSource. Pin both as well as Flyway to the test cluster.
        return new SpringApplicationBuilder(EacyApplication.class).web(type)
                .run("--server.port=0", "--server.address=127.0.0.1",
                        "--eacy.worker.lease-seconds=6", "--eacy.worker.timeout-seconds=900",
                        "--eacy.auth.issuer=" + issuer, "--eacy.auth.audience=" + audience,
                        "--eacy.auth.public-key=" + publicKey,
                        "--spring.datasource.url=" + url, "--spring.datasource.username=postgres",
                        "--spring.datasource.password=", "--spring.datasource.hikari.connection-timeout=1000",
                        "--spring.datasource.hikari.jdbc-url=" + url,
                        "--spring.datasource.hikari.username=postgres", "--spring.datasource.hikari.password=",
                        "--spring.flyway.url=" + url, "--spring.flyway.user=postgres",
                        "--spring.flyway.password=", "--logging.level.root=ERROR");
    }

    public static String url(EmbeddedPostgres db, String name) {
        return "jdbc:postgresql://127.0.0.1:" + db.getPort() + "/" + name;
    }
}
