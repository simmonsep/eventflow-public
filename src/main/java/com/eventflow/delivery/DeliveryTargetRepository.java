package com.eventflow.delivery;

import com.eventflow.security.SecretCipher;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes delivery targets.
 *
 * <p>The mapper is built in the constructor, not as a field initialiser: a field initialiser runs
 * before the constructor body assigns {@code cipher}, which would decrypt with a null cipher.</p>
 */
@Repository
public class DeliveryTargetRepository {

    private static final String COLUMNS = """
            id, workspace_id, target_key, name, kind, url, signing_secret_ciphertext,
            auth_header_name, auth_header_value_ciphertext,
            body_mode,
            enabled, max_concurrency, timeout_ms, max_attempts
            """;

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final RowMapper<DeliveryTarget> mapper;

    public DeliveryTargetRepository(JdbcTemplate jdbc, SecretCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.mapper = (rs, rowNum) -> new DeliveryTarget(
                rs.getObject("id", UUID.class),
                rs.getObject("workspace_id", UUID.class),
                rs.getString("target_key"),
                rs.getString("name"),
                rs.getString("kind"),
                rs.getString("url"),
                cipher.decrypt(rs.getString("signing_secret_ciphertext")),
                rs.getString("auth_header_name"),
                decryptOrNull(rs.getString("auth_header_value_ciphertext")),
                rs.getString("body_mode"),
                rs.getBoolean("enabled"),
                rs.getInt("max_concurrency"),
                rs.getInt("timeout_ms"),
                rs.getInt("max_attempts"));
    }

    private String decryptOrNull(String ciphertext) {
        // The column is nullable; decrypt must not be called with null or it would throw on a target
        // that simply does not authenticate.
        return ciphertext == null ? null : cipher.decrypt(ciphertext);
    }

    public void insert(UUID id, UUID workspaceId, String targetKey, String name, String kind,
                       String url, String secret, int maxConcurrency, int timeoutMs, int maxAttempts) {
        insert(id, workspaceId, targetKey, name, kind, url, secret, null, null, "ENVELOPE",
                maxConcurrency, timeoutMs, maxAttempts);
    }

    public void insert(UUID id, UUID workspaceId, String targetKey, String name, String kind,
                       String url, String secret, String authHeaderName, String authHeaderValue,
                       String bodyMode, int maxConcurrency, int timeoutMs, int maxAttempts) {
        jdbc.update("""
                insert into delivery_target (id, workspace_id, target_key, name, kind, url,
                                             signing_secret_ciphertext, auth_header_name,
                                             auth_header_value_ciphertext, body_mode,
                                             max_concurrency, timeout_ms, max_attempts)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, workspaceId, targetKey, name, kind, url, cipher.encrypt(secret),
                authHeaderName, authHeaderValue == null ? null : cipher.encrypt(authHeaderValue),
                bodyMode == null ? "ENVELOPE" : bodyMode,
                maxConcurrency, timeoutMs, maxAttempts);
    }

    public Optional<DeliveryTarget> findByKey(String targetKey) {
        List<DeliveryTarget> rows = jdbc.query(
                "select " + COLUMNS + " from delivery_target where target_key = ?", mapper, targetKey);
        return rows.stream().findFirst();
    }

    /**
     * Scoped lookup for the management API.
     *
     * <p>Target keys are globally unique, but a caller must still only see its own workspace's rows.
     * A key that exists in another workspace answers empty here, which the controller turns into
     * 404 — not 403, because the caller should not learn that the key exists elsewhere.</p>
     */
    public Optional<DeliveryTarget> findByKey(UUID workspaceId, String targetKey) {
        List<DeliveryTarget> rows = jdbc.query(
                "select " + COLUMNS + " from delivery_target where workspace_id = ? and target_key = ?",
                mapper, workspaceId, targetKey);
        return rows.stream().findFirst();
    }

    public Optional<DeliveryTarget> findById(UUID workspaceId, UUID id) {
        List<DeliveryTarget> rows = jdbc.query(
                "select " + COLUMNS + " from delivery_target where workspace_id = ? and id = ?",
                mapper, workspaceId, id);
        return rows.stream().findFirst();
    }

    public Optional<DeliveryTarget> findById(UUID id) {
        List<DeliveryTarget> rows = jdbc.query(
                "select " + COLUMNS + " from delivery_target where id = ?", mapper, id);
        return rows.stream().findFirst();
    }

    public List<DeliveryTarget> findAll() {
        return jdbc.query("select " + COLUMNS + " from delivery_target order by target_key", mapper);
    }

    public List<DeliveryTarget> findByWorkspace(UUID workspaceId) {
        return jdbc.query("select " + COLUMNS + " from delivery_target where workspace_id = ? order by target_key",
                mapper, workspaceId);
    }

    /** @return false when the target does not exist */
    public boolean setEnabled(String targetKey, boolean enabled) {
        return jdbc.update(
                "update delivery_target set enabled = ?, updated_at = now() where target_key = ?",
                enabled, targetKey) == 1;
    }

    /** @return false when the target does not exist in this workspace */
    public boolean setEnabled(UUID workspaceId, String targetKey, boolean enabled) {
        return jdbc.update("""
                update delivery_target set enabled = ?, updated_at = now()
                where workspace_id = ? and target_key = ?
                """, enabled, workspaceId, targetKey) == 1;
    }

    /** Used by the worker: the URL and secret must be the current ones, not a snapshot. */
    public Optional<DeliveryTarget> findEnabledById(UUID id) {
        return findById(id).filter(DeliveryTarget::enabled);
    }
}
