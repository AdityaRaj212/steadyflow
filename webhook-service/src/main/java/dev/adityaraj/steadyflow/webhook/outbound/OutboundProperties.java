package dev.adityaraj.steadyflow.webhook.outbound;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code steadyflow.outbound.allowlist} (ADR 0018): destinations exempt from the address policy, for local
 * development and tests only. Each entry is an address range ({@code 127.0.0.0/8}, {@code ::1}) or a hostname
 * ({@code receiver}), which is then trusted without being resolved. Empty by default, as production should be.
 */
@ConfigurationProperties("steadyflow.outbound")
public record OutboundProperties(@DefaultValue List<String> allowlist) {

    public OutboundProperties {
        allowlist = allowlist.stream().map(String::strip).filter(entry -> !entry.isEmpty()).toList();
        for (String entry : allowlist) {
            if (Cidr.looksLikeAddress(entry)) {
                try {
                    Cidr.parse(entry);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("steadyflow.outbound.allowlist: " + e.getMessage());
                }
            }
        }
    }

    /** The hostname entries, lower-cased. */
    List<String> hosts() {
        return allowlist.stream().filter(entry -> !Cidr.looksLikeAddress(entry)).map(h -> h.toLowerCase(Locale.ROOT)).toList();
    }

    List<Cidr> ranges() {
        List<Cidr> ranges = new ArrayList<>();
        allowlist.stream().filter(Cidr::looksLikeAddress).forEach(entry -> ranges.add(Cidr.parse(entry)));
        return ranges;
    }
}
