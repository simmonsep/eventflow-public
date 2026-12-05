package com.eventflow.bootstrap;

import com.eventflow.config.EventFlowProperties;
import com.eventflow.security.SecretCipher;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Creates the demo workspace and the two sources the acceptance run sends events to.
 *
 * <p>Idempotent: an existing source keeps its stored secret, so restarting the application never
 * invalidates a signature that was computed against the previous secret. Secrets are generated on
 * the machine and stored encrypted; they are printed only when {@code eventflow.demo.log-secrets}
 * is on, which is a development-only convenience.</p>
 */
@Component
@ConditionalOnProperty(name = "eventflow.demo.seed", havingValue = "true", matchIfMissing = false)
public class DemoSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoSeeder.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final EventSourceRepository sources;
    private final SecretCipher cipher;
    private final EventFlowProperties properties;

    public DemoSeeder(EventSourceRepository sources, SecretCipher cipher, EventFlowProperties properties) {
        this.sources = sources;
        this.cipher = cipher;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        UUID workspaceId = sources.findWorkspaceBySlug("demo").orElseGet(() -> createWorkspace());
        seed(workspaceId, "demo-generic", "Demo generic webhook", SourceAdapter.GENERIC);
        seed(workspaceId, "demo-github", "Demo GitHub webhook", SourceAdapter.GITHUB);
    }

    private UUID createWorkspace() {
        UUID id = UUID.randomUUID();
        sources.insertWorkspace(id, "demo", "EventFlow demo workspace");
        log.info("Created demo workspace {}", id);
        return id;
    }

    private void seed(UUID workspaceId, String key, String name, SourceAdapter adapter) {
        if (sources.existsByKey(key)) {
            log.info("Demo source {} already present, keeping its stored secret", key);
            return;
        }
        String secret = HexFormat.of().formatHex(randomBytes(32));
        sources.insert(new EventSource(UUID.randomUUID(), workspaceId, key, name, adapter, secret,
                300, 168, 1048576, true));
        if (properties.demo() != null && properties.demo().logSecrets()) {
            log.warn("[eventflow-demo] source={} adapter={} secret={} (development only)", key, adapter, secret);
        } else {
            log.info("Created demo source {} ({}), secret stored encrypted", key, adapter);
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
