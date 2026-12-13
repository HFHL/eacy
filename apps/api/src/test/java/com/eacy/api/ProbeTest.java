package com.eacy.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProbeTest {
    private static final String HEALTH = "/actuator/health/";
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void refusesToStartWithoutADatabase() {
        assertThatThrownBy(() -> start(""))
                .hasStackTraceContaining("DataSource");
    }

    @Test
    void onlyMinimalHealthIsPublicAndReadinessDependsOnPostgres() throws Exception {
        try (var db = TestDatabase.start(); var app = start(TestDatabase.url(db, "postgres"))) {
            int port = app.getWebServer().getPort();
            for (String name : new String[]{"liveness", "readiness"}) {
                var response = get(port, HEALTH + name);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
            }
            for (String path : new String[]{"/actuator", "/actuator/env", "/agent/runs"}) {
                assertThat(get(port, path).statusCode()).isEqualTo(404);
            }
            db.close();
            var response = get(port, HEALTH + "readiness");
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).isEqualTo("{\"status\":\"DOWN\"}");
            assertThat(get(port, HEALTH + "liveness").statusCode()).isEqualTo(200);
        }
    }

    private ServletWebServerApplicationContext start(String url) {
        return (ServletWebServerApplicationContext) TestDatabase.application(url, WebApplicationType.SERVLET);
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
