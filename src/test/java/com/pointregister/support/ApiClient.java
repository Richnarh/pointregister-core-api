package com.pointregister.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A small JSON client for the API under test. */
public final class ApiClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    private final String base;
    private final Map<String, String> headers;

    public ApiClient(int port) {
        this("http://localhost:" + port + "/api/v1", Map.of());
    }

    private ApiClient(String base, Map<String, String> headers) {
        this.base = base;
        this.headers = headers;
    }

    /** A client that also sends this header on every request (e.g. X-Forwarded-For, as Nginx sets it). */
    public ApiClient withHeader(String name, String value) {
        Map<String, String> more = new LinkedHashMap<>(headers);
        more.put(name, value);
        return new ApiClient(base, Map.copyOf(more));
    }

    public record Response(int status, JsonNode body, HttpResponse<String> raw) {
        public JsonNode data() {
            return body.path("data");
        }

        public String error() {
            return body.path("error").asString();
        }

        /** The refresh cookie the response set, if any. */
        public Optional<String> refreshCookie() {
            return raw.headers().allValues("set-cookie").stream()
                    .filter(c -> c.startsWith("asset_rt="))
                    .map(c -> c.substring("asset_rt=".length(), c.indexOf(';')))
                    .filter(v -> !v.isEmpty())
                    .findFirst();
        }
    }

    /** A file the API answers with (a PDF, a workbook): its status, content type and bytes. */
    public record FileResponse(int status, String contentType, byte[] bytes) {
    }

    public FileResponse file(String path, String token) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("X-Requested-With", "test").GET();
            headers.forEach(b::header);
            if (token != null) b.header("Authorization", "Bearer " + token);
            HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new FileResponse(r.statusCode(), r.headers().firstValue("content-type").orElse(""), r.body());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Puts bytes at a pre-signed upload link, as the browser does; the status. */
    public static int upload(String url, String contentType, byte[] bytes) {
        try {
            return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", contentType)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public Response get(String path, String token) {
        return send("GET", path, token, null, null);
    }

    public Response post(String path, String token, Object body) {
        return send("POST", path, token, body, null);
    }

    public Response patch(String path, String token, Object body) {
        return send("PATCH", path, token, body, null);
    }

    public Response put(String path, String token, Object body) {
        return send("PUT", path, token, body, null);
    }

    public Response refresh(String refreshCookie) {
        return send("POST", "/auth/refresh", null, null, refreshCookie);
    }

    public Response send(String method, String path, String token, Object body, String refreshCookie) {
        return send(method, path, token, body, refreshCookie, null);
    }

    /** The routes that create an account or a membership: they need the legal documents accepted (Act 843). */
    private static final java.util.Set<String> AGREEING = java.util.Set.of("/auth/signup", "/auth/google", "/auth/apple", "/invitations/accept");
    private volatile List<Map<String, String>> currentLegal;

    /**
     * The body with {@code acceptedLegal} set to the current versions when a sign-up or invitation body leaves it out,
     * as the sign-up page does when the boxes are ticked. A body that names it (a test of refusals) is sent as it is.
     */
    @SuppressWarnings("unchecked")
    private Object withAgreement(String method, String path, Object body) {
        if (!"POST".equals(method) || !(body instanceof Map<?, ?> map) || map.containsKey("acceptedLegal")) return body;
        String bare = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        if (!AGREEING.contains(bare)) return body;
        Map<String, Object> copy = new java.util.LinkedHashMap<>((Map<String, Object>) map);
        copy.put("acceptedLegal", currentLegal());
        return copy;
    }

    /** {type, version} of each legal document in force. */
    public List<Map<String, String>> currentLegal() {
        List<Map<String, String>> c = currentLegal;
        if (c != null) return c;
        List<Map<String, String>> out = new java.util.ArrayList<>();
        for (String type : List.of("terms", "privacy", "dpa")) {
            Response r = send("GET", "/legal/" + type, null, null, null, null);
            if (r.status() == 200) out.add(Map.of("type", type, "version", r.data().path("version").asString()));
        }
        currentLegal = List.copyOf(out);
        return currentLegal;
    }

    /** {@code cookies}: more cookies to send, as a Cookie header value ("name=value; name2=value2"). */
    public Response send(String method, String path, String token, Object body, String refreshCookie, String cookies) {
        body = withAgreement(method, path, body);
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                    .header("Content-Type", "application/json")
                    .header("X-Requested-With", "test")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            headers.forEach(b::header);
            if (token != null) b.header("Authorization", "Bearer " + token);
            String cookie = refreshCookie == null ? null : "asset_rt=" + refreshCookie;
            if (cookies != null) cookie = cookie == null ? cookies : cookie + "; " + cookies;
            if (cookie != null) b.header("Cookie", cookie);
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            String text = r.body() == null ? "" : r.body().trim();
            JsonNode json = text.startsWith("{") || text.startsWith("[") ? JSON.readTree(text) : JSON.createObjectNode();
            return new Response(r.statusCode(), json, r);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
