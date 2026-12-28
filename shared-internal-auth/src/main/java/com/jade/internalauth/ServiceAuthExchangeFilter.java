package com.jade.internalauth;

import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;

/**
 * WebClient filter that attaches a fresh service token for one target service.
 * Register it on the WebClient built for that target, so the token's audience
 * always matches the host being called.
 */
public final class ServiceAuthExchangeFilter {

    private ServiceAuthExchangeFilter() {
    }

    public static ExchangeFilterFunction forAudience(InternalServiceTokens tokens, String audience) {
        return (request, next) -> next.exchange(ClientRequest.from(request)
                .headers(headers -> headers.set(InternalServiceAuthenticationFilter.HEADER,
                        "Bearer " + tokens.issue(audience)))
                .build());
    }
}
