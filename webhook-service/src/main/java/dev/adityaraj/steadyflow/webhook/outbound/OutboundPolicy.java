package dev.adityaraj.steadyflow.webhook.outbound;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The outbound URL policy against server-side request forgery (ADR 0018, design.md section 6.5): resolve the
 * URL's host and refuse it if any address is internal. Checked when an endpoint is saved and again before
 * each send, because DNS can change. Redirects are never followed (the HTTP client is built with
 * {@code Redirect.NEVER}), so a receiver can't bounce a request past this check.
 *
 * <p><b>Known limitation (DNS rebinding).</b> The HTTP client resolves the host again when it connects. A
 * hostile DNS server can answer this check with a public address and the client with a private one. The
 * JVM's DNS cache (30 s by default) usually makes both lookups return the same answer, which narrows the gap
 * but doesn't close it. The ADR 0018 spike found Spring Boot's InetAddressFilter has the same gap with the JDK
 * client: it, too, resolves separately before connecting. An egress proxy closes it.
 */
public class OutboundPolicy {

    /** Looks a host up. An interface so tests can play DNS; production uses the JVM's resolver. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public sealed interface Verdict {
        record Allowed() implements Verdict {
        }

        /** An address this policy forbids; never send to it. */
        record Refused(String reason) implements Verdict {
        }

        /** The host didn't resolve, so nothing can be judged (and nothing can be sent either). */
        record Unresolvable(String reason) implements Verdict {
        }
    }

    private final List<String> allowedHosts;
    private final List<Cidr> allowedRanges;
    private final Resolver resolver;

    public OutboundPolicy(OutboundProperties settings, Resolver resolver) {
        this.allowedHosts = settings.hosts();
        this.allowedRanges = settings.ranges();
        this.resolver = resolver;
    }

    public Verdict check(URI url) {
        String host = url.getHost();
        if (host == null || host.isEmpty()) {
            return new Verdict.Refused("url has no host");
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);  // an IPv6 literal
        }
        if (allowedHosts.contains(host.toLowerCase(Locale.ROOT))) {
            return new Verdict.Allowed();
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            return new Verdict.Unresolvable(host + " could not be resolved");
        }
        // Every address, not just the first: the client may use any of them, and DNS order can change.
        for (InetAddress address : addresses) {
            if (allowedRanges.stream().anyMatch(range -> range.contains(address))) {
                continue;
            }
            Optional<String> why = AddressClassifier.whyRefused(address);
            if (why.isPresent()) {
                return new Verdict.Refused(host + " resolves to " + address.getHostAddress() + " (" + why.get() + ")");
            }
        }
        return new Verdict.Allowed();
    }
}
