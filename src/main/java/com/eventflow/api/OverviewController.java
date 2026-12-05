package com.eventflow.api;

import com.eventflow.security.CallerContext;
import com.eventflow.workbench.EventQueryRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The numbers the dashboard opens with.
 *
 * <p>Everything is computed in one statement against the caller's workspace. A dashboard that needs
 * five round trips is a dashboard that will show five different moments of the same system.</p>
 */
@RestController
@RequestMapping("/api")
public class OverviewController {

    private final EventQueryRepository events;
    private final WorkspaceResolver workspaces;

    public OverviewController(EventQueryRepository events, WorkspaceResolver workspaces) {
        this.events = events;
        this.workspaces = workspaces;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        var caller = CallerContext.require();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workspace", caller.workspaceId());
        body.put("role", caller.role());
        body.put("subject", caller.subject());
        body.put("stats", events.overview(caller.workspaceId()));
        // Five is a deliberate cap: this is a "what is broken right now" list, not a second inbox.
        body.put("recentFailures", events.recentFailures(caller.workspaceId(), 5));
        return body;
    }
}
