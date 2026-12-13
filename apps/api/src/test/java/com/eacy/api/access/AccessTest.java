package com.eacy.api.access;

import com.eacy.api.TestDatabase;
import com.eacy.api.access.AccessService.Grant;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static com.eacy.api.access.AccessService.Action.*;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccessTest {
    private static final String ISSUER = "https://id.example.invalid";
    private static final String AUDIENCE = "eacy-test";
    private static final String PATH = "/api/access/me";
    private final HttpClient http = HttpClient.newHttpClient();
    private final UUID actor = randomUUID();
    private final UUID other = randomUUID();
    private final UUID org = randomUUID();
    private final UUID dept = randomUUID();
    private final UUID project = randomUUID();
    private EmbeddedPostgres db;
    private ServletWebServerApplicationContext app;
    private JdbcTemplate sql;
    private KeyPair keys;
    private String bearer;

    @BeforeAll
    void start() throws Exception {
        db = TestDatabase.start();
        keys = keyPair();
        bearer = sign(claims(), keys);
        app = open(ISSUER, AUDIENCE, Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
        sql = app.getBean(JdbcTemplate.class);
    }

    private ServletWebServerApplicationContext open(String issuer, String audience, String publicKey) {
        return (ServletWebServerApplicationContext) TestDatabase.application(
                TestDatabase.url(db, "postgres"), WebApplicationType.SERVLET, issuer, audience, publicKey);
    }

    @AfterAll
    void stop() throws Exception {
        if (app != null) app.close();
        if (db != null) db.close();
    }

    private static KeyPair keyPair() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).subject("user-one")
                .claim("actorId", other.toString()).claim("scope", "admin RUN_CANCEL")
                .expirationTime(Date.from(Instant.now().plusSeconds(300)));
    }

    private static String sign(JWTClaimsSet.Builder claims, KeyPair signer) throws Exception {
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims.build());
        token.sign(new RSASSASigner(signer.getPrivate()));
        return token.serialize();
    }

    private HttpResponse<String> get(ServletWebServerApplicationContext server, String path,
                                     String token) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + path);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET()
                .header("X-Actor-Id", other.toString()).header("X-Role", "admin");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void noProviderDeniesEvenSignedTokensAndPartialConfigurationFailsStartup() throws Exception {
        try (var disabled = open("", "", "")) {
            assertThat(get(disabled, PATH, bearer).statusCode()).isEqualTo(401);
            assertThat(get(disabled, "/actuator/health/liveness", null).statusCode()).isEqualTo(200);
        }
        assertThatThrownBy(() -> {
            try (var ignored = open(ISSUER, AUDIENCE, "")) {
                fail("partial configuration accepted");
            }
        }).hasStackTraceContaining("Incomplete Eacy authentication configuration");
    }

    @Test
    void startupRejectsInvalidAndUndersizedPublicKeys() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        var weak = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
        assertThatThrownBy(() -> {
            try (var ignored = open(ISSUER, AUDIENCE, weak)) {
                fail("undersized public key accepted");
            }
        }).hasStackTraceContaining("RSA public key must be at least 2048 bits");
        assertThatThrownBy(() -> {
            try (var ignored = open(ISSUER, AUDIENCE, "AQID")) {
                fail("invalid public key accepted");
            }
        }).hasStackTraceContaining("InvalidKeySpecException");
    }

    @Test
    void missingInvalidAndMisdirectedCredentialsAreRejectedWithoutEcho() throws Exception {
        assertThat(get(app, PATH, null).statusCode()).isEqualTo(401);
        assertThat(get(app, PATH + "?access_token=" + bearer, null).statusCode()).isEqualTo(401);
        for (var invalid : List.of(
                "malformed", sign(claims(), keyPair()), sign(claims().issuer("https://other.invalid"), keys),
                sign(claims().audience("elsewhere"), keys), sign(claims().subject(" "), keys),
                sign(claims().audience(List.of()), keys), sign(claims().issuer(null), keys),
                sign(claims().subject(null), keys),
                sign(claims().expirationTime(null), keys),
                sign(claims().expirationTime(Date.from(Instant.now().minusSeconds(5))), keys),
                sign(claims().notBeforeTime(Date.from(Instant.now().plusSeconds(15))), keys))) {
            var response = get(app, PATH, invalid);
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
            assertThat(response.body()).isEmpty();
        }
    }

    private void seed() {
        sql.update("delete from eacy.access_grant");
        sql.update("delete from eacy.access_identity");
        sql.update("""
                insert into eacy.access_identity (actor_id, issuer, subject)
                values (?, ?, 'user-one'), (?, ?, 'user-two')
                """, actor, ISSUER, other, ISSUER);
        grant(actor, project, "RUN_READ");
        grant(other, project, "RUN_CANCEL");
    }

    private void grant(UUID owner, UUID projectId, String action) {
        sql.update("""
                insert into eacy.access_grant (actor_id, institution_id, department_id, project_id, action)
                values (?, ?, ?, ?, ?)
                """, owner, org, dept, projectId, action);
    }

    @Test
    void issuerIsComparedExactlyBeforeMappingTheSubject() throws Exception {
        seed();
        var different = sign(claims().issuer("HTTPS://id.example.invalid"), keys);
        assertThat(get(app, PATH, different).statusCode()).isEqualTo(401);
        assertThat(get(app, PATH, bearer).statusCode()).isEqualTo(200);
    }

    @Test
    void onlyReturnsServerMappedIdentityAndLiveGrants() throws Exception {
        seed();
        var response = get(app, PATH + "?actorId=" + other, bearer);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
        var mapper = new ObjectMapper();
        var expected = """
                {"actorId":"%s","grants":[{"institutionId":"%s","departmentId":"%s",
                  "projectId":"%s","action":"RUN_READ"}]}
                """.formatted(actor, org, dept, project);
        assertThat(mapper.readTree(response.body())).isEqualTo(mapper.readTree(expected));
        assertThat(get(app, PATH, sign(claims().subject("unmapped"), keys)).statusCode()).isEqualTo(403);
        sql.update("update eacy.access_identity set enabled = false where actor_id = ?", actor);
        assertThat(get(app, PATH, bearer).statusCode()).isEqualTo(403);
        assertThat(get(app, PATH, sign(claims().subject("user-two"), keys)).statusCode()).isEqualTo(200);
    }

    @Test
    void revocationAffectsTheNextRequestUsingTheSameToken() throws Exception {
        seed();
        grant(actor, null, "RUN_CREATE");
        assertThat(get(app, PATH, bearer).body()).contains("RUN_CREATE", "RUN_READ");
        sql.update("update eacy.access_grant set revoked_at = now() where project_id is null");
        assertThat(get(app, PATH, bearer).body()).contains("RUN_READ").doesNotContain("RUN_CREATE");
        sql.update("update eacy.access_grant set revoked_at = now() where actor_id = ?", actor);
        var denied = get(app, PATH, bearer);
        assertThat(denied.statusCode()).isEqualTo(403);
        assertThat(denied.body()).isEmpty();
    }

    @Test
    void authorizationIsExactPerActionAndCheckedAgainEvenInTheSameSecurityContext() {
        seed();
        var policy = app.getBean(AccessService.class);
        var read = new Grant(org, dept, project, RUN_READ);
        assertThatThrownBy(() -> policy.authorized(read, id -> fail("anonymous operation ran")))
                .isInstanceOf(AccessDeniedException.class);
        authenticate();
        UUID resolved = policy.authorized(read, id -> id);
        assertThat(resolved).isEqualTo(actor);
        grant(actor, null, "RUN_CREATE");
        for (var denied : List.of(
                new Grant(randomUUID(), dept, project, RUN_READ),
                new Grant(org, randomUUID(), project, RUN_READ),
                new Grant(org, dept, randomUUID(), RUN_READ),
                new Grant(org, dept, null, RUN_READ),
                new Grant(org, dept, project, RUN_CREATE),
                new Grant(org, dept, project, RUN_CANCEL))) {
            assertThatThrownBy(() -> policy.authorized(denied, id -> fail("unauthorized operation ran")))
                    .isInstanceOf(AccessDeniedException.class);
        }
        sql.update("update eacy.access_grant set revoked_at = now() where actor_id = ?", actor);
        assertThatThrownBy(() -> policy.authorized(read, id -> fail("revoked operation ran")))
                .isInstanceOf(AccessDeniedException.class);
    }

    private void authenticate() {
        var jwt = app.getBean(JwtDecoder.class).decode(bearer);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
        SecurityContextHolder.setContext(context);
    }

    @AfterEach
    void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void grantAndIdentityStayLockedUntilTheBusinessTransactionEnds() throws Exception {
        seed();
        authenticate();
        var policy = app.getBean(AccessService.class);
        var read = new Grant(org, dept, project, RUN_READ);
        try (var connection = db.getPostgresDatabase().getConnection();
             var statement = connection.createStatement()) {
            for (var table : List.of("access_grant", "access_identity")) {
                var query = "select 1 from eacy." + table + " where actor_id = '" + actor + "' for update nowait";
                policy.authorized(read, id -> {
                    assertThatThrownBy(() -> statement.execute(query))
                            .isInstanceOfSatisfying(SQLException.class,
                                    error -> assertThat(error.getSQLState()).isEqualTo("55P03"));
                    return id;
                });
                assertThat(statement.execute(query)).isTrue();
            }
        }
    }

    @Test
    void deniedOperationCannotWriteAndAnAuthorizedFailureRollsBack() {
        seed();
        authenticate();
        var policy = app.getBean(AccessService.class);
        sql.execute("create table synthetic_operation (actor_id uuid)");
        var create = new Grant(org, dept, null, RUN_CREATE);
        assertThatThrownBy(() -> policy.authorized(create, id ->
                sql.update("insert into synthetic_operation values (?)", id)))
                .isInstanceOf(AccessDeniedException.class);
        grant(actor, null, "RUN_CREATE");
        assertThatThrownBy(() -> policy.authorized(create, id -> {
            sql.update("insert into synthetic_operation values (?)", id);
            throw new IllegalStateException("Simulated failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(sql.queryForObject("select count(*) from synthetic_operation", Integer.class)).isZero();
    }

    @Test
    void onlyWhiteListedReadRoutesAreAvailable() throws Exception {
        seed();
        for (String path : List.of("/agent/runs", "/actuator/env", "/api/access/grants")) {
            assertThat(get(app, path, bearer).statusCode()).isEqualTo(404);
        }
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + PATH))
                .header("Authorization", "Bearer " + bearer).POST(HttpRequest.BodyPublishers.noBody()).build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }

    @Test
    void v1UpgradePreservesExistingDataAndRestoredCopyHasNoImplicitGrants() {
        var admin = new JdbcTemplate(db.getPostgresDatabase());
        admin.execute("create database before_access");
        var source = db.getDatabase("postgres", "before_access");
        Flyway.configure().dataSource(source).defaultSchema("eacy").target("1").load().migrate();
        var id = randomUUID();
        var v1 = new JdbcTemplate(source);
        v1.update("""
                insert into eacy.task_run
                    (id, institution_id, department_id, actor_id, project_id, request_key, input_digest)
                values (?, ?, ?, ?, ?, ?, ?)
                """, id, org, dept, actor, project, randomUUID(), "b4".repeat(32));
        v1.update("insert into eacy.task_event (run_id, version, status) values (?, 1, 'QUEUED')", id);
        admin.execute("create database restore_access template before_access");
        for (var name : List.of("before_access", "restore_access")) {
            var database = db.getDatabase("postgres", name);
            var result = Flyway.configure().dataSource(database).defaultSchema("eacy").target("2").load().migrate();
            assertThat(result.migrationsExecuted).isEqualTo(1);
            var migrated = new JdbcTemplate(database);
            assertThat(migrated.queryForObject("select status from eacy.task_event where run_id = ?",
                    String.class, id)).isEqualTo("QUEUED");
            assertThat(migrated.queryForObject("select count(*) from eacy.access_identity", Integer.class)).isZero();
            assertThat(migrated.queryForObject("select count(*) from eacy.access_grant", Integer.class)).isZero();
        }
    }
}
