package com.jade.internalauth.http;

import java.time.Duration;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.reactive.function.client.WebClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import io.netty.channel.ChannelOption;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * Applies the timeouts to the Boot-provided {@link WebClient.Builder}, which every internal client uses.
 *
 * <p>The response timeout is the longest silence allowed while waiting for and reading a response, not a total
 * deadline. Nothing is retried: Reactor Netty's own one-time resend is switched off because it also applies to
 * requests that are not idempotent.
 */
@AutoConfiguration
@ConditionalOnClass({ WebClient.class, HttpClient.class, WebClientCustomizer.class })
@EnableConfigurationProperties(RemoteHttpProperties.class)
public class RemoteHttpClientAutoConfiguration {

    @Bean(destroyMethod = "dispose")
    ConnectionProvider remoteHttpConnectionProvider(RemoteHttpProperties properties) {
        return ConnectionProvider.builder("remote-http")
                .maxConnections(properties.maxConnections())
                .pendingAcquireTimeout(properties.poolAcquireTimeout())
                // drop idle connections well before the server's keep-alive closes them under us
                .maxIdleTime(Duration.ofSeconds(20))
                .build();
    }

    @Bean
    WebClientCustomizer remoteHttpTimeouts(ConnectionProvider remoteHttpConnectionProvider,
            RemoteHttpProperties properties) {
        HttpClient client = HttpClient.create(remoteHttpConnectionProvider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS,
                        Math.toIntExact(properties.connectTimeout().toMillis()))
                .responseTimeout(properties.responseTimeout())
                .disableRetry(true);
        return builder -> builder.clientConnector(new ReactorClientHttpConnector(client));
    }
}
