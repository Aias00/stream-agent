package org.streamagent;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.streamagent.gateway.security.ApiResponseHeaders;

class ChatAssetCacheTest {
    private WebTestClient client() {
        return WebTestClient.bindToWebHandler(
                        exchange -> {
                            exchange.getResponse()
                                    .getHeaders()
                                    .setCacheControl("public, max-age=14400");
                            return exchange.getResponse().setComplete();
                        })
                .webFilter(new ApiResponseHeaders())
                .build();
    }

    @Test
    void mutableChatEntryAndStandaloneModulesCannotBeCached() {
        for (String path :
                new String[] {
                    "/",
                    "/index.html",
                    "/chat-controller.js",
                    "/durable-client.js",
                    "/account-storage.js",
                    "/client-ownership.js",
                    "/pcm-worklet.js"
                })
            client().get()
                    .uri(path)
                    .exchange()
                    .expectHeader()
                    .valueEquals("Cache-Control", "no-store");
    }

    @Test
    void contentHashedAssetsKeepTheirCachePolicy() {
        client().get()
                .uri("/assets/index-abcd1234.js")
                .exchange()
                .expectHeader()
                .valueEquals("Cache-Control", "public, max-age=14400");
    }

    @Test
    void apiResponsesRemainUncacheable() {
        client().get()
                .uri("/api/sessions/example")
                .exchange()
                .expectHeader()
                .valueEquals("Cache-Control", "no-store");
    }
}
