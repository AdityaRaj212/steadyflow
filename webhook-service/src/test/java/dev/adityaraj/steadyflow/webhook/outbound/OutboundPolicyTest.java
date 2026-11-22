package dev.adityaraj.steadyflow.webhook.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** ADR 0018: the policy for a URL, with a fake DNS so hostnames resolve to whatever a test needs. */
class OutboundPolicyTest {

    /** Hostnames answer from the map; IP literals are parsed by Java, as the real resolver does without DNS. */
    static final class FakeDns implements OutboundPolicy.Resolver {
        final Map<String, List<String>> answers;
        final List<String> lookups = new ArrayList<>();

        FakeDns(Map<String, List<String>> answers) {
            this.answers = answers;
        }

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            lookups.add(host);
            List<String> addresses = answers.get(host);
            if (addresses == null) {
                if (Character.isDigit(host.charAt(0)) || host.contains(":")) {
                    return InetAddress.getAllByName(host);
                }
                throw new UnknownHostException(host);
            }
            InetAddress[] result = new InetAddress[addresses.size()];
            for (int i = 0; i < result.length; i++) {
                result[i] = InetAddress.getByAddress(host, InetAddress.getByName(addresses.get(i)).getAddress());
            }
            return result;
        }
    }

    private final FakeDns dns = new FakeDns(Map.of(
            "hooks.example.com", List.of("93.184.215.14"),
            "internal.example.com", List.of("10.0.0.7"),
            "mixed.example.com", List.of("93.184.215.14", "192.168.0.10"),
            "metadata.example.com", List.of("169.254.169.254"),
            "receiver", List.of("172.18.0.5")));

    @Test
    void aHostnameResolvingToAPublicAddressIsAllowed() {
        assertThat(policy().check(URI.create("https://hooks.example.com/in"))).isEqualTo(new OutboundPolicy.Verdict.Allowed());
    }

    @Test
    void aHostnameResolvingToAPrivateAddressIsRefusedAndTheReasonNamesIt() {
        assertThat(policy().check(URI.create("https://internal.example.com/in")))
                .isEqualTo(new OutboundPolicy.Verdict.Refused("internal.example.com resolves to 10.0.0.7 (private)"));
    }

    @Test
    void oneBadAddressAmongSeveralIsEnoughToRefuse() {
        // The client may connect to any of them, and the order DNS returns them in can change.
        assertThat(policy().check(URI.create("https://mixed.example.com/")))
                .isInstanceOf(OutboundPolicy.Verdict.Refused.class);
    }

    @Test
    void cloudMetadataIsRefusedByNameAndByAddress() {
        assertThat(policy().check(URI.create("http://metadata.example.com/latest/meta-data/")))
                .isInstanceOf(OutboundPolicy.Verdict.Refused.class);
        assertThat(policy().check(URI.create("http://169.254.169.254/latest/meta-data/")))
                .isEqualTo(new OutboundPolicy.Verdict.Refused("169.254.169.254 resolves to 169.254.169.254 (link-local)"));
    }

    @Test
    void bracketedIpv6LiteralsAreChecked() {
        assertThat(policy().check(URI.create("http://[::1]:8080/"))).isInstanceOf(OutboundPolicy.Verdict.Refused.class);
        assertThat(policy().check(URI.create("http://[fd00:ec2::254]/"))).isInstanceOf(OutboundPolicy.Verdict.Refused.class);
        assertThat(policy().check(URI.create("http://[2606:4700:4700::1111]/"))).isEqualTo(new OutboundPolicy.Verdict.Allowed());
    }

    @Test
    void unusualIpv4SpellingsAreCaughtBecauseTheResolvedBytesAreChecked() {
        // java.net.URI accepts this host and the JDK client would connect to 127.0.0.1 with it.
        assertThat(policy().check(URI.create("http://2130706433/")))
                .isEqualTo(new OutboundPolicy.Verdict.Refused("2130706433 resolves to 127.0.0.1 (loopback)"));
    }

    @Test
    void aUrlWithoutAHostIsRefused() {
        // java.net.URI finds no host in "127.1" (its last label must start with a letter); the client rejects it too.
        assertThat(policy().check(URI.create("http://127.1/"))).isEqualTo(new OutboundPolicy.Verdict.Refused("url has no host"));
    }

    @Test
    void aHostThatDoesNotResolveIsReportedAsSuch() {
        assertThat(policy().check(URI.create("https://nowhere.invalid/")))
                .isEqualTo(new OutboundPolicy.Verdict.Unresolvable("nowhere.invalid could not be resolved"));
    }

    @Test
    void anAllowlistedRangeLetsThoseAddressesThrough() {
        OutboundPolicy policy = policy("127.0.0.0/8", "::1");
        assertThat(policy.check(URI.create("http://127.0.0.1:9000/hooks/a"))).isEqualTo(new OutboundPolicy.Verdict.Allowed());
        assertThat(policy.check(URI.create("http://[::1]:9000/"))).isEqualTo(new OutboundPolicy.Verdict.Allowed());
        assertThat(policy.check(URI.create("http://10.0.0.1/"))).as("only that range").isInstanceOf(OutboundPolicy.Verdict.Refused.class);
    }

    @Test
    void anAllowlistedHostnameIsNotResolvedAtAll() {
        OutboundPolicy policy = policy("receiver");
        assertThat(policy.check(URI.create("http://Receiver:9000/hooks/a"))).as("ignoring case")
                .isEqualTo(new OutboundPolicy.Verdict.Allowed());
        assertThat(dns.lookups).isEmpty();
        assertThat(policy.check(URI.create("http://internal.example.com/"))).isInstanceOf(OutboundPolicy.Verdict.Refused.class);
    }

    @Test
    void theDefaultPolicyAllowsNothingInternal() {
        assertThat(policy().check(URI.create("http://receiver:9000/"))).isInstanceOf(OutboundPolicy.Verdict.Refused.class);
    }

    private OutboundPolicy policy(String... allowlist) {
        return new OutboundPolicy(new OutboundProperties(List.of(allowlist)), dns);
    }
}
