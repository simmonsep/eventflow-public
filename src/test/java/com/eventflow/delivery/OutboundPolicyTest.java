package com.eventflow.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.eventflow.config.EventFlowProperties;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The outbound boundary, asserted without a network.
 *
 * <p>No test here resolves a public name: a unit test that depends on DNS is a test that fails for
 * reasons unrelated to the code. The names used are either allowlisted (so no lookup happens in
 * internal-only mode) or in the reserved {@code .invalid} suffix, which never resolves — which is
 * exactly why it can show that the refusal came before the lookup.
 */
class OutboundPolicyTest {

    private static OutboundPolicy policy(boolean allowHttp, List<String> allowlist, boolean internalOnly) {
        EventFlowProperties.Outbound outbound = new EventFlowProperties.Outbound(
                allowHttp, false, allowlist, internalOnly, 65536,
                Duration.ofSeconds(3), Duration.ofSeconds(8));
        // Every other block is null: the record's compact constructor fills the defaults, so the
        // fixture only states the one thing this test is about.
        return new OutboundPolicy(new EventFlowProperties(
                null, null, null, null, null, null, outbound, null, null, null));
    }

    @Test
    @DisplayName("internal-only admits a listed host without resolving it")
    void internalOnlyAdmitsListedHost() {
        // The allowlist entry and the URL host are the same string, and it ends in .invalid so it
        // can never resolve. Reaching "allowed" therefore proves the lookup was skipped.
        OutboundPolicy policy = policy(true, List.of("demo-receiver.invalid"), true);

        assertThat(policy.requireAllowed("http://demo-receiver.invalid:9000/hook"))
                .hasToString("http://demo-receiver.invalid:9000/hook");
    }

    @Test
    @DisplayName("internal-only refuses an unlisted host before resolving it")
    void internalOnlyRefusesUnlistedHost() {
        OutboundPolicy policy = policy(false, List.of("demo-receiver"), true);

        assertThatThrownBy(() -> policy.requireAllowed("https://example.invalid/hook"))
                .isInstanceOf(OutboundPolicy.BlockedException.class)
                .hasMessageContaining("not in the allowlist");
    }

    @Test
    @DisplayName("internal-only with an empty allowlist refuses everything")
    void internalOnlyWithEmptyAllowlistRefusesEverything() {
        OutboundPolicy policy = policy(true, List.of(), true);

        assertThatThrownBy(() -> policy.requireAllowed("http://anything.invalid/"))
                .isInstanceOf(OutboundPolicy.BlockedException.class)
                .hasMessageContaining("not in the allowlist");
    }

    @Test
    @DisplayName("internal-only does not switch off the scheme rule")
    void internalOnlyStillRequiresHttpsUnlessHttpIsEnabled() {
        OutboundPolicy policy = policy(false, List.of("demo-receiver.invalid"), true);

        assertThatThrownBy(() -> policy.requireAllowed("http://demo-receiver.invalid:9000/hook"))
                .isInstanceOf(OutboundPolicy.BlockedException.class)
                .hasMessageContaining("HTTPS only");
    }

    @Test
    @DisplayName("the allowlist matches the whole host name, never a suffix")
    void allowlistDoesNotMatchSuffixes() {
        OutboundPolicy policy = policy(false, List.of("example.com"), true);

        assertThatThrownBy(() -> policy.requireAllowed("https://evil.example.com/hook"))
                .isInstanceOf(OutboundPolicy.BlockedException.class)
                .hasMessageContaining("not in the allowlist");
    }

    @Test
    @DisplayName("an unparseable url is refused rather than thrown as something else")
    void garbageIsRefusedAsBlocked() {
        OutboundPolicy policy = policy(false, List.of(), false);

        assertThatThrownBy(() -> policy.requireAllowed("not a url"))
                .isInstanceOf(OutboundPolicy.BlockedException.class);
    }
}
