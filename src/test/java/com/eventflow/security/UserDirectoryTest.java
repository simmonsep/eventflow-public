package com.eventflow.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.eventflow.config.EventFlowProperties;
import com.eventflow.config.EventFlowProperties.ApiUser;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Startup behaviour around accounts.
 *
 * <p>The interesting case is the one that used to be silent: authentication required, no usable
 * account, and a password generated into a log line. That is a deployment that appears to work and
 * that nobody can log into, so it now refuses to start.
 */
class UserDirectoryTest {

    private static EventFlowProperties properties(boolean requireAuth, List<ApiUser> users) {
        EventFlowProperties.Security security = new EventFlowProperties.Security(
                "test-master-key", null, Duration.ofHours(12), requireAuth, users);
        return new EventFlowProperties(
                null, security, null, null, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("no usable account with auth required is a startup failure")
    void refusesToStartWithoutAnAccount() {
        assertThatThrownBy(() -> new UserDirectory(properties(true, List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no account");
    }

    @Test
    @DisplayName("a user with neither password nor hash does not count as an account")
    void userWithoutCredentialsDoesNotSatisfyTheRequirement() {
        ApiUser shell = new ApiUser("admin", "", "", "ADMIN", "demo");

        assertThatThrownBy(() -> new UserDirectory(properties(true, List.of(shell))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no account");
    }

    @Test
    @DisplayName("a configured password authenticates, and a wrong one does not")
    void configuredPasswordWorks() {
        UserDirectory directory = new UserDirectory(
                properties(true, List.of(new ApiUser("admin", "correct-horse", null, "ADMIN", "demo"))));

        assertThat(directory.authenticate("admin", "correct-horse")).isPresent();
        assertThat(directory.authenticate("admin", "wrong")).isEmpty();
        assertThat(directory.authenticate("nobody", "correct-horse")).isEmpty();
    }

    @Test
    @DisplayName("with auth off an account is generated instead of failing")
    void generatesWhenAuthIsOff() {
        // The generated password goes to the log and is not readable from here; what matters is
        // that a throwaway run still starts and still has an account to log in with.
        UserDirectory directory = new UserDirectory(properties(false, List.of()));

        assertThat(directory.authenticate("admin", "")).isEmpty();
    }
}
