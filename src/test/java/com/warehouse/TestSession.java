package com.warehouse;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

// Explicit cookies allow anonymous, stale and authenticated sessions on the same HTTP client.
final class TestSession {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient client;
    private final int port;
    String cookie;
    String header;
    String token;

    TestSession(HttpClient client, int port) throws Exception {
        this.client = client;
        this.port = port;
        refresh();
    }

    static TestSession login(HttpClient client, int port, String user, String password) throws Exception {
        var session = new TestSession(client, port);
        assertThat(session.signIn(user, password, true).statusCode()).isEqualTo(200);
        session.refresh();
        return session;
    }

    void refresh() throws Exception {
        var request = request("/csrf").GET();
        if (cookie != null) request.header("Cookie", cookie);
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        if (cookie == null) cookie = cookie(response);
        var body = JSON.readTree(response.body());
        header = body.path("headerName").asString();
        token = body.path("token").asString();
        assertThat(token.isBlank()).isFalse();
    }

    HttpResponse<String> signIn(String user, String password, boolean csrf) throws Exception {
        String form = "username=" + URLEncoder.encode(user, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        var request = request("/api/v1/auth/login").header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
        apply(request, csrf);
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200) cookie = cookie(response);
        return response;
    }

    void apply(HttpRequest.Builder request, boolean csrf) {
        request.header("Cookie", cookie);
        if (csrf) request.header(header, token);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
    }

    private static String cookie(HttpResponse<?> response) {
        return response.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("JSESSIONID=")).findFirst().orElseThrow().split(";", 2)[0];
    }
}
