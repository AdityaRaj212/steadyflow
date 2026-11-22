package dev.adityaraj.steadyflow.webhook.outbound;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Which addresses a webhook may never be sent to (ADR 0018), as a pure function over resolved bytes. Checking
 * the bytes rather than the URL text is what catches spellings like {@code 2130706433} (127.0.0.1): whatever
 * the text, the client connects to an address, and that is what is judged.
 *
 * <p>{@code InetAddress.isSiteLocalAddress} is not used for IPv6: it means the obsolete {@code fec0::/10},
 * not unique-local {@code fc00::/7} (RFC 4193). Carrier-grade NAT {@code 100.64.0.0/10} has no JDK method.
 */
final class AddressClassifier {

    // Checked in order; the first match names the reason.
    private static final List<Map.Entry<Cidr, String>> REFUSED = List.of(
            range("0.0.0.0/32", "unspecified"),
            range("::/128", "unspecified"),
            range("0.0.0.0/8", "this network"),
            range("127.0.0.0/8", "loopback"),
            range("::1/128", "loopback"),
            range("10.0.0.0/8", "private"),
            range("172.16.0.0/12", "private"),
            range("192.168.0.0/16", "private"),
            range("100.64.0.0/10", "carrier-grade NAT"),
            range("169.254.0.0/16", "link-local"),
            range("fe80::/10", "link-local"),
            range("fc00::/7", "unique local"),
            range("224.0.0.0/4", "multicast"),
            range("ff00::/8", "multicast"),
            range("255.255.255.255/32", "broadcast"));

    private static final Cidr NAT64 = Cidr.parse("64:ff9b::/96");

    private AddressClassifier() {
    }

    /** Why this address is refused, or empty if a webhook may be sent to it. */
    static Optional<String> whyRefused(InetAddress address) {
        if (address instanceof Inet6Address && NAT64.contains(address)) {
            // 64:ff9b::/96 carries an IPv4 address in its last 4 bytes, and a NAT64 gateway connects to it.
            return whyRefused(embeddedIpv4(address.getAddress()));
        }
        return REFUSED.stream().filter(entry -> entry.getKey().contains(address)).map(Map.Entry::getValue).findFirst();
    }

    private static InetAddress embeddedIpv4(byte[] ipv6) {
        try {
            return InetAddress.getByAddress(new byte[] {ipv6[12], ipv6[13], ipv6[14], ipv6[15]});
        } catch (UnknownHostException e) {
            throw new IllegalStateException("4 bytes is always a valid IPv4 address", e);
        }
    }

    private static Map.Entry<Cidr, String> range(String cidr, String reason) {
        return Map.entry(Cidr.parse(cidr), reason);
    }
}
