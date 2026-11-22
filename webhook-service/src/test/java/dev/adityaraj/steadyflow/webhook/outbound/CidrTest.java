package dev.adityaraj.steadyflow.webhook.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CidrTest {

    @ParameterizedTest(name = "{0} contains {1}: {2}")
    @CsvSource({
            "10.0.0.0/8,      10.255.0.1,   true",
            "10.0.0.0/8,      11.0.0.1,     false",
            "172.16.0.0/12,   172.31.0.1,   true",
            "172.16.0.0/12,   172.32.0.1,   false",
            "100.64.0.0/10,   100.127.1.1,  true",
            "100.64.0.0/10,   100.128.0.0,  false",
            "127.0.0.1,       127.0.0.1,    true",    // no prefix means one address
            "127.0.0.1,       127.0.0.2,    false",
            "0.0.0.0/0,       8.8.8.8,      true",
            "fc00::/7,        fdff::1,      true",
            "fc00::/7,        fe00::1,      false",
            "::1/128,         ::1,          true",
            "10.0.0.0/8,      ::ffff:a00:1, true",    // IPv4-mapped is parsed as IPv4
            "10.0.0.0/8,      fc00::1,      false",   // different families never match
            "fc00::/7,        10.0.0.1,     false",
    })
    void containment(String cidr, String address, boolean expected) throws Exception {
        assertThat(Cidr.parse(cidr).contains(InetAddress.getByName(address))).isEqualTo(expected);
    }

    @Test
    void theNetworkPartIsMaskedSoExtraHostBitsDoNotMatter() throws Exception {
        assertThat(Cidr.parse("10.1.2.3/8").contains(InetAddress.getByName("10.200.0.1"))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.0/33", "::/129", "10.0.0.0/-1", "10.0.0.0/x", "receiver", "", "10.0.0.0/"})
    void rejectsAnythingThatIsNotAnAddressWithAValidPrefix(String text) {
        assertThatThrownBy(() -> Cidr.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void recognisesWhichEntriesLookLikeAddresses() {
        assertThat(Cidr.looksLikeAddress("10.0.0.0/8")).isTrue();
        assertThat(Cidr.looksLikeAddress("::1")).isTrue();
        assertThat(Cidr.looksLikeAddress("fc00::/7")).isTrue();
        assertThat(Cidr.looksLikeAddress("receiver")).isFalse();
        assertThat(Cidr.looksLikeAddress("example.com")).isFalse();
        assertThat(Cidr.looksLikeAddress("cafe.de")).as("only hex letters, still a hostname").isFalse();
        assertThat(Cidr.looksLikeAddress("10.0.0")).isFalse();
    }
}
