package com.eventflow.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventflow.support.IntegrationSupport;
import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The MCP ceiling, in its own context because the limit is per subject and per minute.
 *
 * <p>Sharing a context with the functional MCP tests would make the sixth call in that class fail for
 * a reason unrelated to what it was testing — which is exactly the kind of cross-test coupling that
 * turns a suite into a puzzle.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class McpRateLimitIT extends IntegrationSupport {

    @DynamicPropertySource
    static void smallCeiling(DynamicPropertyRegistry registry) {
        registry.add("eventflow.mcp.max-calls-per-minute", () -> "3");
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("the fourth call in a minute is refused with 429 and a Retry-After")
    void ceilingHolds() throws Exception {
        truncate(jdbc);
        String token = login();

        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"jsonrpc\":\"2.0\",\"id\":" + i + ",\"method\":\"ping\"}"))
                    .andExpect(status().isOk());
        }
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"ping\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(result -> assertThat(result.getResponse().getHeader("Retry-After"))
                        .isEqualTo("60"));
    }

    private String login() throws Exception {
        // Login is not an MCP call, so it does not consume the MCP budget.
        jdbc.update("insert into workspace (id, slug, name) values (?, 'demo', 'Demo') "
                + "on conflict (slug) do nothing", UUID.randomUUID());
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"test-admin\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
    }
}
