package com.eventflow.api;

import com.eventflow.security.CallerContext;
import com.eventflow.source.EventSourceRepository;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Resolves the workspace the current request may read and write.
 *
 * <p>Phase B had no caller identity, so every request landed in one hard-coded workspace. Now the
 * workspace comes only from the verified token; no request parameter or body field can name a
 * different one. {@link #defaultWorkspace()} remains for bootstrap paths (demo seeding, local
 * tooling) that run without an HTTP request to read a token from.</p>
 */
@Component
public class WorkspaceResolver {

    public static final String DEFAULT_SLUG = "demo";

    private final EventSourceRepository sources;

    public WorkspaceResolver(EventSourceRepository sources) {
        this.sources = sources;
    }

    /** The workspace of the authenticated caller. Throws 401 if the filter did not run. */
    public UUID currentWorkspace() {
        return CallerContext.require().workspaceId();
    }

    /** Bootstrap only: no request, therefore no token, therefore the development workspace. */
    public UUID defaultWorkspace() {
        return sources.findWorkspaceBySlug(DEFAULT_SLUG).orElseGet(() -> {
            UUID id = UUID.randomUUID();
            sources.insertWorkspace(id, DEFAULT_SLUG, "EventFlow demo workspace");
            return id;
        });
    }
}
