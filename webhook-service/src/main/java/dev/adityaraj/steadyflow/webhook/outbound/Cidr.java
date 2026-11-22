package dev.adityaraj.steadyflow.webhook.outbound;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * An address range such as {@code 10.0.0.0/8} or {@code fc00::/7}; a bare address is a range of one. The JDK
 * has no CIDR type, and matching is a byte comparison, so it's written here rather than added as a dependency.
 */
record Cidr(byte[] network, int prefixLength) {

    // Dotted-quad IPv4, or anything with a colon (no hostname has one) made of IPv6 characters. Anything else
    // in the allowlist is a hostname, and is never passed to InetAddress, which would look it up in DNS.
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}(/\\d{1,3})?");
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:.]*:[0-9a-fA-F:.]*(/\\d{1,3})?");

    static boolean looksLikeAddress(String text) {
        return IPV4.matcher(text).matches() || IPV6.matcher(text).matches();
    }

    static Cidr parse(String text) {
        if (!looksLikeAddress(text)) {
            throw new IllegalArgumentException("not an address or address/prefix: '" + text + "'");
        }
        int slash = text.indexOf('/');
        String address = slash < 0 ? text : text.substring(0, slash);
        byte[] bytes;
        try {
            bytes = InetAddress.getByName(address).getAddress();  // a literal, so no DNS lookup
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("not an IP address: '" + address + "'");
        }
        int max = bytes.length * 8;
        int prefix;
        try {
            prefix = slash < 0 ? max : Integer.parseInt(text.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("bad prefix length in '" + text + "'");
        }
        if (prefix < 0 || prefix > max) {
            throw new IllegalArgumentException("prefix length must be 0 to " + max + " in '" + text + "'");
        }
        return new Cidr(mask(bytes, prefix), prefix);
    }

    boolean contains(InetAddress address) {
        byte[] bytes = address.getAddress();
        // IPv4 never matches an IPv6 range or the reverse. Java already turns IPv4-mapped IPv6 into IPv4.
        return bytes.length == network.length && java.util.Arrays.equals(mask(bytes, prefixLength), network);
    }

    private static byte[] mask(byte[] bytes, int prefix) {
        byte[] masked = bytes.clone();
        for (int i = 0; i < masked.length; i++) {
            int keep = Math.max(0, Math.min(8, prefix - i * 8));
            masked[i] &= (byte) (0xff << (8 - keep));
        }
        return masked;
    }
}
