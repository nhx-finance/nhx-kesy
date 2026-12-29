package com.javaguy.nhx.config;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class AzureHttpTransportSmokeTest {

    @Test
    void azureHttpClientExecutesRealRequestOverConfiguredNettyTransport() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/probe", exchange -> {
            byte[] body = "pong".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            HttpClient client = HttpClient.createDefault();
            int port = server.getAddress().getPort();
            HttpResponse response = client.send(new HttpRequest(HttpMethod.GET, "http://127.0.0.1:" + port + "/probe"))
                    .block();
            assertThat(response).isNotNull();
            assertThat(response.getStatusCode()).isEqualTo(200);
            assertThat(response.getBodyAsString().block()).isEqualTo("pong");
        } finally {
            server.stop(0);
        }
    }
}
