package com.eventflow.api;

import com.eventflow.security.Caller;
import com.eventflow.security.CallerContext;
import com.eventflow.security.JwtService;
import com.eventflow.security.UserDirectory;
import com.eventflow.source.EventSourceRepository;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Login and identity for the workbench.
 *
 * <p>The response is deliberately small: a token, its lifetime and the identity it carries. No
 * workspace list, no permissions inventory — a caller learns what it may do by trying, and every
 * refusal is a 403 with a reason.</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** Ten failures per account per five minutes; enough for a typo, too few for a guess. */
    private static final int MAX_FAILURES = 10;
    private static final Duration FAILURE_WINDOW = Duration.ofMinutes(5);

    private final JwtService jwt;
    private final UserDirectory users;
    private final EventSourceRepository sources;
    private final Map<String, Attempts> failures = new ConcurrentHashMap<>();

    public AuthController(JwtService jwt, UserDirectory users, EventSourceRepository sources) {
        this.jwt = jwt;
        this.users = users;
        this.sources = sources;
    }

    public record LoginRequest(String username, String password) {
    }

    public record UserView(String username, String role, String workspaceSlug) {
    }

    public record LoginResponse(String token, long expiresInSeconds, UserView user) {
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody(required = false) LoginRequest request) {
        String username = request == null ? null : request.username();
        String password = request == null ? null : request.password();
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "username and password are required"));
        }
        String key = username.toLowerCase(Locale.ROOT);
        Attempts attempts = failures.computeIfAbsent(key, k -> new Attempts());
        if (attempts.blocked()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", "300")
                    .body(Map.of("error", "too many failed attempts", "retryAfterSeconds", 300));
        }
        var account = users.authenticate(username, password);
        if (account.isEmpty()) {
            attempts.recordFailure();
            // Same answer for "no such user" and "wrong password": the form must not be a
            // user-enumeration oracle.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "invalid credentials"));
        }
        failures.remove(key);
        var authenticated = account.get();
        UUID workspaceId = sources.findWorkspaceBySlug(authenticated.workspace()).orElseGet(() -> {
            UUID id = UUID.randomUUID();
            sources.insertWorkspace(id, authenticated.workspace(),
                    authenticated.workspace() + " workspace");
            return id;
        });
        String token = jwt.issue(authenticated.username(), workspaceId, authenticated.role());
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(new LoginResponse(token, jwt.ttl().toSeconds(),
                        new UserView(authenticated.username(), authenticated.role(),
                                authenticated.workspace())));
    }

    /** What the caller's token says it is. The workbench uses this to hide what it cannot do. */
    @GetMapping("/me")
    public UserView me() {
        Caller caller = CallerContext.require();
        String slug = sources.findWorkspaceSlug(caller.workspaceId()).orElse("(unknown)");
        return new UserView(caller.subject(), caller.role(), slug);
    }

    /** Fixed-window failure counter. Bounded so a stream of usernames cannot grow it forever. */
    private static final class Attempts {

        private long windowStart = System.nanoTime();
        private final AtomicInteger count = new AtomicInteger();

        synchronized boolean blocked() {
            if (System.nanoTime() - windowStart > FAILURE_WINDOW.toNanos()) {
                windowStart = System.nanoTime();
                count.set(0);
            }
            return count.get() >= MAX_FAILURES;
        }

        void recordFailure() {
            count.incrementAndGet();
        }
    }
}
