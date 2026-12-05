package com.eventflow.source;

import com.eventflow.security.SecretCipher;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes sources. Deliberately uncached: the design note says a cache is added when the
 * profile shows the configuration read is hot, not before.
 */
@Repository
public class EventSourceRepository {

    private static final String COLUMNS = """
            id, workspace_id, source_key, name, adapter, signing_secret_ciphertext,
            timestamp_tolerance_seconds, dedup_window_hours, max_payload_bytes, enabled
            """;

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final RowMapper<EventSource> mapper;

    public EventSourceRepository(JdbcTemplate jdbc, SecretCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        // Built after the cipher is assigned: a field initialiser would run before it and decrypt
        // with a null cipher.
        this.mapper = (rs, rowNum) -> new EventSource(
                rs.getObject("id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getString("source_key"),
                rs.getString("name"),
                SourceAdapter.valueOf(rs.getString("adapter")),
                cipher.decrypt(rs.getString("signing_secret_ciphertext")),
                rs.getInt("timestamp_tolerance_seconds"),
                rs.getInt("dedup_window_hours"),
                rs.getInt("max_payload_bytes"),
                rs.getBoolean("enabled"));
    }

    public Optional<EventSource> findByKey(String sourceKey) {
        List<EventSource> found = jdbc.query(
                "select " + COLUMNS + " from event_source where source_key = ?", mapper, sourceKey);
        return found.stream().findFirst();
    }

    public List<EventSource> findAll() {
        return jdbc.query("select " + COLUMNS + " from event_source order by source_key", mapper);
    }

    /** Sources a workspace owns. The management API never calls {@link #findAll()}. */
    public List<EventSource> findByWorkspace(UUID workspaceId) {
        return jdbc.query("select " + COLUMNS + " from event_source where workspace_id = ? order by source_key",
                mapper, workspaceId);
    }

    public boolean existsByKey(String sourceKey) {
        Boolean exists = jdbc.queryForObject(
                "select exists (select 1 from event_source where source_key = ?)", Boolean.class, sourceKey);
        return Boolean.TRUE.equals(exists);
    }

    public void insert(EventSource source) {
        jdbc.update("""
                insert into event_source (id, workspace_id, source_key, name, adapter,
                                           signing_secret_ciphertext, timestamp_tolerance_seconds,
                                           dedup_window_hours, max_payload_bytes, enabled)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                source.id(),
                source.workspaceId(),
                source.key(),
                source.name(),
                source.adapter().name(),
                cipher.encrypt(source.signingSecret()),
                source.timestampToleranceSeconds(),
                source.dedupWindowHours(),
                source.maxPayloadBytes(),
                source.enabled());
    }

    public void insertWorkspace(UUID id, String slug, String name) {
        jdbc.update("insert into workspace (id, slug, name) values (?, ?, ?) on conflict (slug) do nothing",
                id, slug, name);
    }

    public Optional<UUID> findWorkspaceBySlug(String slug) {
        List<UUID> ids = jdbc.query("select id from workspace where slug = ?",
                (rs, rowNum) -> rs.getObject("id", UUID.class), slug);
        return ids.stream().findFirst();
    }

    public Optional<String> findWorkspaceSlug(UUID workspaceId) {
        return jdbc.query("select slug from workspace where id = ?",
                (rs, rowNum) -> rs.getString("slug"), workspaceId).stream().findFirst();
    }
}
