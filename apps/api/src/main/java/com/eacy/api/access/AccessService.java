package com.eacy.api.access;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

@Service
public class AccessService {
    public enum Action { RUN_CREATE, RUN_READ, RUN_CANCEL }

    public record Grant(UUID institutionId, UUID departmentId, UUID projectId, Action action) {}
    public record CurrentAccess(UUID actorId, List<Grant> grants) {}

    private static final String ACTIVE = """
            from eacy.access_identity i join eacy.access_grant g on g.actor_id = i.actor_id
            where i.issuer = :issuer and i.subject = :subject and i.enabled and g.revoked_at is null
            """;

    private final JdbcClient jdbc;

    public AccessService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Display only. Never trust a previously returned list when making a decision. */
    @Transactional(readOnly = true)
    public CurrentAccess current() {
        record Row(UUID actorId, Grant grant) {}
        var rows = asCurrentUser("""
                select i.actor_id, g.institution_id, g.department_id, g.project_id, g.action
                """ + ACTIVE + " order by institution_id, department_id, project_id, action")
                .query((rs, index) -> new Row(rs.getObject("actor_id", UUID.class),
                        new Grant(rs.getObject("institution_id", UUID.class),
                                rs.getObject("department_id", UUID.class),
                                rs.getObject("project_id", UUID.class),
                                Action.valueOf(rs.getString("action")))))
                .list();
        if (rows.isEmpty()) throw denied();
        return new CurrentAccess(rows.getFirst().actorId(), rows.stream().map(Row::grant).toList());
    }

    /**
     * Execute a short database operation in the same transaction as its authorization.
     * The server chooses the action. Do not pass this callback to asynchronous code.
     */
    @Transactional
    public <T> T authorized(Grant required, Function<UUID, T> operation) {
        UUID actor = asCurrentUser("select i.actor_id " + ACTIVE + """
                and g.institution_id = :org and g.department_id = :dept
                and g.project_id is not distinct from :project and g.action = :action
                for share of i, g
                """)
                .param("org", required.institutionId()).param("dept", required.departmentId())
                .param("project", required.projectId()).param("action", required.action().name())
                .query(UUID.class).optional().orElseThrow(AccessService::denied);
        return operation.apply(actor);
    }

    private JdbcClient.StatementSpec asCurrentUser(String sql) {
        var principal = SecurityContextHolder.getContext().getAuthentication();
        if (!(principal instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()) {
            throw denied();
        }
        Jwt token = jwt.getToken();
        return jdbc.sql(sql).param("issuer", token.getClaimAsString("iss")).param("subject", token.getSubject());
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Access denied");
    }
}
