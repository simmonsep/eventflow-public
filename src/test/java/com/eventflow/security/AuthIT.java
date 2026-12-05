package com.eventflow.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventflow.support.IntegrationSupport;
import com.jayway.jsonpath.JsonPath;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The authentication boundary: who gets in, what a token carries, and what a token cannot reach.
 *
 * <p>The cross-workspace cases matter more than the happy path. A management API that authenticates
 * correctly but lets a valid token read another workspace's data has not implemented authorisation,
 * only identification.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class AuthIT extends IntegrationSupport {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JwtService jwt;
    @Autowired
    private com.eventflow.config.EventFlowProperties properties;
    @Autowired
    private com.eventflow.source.EventSourceRepository sources;
    @Autowired
    private com.eventflow.delivery.DeliveryTargetRepository targets;

    private UUID demoWorkspace;
    private UUID otherWorkspace;
    private UUID otherEventId;

    @BeforeEach
    void setUp() {
        truncate(jdbc);
        demoWorkspace = UUID.randomUUID();
        otherWorkspace = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, 'demo', 'Demo')",
                demoWorkspace);
        jdbc.update("insert into workspace (id, slug, name) values (?, 'other', 'Other')",
                otherWorkspace);

        // Through the repository, so the stored secrets are encrypted like every real row. A raw
        // insert with a fake ciphertext makes every read fail at the mapper, which is what the
        // first version of this fixture did.
        sources.insert(new com.eventflow.source.EventSource(UUID.randomUUID(), otherWorkspace,
                "other-source", "Other source", com.eventflow.source.SourceAdapter.GENERIC,
                "other-secret", 300, 168, 1_048_576, true));

        otherEventId = UUID.randomUUID();
        UUID otherSource = sources.findByKey("other-source").orElseThrow().id();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes)
                values (?, ?, ?, 'key-1', 'digest-1', 'ci.failed', now(), '{"secret":"other"}'::jsonb, 18)
                """, otherEventId, otherWorkspace, otherSource);

        // The demo workspace needs a target row so the cross-workspace list check has something to
        // compare against (empty would pass trivially).
        targets.insert(UUID.randomUUID(), demoWorkspace, "demo-target", "Demo target", "HTTP",
                "https://example.test/hook", "demo-secret", 4, 5000, 5);
    }

    @Test
    @DisplayName("login returns a token for a valid password and the same 401 for both failure modes")
    void loginAndFailureModes() throws Exception {
        String token = login("admin", "test-admin");
        assertThat(token).isNotBlank();

        String wrongPassword = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();
        String unknownUser = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"ghost\",\"password\":\"nope\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        // Identical bodies: the form must not say whether the account exists.
        assertThat(wrongPassword).isEqualTo(unknownUser);
    }

    @Test
    @DisplayName("the management API answers 401 without a usable token")
    void managementApiRequiresToken() throws Exception {
        mvc.perform(get("/api/events")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/events").header("Authorization", "Bearer not-a-token"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/overview").header("Authorization", "Bearer"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a viewer can read the inbox but cannot retry, replay or reconfigure")
    void viewerIsReadOnly() throws Exception {
        String viewer = login("viewer", "test-viewer");

        mvc.perform(get("/api/events").header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk());
        mvc.perform(post("/api/targets").header("Authorization", "Bearer " + viewer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetKey\":\"t\",\"url\":\"https://example.test/hook\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/deliveries/" + UUID.randomUUID() + "/retry")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/events/" + otherEventId + "/replay")
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("a token from one workspace cannot read another workspace's event or deliveries")
    void tokensAreWorkspaceScoped() throws Exception {
        String admin = login("admin", "test-admin");

        mvc.perform(get("/api/events/" + otherEventId).header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/events/" + otherEventId + "/deliveries")
                        .header("Authorization", "Bearer " + admin))
                .andReturn().getResponse().getContentAsString()
                .transform(body -> assertThat(body).isEqualTo("[]"));
        mvc.perform(get("/api/events/" + otherEventId + "/replay-preview")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());

        String list = mvc.perform(get("/api/events").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat((java.util.List<?>) JsonPath.read(list, "$.events")).isEmpty();

        String targets = mvc.perform(get("/api/targets").header("Authorization", "Bearer " + admin))
                .andReturn().getResponse().getContentAsString();
        assertThat(targets).contains("demo-target").doesNotContain("other");
    }

    @Test
    @DisplayName("a token minted for another workspace sees that workspace, not this one")
    void foreignWorkspaceTokenSeesItsOwnData() throws Exception {
        String other = jwt.issue("other-admin", otherWorkspace, "ADMIN");

        mvc.perform(get("/api/events/" + otherEventId).header("Authorization", "Bearer " + other))
                .andExpect(status().isOk());
        String targets = mvc.perform(get("/api/targets").header("Authorization", "Bearer " + other))
                .andReturn().getResponse().getContentAsString();
        assertThat(targets).doesNotContain("demo-target");
    }

    @Test
    @DisplayName("an expired or tampered token is rejected")
    void expiryAndTampering() {
        // Mint with a clock one day in the past: the app's verifier uses the real clock, so the
        // token is already expired by the time it arrives.
        JwtService yesterday = new JwtService(properties,
                Clock.fixed(Instant.now().minus(Duration.ofDays(1)), ZoneOffset.UTC));
        String expired = yesterday.issue("admin", demoWorkspace, "ADMIN");
        assertThat(jwt.verify(expired)).isEmpty();

        String fresh = jwt.issue("admin", demoWorkspace, "ADMIN");
        String[] parts = fresh.split("\\.");
        String tampered = parts[0] + "." + parts[1].substring(0, parts[1].length() - 1)
                + (parts[1].endsWith("A") ? "B" : "A") + "." + parts[2];
        assertThat(jwt.verify(tampered)).isEmpty();

        // "alg":"none" with a valid-looking body must not pass.
        String header = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(jwt.verify(header + "." + parts[1] + ".")).isEmpty();
    }

    @Test
    @DisplayName("ten failed logins for one account lock it for the window")
    void repeatedFailuresAreThrottled() throws Exception {
        for (int i = 0; i < 10; i++) {
            mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"nobody\",\"password\":\"wrong\"}"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\",\"password\":\"wrong\"}"))
                .andExpect(status().isTooManyRequests());
    }

    private String login(String username, String password) throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
    }
}
