package com.eventflow.routing;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** Reads and edits routing rules. An edit bumps {@code version}, it never rewrites history. */
@Repository
public class RoutingRuleRepository {

    private static final String COLUMNS = """
            id, workspace_id, name, priority, enabled, match_source_id, match_event_type,
            match_payload::text as match_payload, target_id, version
            """;

    private final JdbcTemplate jdbc;
    private final RowMapper<RoutingRule> mapper = (rs, rowNum) -> new RoutingRule(
            rs.getObject("id", UUID.class),
            rs.getObject("workspace_id", UUID.class),
            rs.getString("name"),
            rs.getInt("priority"),
            rs.getBoolean("enabled"),
            rs.getObject("match_source_id", UUID.class),
            rs.getString("match_event_type"),
            rs.getString("match_payload"),
            rs.getObject("target_id", UUID.class),
            rs.getInt("version"));

    public RoutingRuleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Enabled rules of one workspace, in evaluation order. Both the consumer and the preview read
     * through this, which is the point: a preview computed from a wider set than the pass it
     * predicts is not a preview.
     *
     * <p>There is deliberately no unscoped variant. An "all rules" query existed here and the
     * consumer used it, so an event routed with another tenant's rules; the method was removed
     * rather than left available for the next caller to reach for.</p>
     */
    public List<RoutingRule> findActiveByWorkspace(UUID workspaceId) {
        return jdbc.query("select " + COLUMNS + " from routing_rule where workspace_id = ? and enabled"
                + " order by priority, created_at", mapper, workspaceId);
    }

    public List<RoutingRule> findByWorkspace(UUID workspaceId) {
        return jdbc.query("select " + COLUMNS + " from routing_rule where workspace_id = ?"
                + " order by priority, created_at", mapper, workspaceId);
    }

    public Optional<RoutingRule> findById(UUID workspaceId, UUID id) {
        return jdbc.query("select " + COLUMNS + " from routing_rule where workspace_id = ? and id = ?",
                mapper, workspaceId, id).stream().findFirst();
    }

    public void insert(UUID id, UUID workspaceId, String name, int priority, UUID matchSourceId,
                       String matchEventType, String matchPayload, UUID targetId) {
        jdbc.update("""
                insert into routing_rule (id, workspace_id, name, priority, match_source_id,
                                          match_event_type, match_payload, target_id)
                values (?, ?, ?, ?, ?, ?, cast(? as jsonb), ?)
                """,
                id, workspaceId, name, priority, matchSourceId, matchEventType, matchPayload, targetId);
    }

    /**
     * Edits a rule and increments its version in one statement, so a decision written concurrently
     * either sees the old version or the new one, never a mix.
     *
     * <p>Workspace-scoped: a rule id from another workspace updates nothing. The earlier unscoped
     * form let an admin edit a rule by id alone, which is the same mistake the consumer made with
     * its rule query.</p>
     *
     * @return the new version, or empty when the rule does not exist in this workspace
     */
    public Optional<Integer> update(UUID workspaceId, UUID id, String name, int priority,
                                    boolean enabled, UUID matchSourceId, String matchEventType,
                                    String matchPayload, UUID targetId) {
        List<Integer> versions = jdbc.query("""
                        update routing_rule
                        set name = ?, priority = ?, enabled = ?, match_source_id = ?,
                            match_event_type = ?, match_payload = cast(? as jsonb), target_id = ?,
                            version = version + 1, updated_at = now()
                        where id = ? and workspace_id = ?
                        returning version
                        """,
                (rs, rowNum) -> rs.getInt("version"),
                name, priority, enabled, matchSourceId, matchEventType, matchPayload, targetId,
                id, workspaceId);
        return versions.stream().findFirst();
    }
}
