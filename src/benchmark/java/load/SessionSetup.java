package load;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

import static load.OrderLoad.JSON;

// One real login per preallocated VU outside the arrival window. No shared cookie store.
final class SessionSetup {
    private final URI base;

    SessionSetup(int port) {
        base = URI.create("http://127.0.0.1:" + port);
    }

    private HttpResponse<String> send(HttpClient client, String path, String cookie, JsonNode csrf, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10));
        if (cookie != null) request.header("Cookie", cookie);
        if (csrf != null) {
            request.header(csrf.get("headerName").asString(), csrf.get("token").asString())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        }
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != (path.endsWith("logout") ? 204 : 200))
            throw new IllegalStateException(path + " returned " + response.statusCode());
        return response;
    }

    private static String cookie(HttpResponse<?> response) {
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    List<Map<String,Object>> login(int vus, String secret) throws Exception {
        var sessions = new ArrayList<Map<String,Object>>();
        var cookies = new HashSet<String>();
        try (var client = HttpClient.newHttpClient()) {
            for (int id = 1; id <= vus; id++) {
                var guest = send(client, "/csrf", null, null, null);
                // Both values are generated ASCII identifiers / UUIDs.
                var signedIn = send(client, "/api/v1/auth/login", cookie(guest), JSON.readTree(guest.body()),
                        "username=customer%03d&password=%s".formatted(id, secret));
                var cookie = cookie(signedIn);
                if (cookie.equals(cookie(guest)) || !cookies.add(cookie)
                        || JSON.readTree(signedIn.body()).path("customerId").asInt() != id)
                    throw new IllegalStateException("Invalid login identity or session rotation");
                var csrf = JSON.readTree(send(client, "/csrf", cookie, null, null).body());
                sessions.add(Map.of("id",id,"cookie",cookie,"header",csrf.get("headerName").asString(),
                        "token",csrf.get("token").asString()));
            }
        }
        return sessions;
    }

    static long flows(Path log, Map<String,Object> out, int every, int requests) throws Exception {
        var login = new ArrayList<Double>();
        var flow = new ArrayList<Double>();
        if (every > 0) {
            for (String line : Files.readAllLines(log)) {
                if (!line.startsWith("F,")) continue;
                var parts = line.split(",");
                if (!parts[1].isEmpty()) login.add(Double.parseDouble(parts[1]));
                flow.add(Double.parseDouble(parts[2]));
            }
            if (flow.size() != requests || login.size() != (requests + every - 1) / every)
                throw new IllegalStateException("Missing login or checkout flow");
        }
        login.sort(Double::compare);
        flow.sort(Double::compare);
        out.put("login_p95_ms", login.isEmpty() ? "" : login.get((int)Math.ceil(.95*login.size())-1));
        out.put("flow_p95_ms", flow.isEmpty() ? "" : flow.get((int)Math.ceil(.95*flow.size())-1));
        return login.size();
    }

    void logout(List<Map<String,Object>> sessions) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (var user : sessions) {
                var csrf = JSON.createObjectNode().put("headerName",user.get("header").toString())
                        .put("token",user.get("token").toString());
                send(client, "/api/v1/auth/logout", user.get("cookie").toString(), csrf, "");
            }
        }
    }
}
