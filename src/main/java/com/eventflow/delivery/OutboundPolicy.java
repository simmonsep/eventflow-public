package com.eventflow.delivery;

import com.eventflow.config.EventFlowProperties;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The outbound boundary: decides whether EventFlow is allowed to call a URL at all.
 *
 * <p>The rules are the boring, correct ones: HTTPS unless insecure HTTP was explicitly enabled, and
 * no address that resolves into loopback, private, link-local or CGNAT space unless the exact host
 * name was listed. Listing a host — never a CIDR — is what keeps a DNS answer from widening the
 * allowlist.</p>
 *
 * <p>Two modes. By default the allowlist names hosts that may resolve into private space, while
 * public HTTPS destinations remain reachable; that is the shape of a normal deployment. With
 * {@code outbound.internal-only} on, the allowlist becomes the whole reachable set and everything
 * else is refused before resolution — the shape of a host that is meant to deliver to its own
 * containers and nowhere else.</p>
 *
 * <p>Known limit, stated rather than hidden: the check resolves the name and the HTTP client then
 * connects, so a DNS answer that changes between the two would slip through. Closing that window
 * needs the network layer to block private destinations as well; this class is the application-layer
 * half of the control, not the whole of it. {@code internal-only} sidesteps it for the deployments
 * that can use it, because there is no lookup to race.</p>
 */
@Component
public class OutboundPolicy {

    private static final Logger log = LoggerFactory.getLogger(OutboundPolicy.class);

    private final EventFlowProperties.Outbound config;

    public OutboundPolicy(EventFlowProperties properties) {
        this.config = properties.outbound();
    }

    /** @throws BlockedException when the destination is not allowed; the message is user-facing */
    public URI requireAllowed(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new BlockedException("URL is not parseable: " + e.getMessage());
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ("https".equals(scheme)) {
            // always fine
        } else if ("http".equals(scheme) && config.allowInsecureHttp()) {
            log.debug("allowing plain http to {} because outbound.allow-insecure-http is on", uri.getHost());
        } else {
            throw new BlockedException("scheme " + scheme + " is not allowed (HTTPS only)");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BlockedException("URL has no host");
        }
        if (config.internalOnly()) {
            // The allowlist is the entire reachable set here, not a set of exceptions. Refusing
            // before the lookup is the point: a name that is not allowed is never resolved, so no
            // DNS answer can widen anything and the resolve-then-connect window does not exist.
            if (!isAllowlisted(host)) {
                throw new BlockedException("host " + host + " is not in the allowlist and "
                        + "outbound.internal-only is on");
            }
            return uri;
        }
        if (isAllowlisted(host)) {
            return uri;
        }
        List<InetAddress> addresses;
        try {
            addresses = List.of(InetAddress.getAllByName(host));
        } catch (UnknownHostException e) {
            throw new BlockedException("host does not resolve: " + host);
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                throw new BlockedException("host " + host + " resolves to a non-public address ("
                        + address.getHostAddress() + ")");
            }
        }
        return uri;
    }

    private boolean isAllowlisted(String host) {
        List<String> allowlist = config.hostAllowlist();
        if (allowlist == null || allowlist.isEmpty()) {
            return false;
        }
        // Exact match only, case-insensitive. No suffix matching: "example.com" must not allow
        // "evil.example.com".
        return allowlist.stream().anyMatch(entry -> entry != null && entry.trim().equalsIgnoreCase(host));
    }

    static boolean isPublic(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            // 0.0.0.0/8
            if (first == 0) {
                return false;
            }
            // 100.64.0.0/10 carrier-grade NAT
            if (first == 100 && second >= 64 && second <= 127) {
                return false;
            }
            // 192.0.0.0/24 protocol assignments, 192.0.2.0/24 documentation
            if (first == 192 && second == 0) {
                return false;
            }
            // 198.18.0.0/15 benchmarking, 198.51.100.0/24 documentation
            if (first == 198 && (second == 18 || second == 19 || second == 51)) {
                return false;
            }
            // 203.0.113.0/24 documentation
            if (first == 203 && second == 0) {
                return false;
            }
            // 240.0.0.0/4 reserved
            return first < 240;
        }
        if (bytes.length == 16) {
            // fc00::/7 unique local, fe80::/10 handled by isLinkLocalAddress
            int first = bytes[0] & 0xff;
            return (first & 0xfe) != 0xfc;
        }
        return false;
    }

    /** Thrown when a target URL is outside the outbound boundary. */
    public static class BlockedException extends RuntimeException {
        public BlockedException(String message) {
            super(message);
        }
    }
}
