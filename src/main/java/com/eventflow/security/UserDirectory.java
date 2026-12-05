package com.eventflow.security;

import com.eventflow.config.EventFlowProperties;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The accounts the login endpoint accepts.
 *
 * <p>Built once at startup. A configured {@code password-hash} is used as-is; a configured
 * {@code password} is hashed in memory, so the raw value is never compared after this constructor
 * returns. When no account is usable and authentication is required, startup fails: an
 * installation nobody can log into is a deployment error, and a generated password that exists
 * only in one log line is a worse answer than a refusal to start. Only when
 * {@code require-auth} is off — a throwaway local run — is an admin account generated so the
 * workbench remains reachable.</p>
 */
@Component
public class UserDirectory {

    private static final Logger log = LoggerFactory.getLogger(UserDirectory.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Verified against when the username is unknown, so a miss costs the same time as a hit. */
    private static final String DUMMY_HASH = PasswordHash.create("eventflow-dummy-password");

    private final Map<String, Account> accounts;

    public UserDirectory(EventFlowProperties properties) {
        Map<String, Account> built = new LinkedHashMap<>();
        for (EventFlowProperties.ApiUser user : properties.security().users()) {
            if (user.username() == null || user.username().isBlank()) {
                continue;
            }
            String hash = user.passwordHash();
            if (hash == null || hash.isBlank()) {
                hash = user.password() == null || user.password().isBlank()
                        ? null
                        : PasswordHash.create(user.password());
            }
            if (hash == null) {
                log.warn("Account {} has neither password nor password-hash; it cannot log in",
                        user.username());
                continue;
            }
            built.put(user.username().toLowerCase(Locale.ROOT),
                    new Account(user.username(), hash, user.role(), user.workspace()));
        }
        if (built.isEmpty()) {
            if (properties.security().requireAuth()) {
                throw new IllegalStateException(
                        "eventflow.security.require-auth is true but no account has a password or "
                        + "password-hash. Set EVENTFLOW_ADMIN_PASSWORD (or "
                        + "EVENTFLOW_ADMIN_PASSWORD_HASH) before starting; refusing to start with "
                        + "no way in.");
            }
            String password = HexFormat.of().formatHex(randomBytes(12));
            built.put("admin", new Account("admin", PasswordHash.create(password),
                    Caller.ADMIN, "demo"));
            log.warn("[eventflow-auth] require-auth is off and no accounts are configured; "
                    + "generated username=admin password={} (development only)", password);
        }
        this.accounts = Map.copyOf(built);
        log.info("Workbench accounts: {}", this.accounts.values().stream()
                .map(a -> a.username() + "(" + a.role() + "@" + a.workspace() + ")")
                .toList());
    }

    /** @return the account when the password matches; empty for both "unknown user" and "bad password" */
    public java.util.Optional<Account> authenticate(String username, String password) {
        if (username == null || password == null) {
            return java.util.Optional.empty();
        }
        Account account = accounts.get(username.toLowerCase(Locale.ROOT));
        if (account == null) {
            PasswordHash.matches(password, DUMMY_HASH);
            return java.util.Optional.empty();
        }
        return PasswordHash.matches(password, account.passwordHash())
                ? java.util.Optional.of(account)
                : java.util.Optional.empty();
    }

    public List<String> usernames() {
        return accounts.values().stream().map(Account::username).toList();
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    public record Account(String username, String passwordHash, String role, String workspace) {
    }
}
