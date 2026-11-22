package dev.adityaraj.steadyflow.webhook.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * ADR 0018: which resolved addresses a webhook may never be sent to. Every case is an IP literal, which
 * {@link InetAddress#getByName} parses without a DNS lookup.
 */
class AddressClassifierTest {

    @ParameterizedTest(name = "{0} is refused: {1}")
    @CsvSource({
            "127.0.0.1,         loopback",
            "127.255.255.254,   loopback",
            "::1,               loopback",
            "0.0.0.0,           unspecified",
            "::,                unspecified",
            "0.1.2.3,           this network",
            "10.0.0.1,          private",
            "10.255.255.255,    private",
            "172.16.0.1,        private",
            "172.31.255.255,    private",
            "192.168.1.1,       private",
            "169.254.169.254,   link-local",       // cloud instance metadata
            "fe80::1,           link-local",
            "fc00::1,           unique local",
            "fd00:ec2::254,     unique local",     // AWS instance metadata over IPv6
            "100.64.0.1,        carrier-grade NAT",
            "100.127.255.255,   carrier-grade NAT",
            "224.0.0.1,         multicast",
            "ff02::1,           multicast",
            "255.255.255.255,   broadcast",
            "::ffff:127.0.0.1,  loopback",         // IPv4-mapped: Java returns the IPv4 address
            "::ffff:10.0.0.1,   private",
            "64:ff9b::a00:1,    private",          // NAT64 wrapping 10.0.0.1
            "64:ff9b::7f00:1,   loopback",         // NAT64 wrapping 127.0.0.1
            "127.1,             loopback",         // short form, parsed by Java as 127.0.0.1
            "2130706433,        loopback",         // one 32-bit number, also 127.0.0.1
    })
    void refuses(String literal, String reason) throws Exception {
        assertThat(AddressClassifier.whyRefused(InetAddress.getByName(literal))).contains(reason);
    }

    @ParameterizedTest(name = "{0} is allowed")
    @ValueSource(strings = {
            "8.8.8.8",
            "93.184.215.14",
            "11.0.0.1",
            "172.15.255.255",     // just below 172.16.0.0/12
            "172.32.0.1",         // just above it
            "100.63.255.255",     // just below 100.64.0.0/10
            "100.128.0.1",        // just above it
            "169.253.255.255",
            "192.169.0.1",
            "223.255.255.255",    // just below multicast
            "2606:4700:4700::1111",
            "2001:4860:4860::8888",
            "fbff::1",            // just below fc00::/7
            "fe00::1",            // just above it, below link-local
            "64:ff9b::808:808",   // NAT64 wrapping 8.8.8.8
    })
    void allows(String literal) throws Exception {
        assertThat(AddressClassifier.whyRefused(InetAddress.getByName(literal))).isEmpty();
    }
}
