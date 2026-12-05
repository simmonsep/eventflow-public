package com.eventflow.security;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Requires a bearer token on the management API.
 *
 * <p>Two paths are deliberately open. {@code /api/auth/login} is how a token is obtained, and
 * {@code /api/v1/ingest/**} is authenticated by the source's webhook signature instead — a webhook
 * sender has no account here, and putting a token requirement in front of it would only mean
 * shipping a token to every sender.</p>
 *
 * <p>The filter answers 401 itself instead of throwing into the dispatcher, because it runs before
 * handler mapping: an exception thrown here would be handled by the container, not by the API
 * advice, and would come back as an HTML error page to a client that expects JSON.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthFilter implements Filter {

    private final JwtService jwt;
    private final boolean required;

    public AuthFilter(JwtService jwt, com.eventflow.config.EventFlowProperties properties) {
        this.jwt = jwt;
        this.required = properties.security().requireAuth();
    }

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) servletRequest;
        HttpServletResponse response = (HttpServletResponse) servletResponse;
        String path = request.getRequestURI().substring(request.getContextPath().length());

        try {
            // Only the management API and the MCP endpoint are guarded. Static assets, the login
            // page and the webhook endpoint are not, and a filter that answered 401 for "/" would
            // make the workbench impossible to load in the first place.
            if (!required || !isGuarded(path) || isPublic(path, request.getMethod())) {
                chain.doFilter(request, response);
                return;
            }
            String header = request.getHeader("Authorization");
            String token = header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)
                    ? header.substring(7).trim()
                    : null;
            var claims = jwt.verify(token);
            if (claims.isEmpty()) {
                unauthorized(response, token == null ? "missing bearer token" : "invalid or expired token");
                return;
            }
            CallerContext.set(new Caller(claims.get().subject(), claims.get().workspaceId(),
                    claims.get().role()));
            response.setHeader("Cache-Control", "no-store");
            chain.doFilter(request, response);
        } finally {
            // A pooled thread must never inherit the previous request's identity.
            CallerContext.clear();
        }
    }

    /**
     * MCP is guarded too. It speaks JSON-RPC rather than REST, but a token is still how a caller
     * says which workspace it is reading, and an unauthenticated /mcp would be a read-only query
     * engine for whoever found it.
     */
    private static boolean isGuarded(String path) {
        return path.startsWith("/api/") || path.equals("/mcp") || path.startsWith("/mcp/");
    }

    private static boolean isPublic(String path, String method) {
        if ("OPTIONS".equalsIgnoreCase(method)) {
            return true;
        }
        return path.equals("/api/auth/login") || path.startsWith("/api/v1/ingest/");
    }

    private static void unauthorized(HttpServletResponse response, String detail) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("WWW-Authenticate", "Bearer");
        response.getWriter().write("{\"error\":\"unauthorized\",\"detail\":\"" + detail + "\"}");
    }
}
