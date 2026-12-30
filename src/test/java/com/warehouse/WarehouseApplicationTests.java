package com.warehouse;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Import(PostgresTestConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class WarehouseApplicationTests {

    @LocalServerPort
    private int port;

    @Test
    void healthEndpointReturnsUp() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertEquals("UP", JsonMapper.builder().build().readTree(response.body()).path("status").stringValue());
        }
    }

    @Test
    void localAuthenticationIsUnavailableWithoutLocalProfile() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/me"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertEquals(401, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
            var metrics = HttpRequest.newBuilder(request.uri().resolve("/actuator/metrics")).GET().build();
            assertEquals(401, client.send(metrics, HttpResponse.BodyHandlers.ofString()).statusCode());
            var csrf = HttpRequest.newBuilder(request.uri().resolve("/csrf")).GET().build();
            assertEquals(401, client.send(csrf, HttpResponse.BodyHandlers.ofString()).statusCode());
            for (String action : new String[]{"login", "logout"}) {
                var command = HttpRequest.newBuilder(request.uri().resolve("/api/v1/auth/" + action))
                        .POST(HttpRequest.BodyPublishers.noBody()).build();
                assertEquals(403, client.send(command, HttpResponse.BodyHandlers.ofString()).statusCode());
            }
        }
    }
}
