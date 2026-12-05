package com.eventflow.security;

import java.util.UUID;

/**
 * The identity behind one API request, taken from a verified token.
 *
 * <p>Every controller reads the workspace from here rather than from the request body. That is the
 * whole point: a caller cannot ask for another workspace's data by changing a parameter, because no
 * parameter names a workspace.</p>
 */
public record Caller(String subject, UUID workspaceId, String role) {

    public static final String ADMIN = "ADMIN";
    public static final String VIEWER = "VIEWER";

    public boolean isAdmin() {
        return ADMIN.equals(role);
    }

    /**
     * Guard for operations that change state.
     *
     * <p>A viewer may read the inbox, the timeline and the previews; retrying a delivery, changing a
     * rule or confirming a replay all write, and all of them go through here.</p>
     */
    public Caller requireAdmin() {
        if (!isAdmin()) {
            throw new ForbiddenException("role " + role + " cannot perform this operation");
        }
        return this;
    }
}
