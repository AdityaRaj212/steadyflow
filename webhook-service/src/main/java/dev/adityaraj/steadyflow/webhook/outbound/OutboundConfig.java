package dev.adityaraj.steadyflow.webhook.outbound;

import java.net.InetAddress;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The policy is needed by both roles: the API checks on save, workers check before each send. */
@Configuration(proxyBeanMethods = false)
public class OutboundConfig {

    @Bean
    OutboundPolicy outboundPolicy(OutboundProperties settings) {
        return new OutboundPolicy(settings, InetAddress::getAllByName);
    }
}
