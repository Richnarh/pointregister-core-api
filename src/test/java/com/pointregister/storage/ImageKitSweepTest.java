package com.pointregister.storage;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.ByteArrayOutputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;

import static org.assertj.core.api.Assertions.assertThat;

/** The sweep of abandoned uploads, against a fake ImageKit: it asks for old incoming files and deletes only those. */
class ImageKitSweepTest {
    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
    private static final UUID ORG_A = UUID.fromString("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b");

    @Test
    void it_deletes_only_old_incoming_uploads() {
        String a = "/pointregister/private/org/" + ORG_A;
        String found = "[" + String.join(",",
                file("i1", a + "/media/incoming/u1.jpg"),
                file("i2", a + "/imports/incoming/u2.xlsx"),
                // the search should not return these, but if it did they must stay
                file("k1", a + "/media/f1.jpg"),
                file("k2", "/pointregister/private/org/not-an-org/media/incoming/u3.jpg"),
                file("k3", "/other/private/org/" + ORG_A + "/media/incoming/u4.jpg")) + "]";
        FakeImageKit fake = new FakeImageKit(List.of(found, "[]"));
        int n = store(fake).sweepUnconfirmed(Duration.ofHours(1), 5000);

        assertThat(n).isEqualTo(2);
        String search = fake.searches.getFirst();
        assertThat(search).contains("tags IN [\"pointregister-incoming\"]")
                .contains("path : \"/pointregister/private/org/\"")
                .contains("createdAt < \"2026-12-12T09:00:00\"");
        assertThat(fake.deleted).hasSize(1);
        assertThat(fake.deleted.getFirst()).contains("\"i1\"").contains("\"i2\"").doesNotContain("k1", "k2", "k3");
        // every call carries the private key, none follows a redirect (the client is the store's own)
        assertThat(fake.auth).allMatch(h -> h.startsWith("Basic "));
    }

    @Test
    void nothing_found_deletes_nothing() {
        FakeImageKit fake = new FakeImageKit(List.of("[]"));
        assertThat(store(fake).sweepUnconfirmed(Duration.ofHours(1), 5000)).isZero();
        assertThat(fake.deleted).isEmpty();
    }

    private static String file(String id, String path) {
        return "{\"fileId\":\"" + id + "\",\"filePath\":\"" + path + "\"}";
    }

    private static ImageKitStorage store(HttpClient http) {
        StorageProperties p = new StorageProperties("imagekit", "", "auto", "", "", "", "", "", 15L << 20, 300, 300, "",
                "public_abc", "private_xyz", "https://ik.imagekit.io/demo", "pointregister", "https://api.imagekit.io/v1",
                "https://upload.imagekit.io/api");
        return new ImageKitStorage(p, http, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** Answers searches from a script, in order, and records batch deletes. */
    static final class FakeImageKit extends HttpClient {
        final List<String> answers;
        final List<String> searches = new ArrayList<>();
        final List<String> deleted = new ArrayList<>();
        final List<String> auth = new ArrayList<>();
        int next;

        FakeImageKit(List<String> answers) {
            this.answers = answers;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler) {
            auth.add(req.headers().firstValue("Authorization").orElse(""));
            String uri = req.uri().toString();
            if (uri.endsWith("/files/batch/deleteByFileIds")) {
                deleted.add(body(req));
                return (HttpResponse<T>) response(req, "{\"successfullyDeletedFileIds\":[]}");
            }
            String q = req.uri().getRawQuery();
            String sq = q.substring(q.indexOf("searchQuery=") + "searchQuery=".length());
            searches.add(URLDecoder.decode(sq, StandardCharsets.UTF_8));
            return (HttpResponse<T>) response(req, next < answers.size() ? answers.get(next++) : "[]");
        }

        private static String body(HttpRequest req) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            req.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
                public void onNext(ByteBuffer b) { byte[] a = new byte[b.remaining()]; b.get(a); out.writeBytes(a); }
                public void onError(Throwable t) { }
                public void onComplete() { }
            });
            return out.toString(StandardCharsets.UTF_8);
        }

        private static HttpResponse<byte[]> response(HttpRequest req, String body) {
            return new HttpResponse<>() {
                public int statusCode() { return 200; }
                public HttpRequest request() { return req; }
                public Optional<HttpResponse<byte[]>> previousResponse() { return Optional.empty(); }
                public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (k, v) -> true); }
                public byte[] body() { return body.getBytes(StandardCharsets.UTF_8); }
                public Optional<SSLSession> sslSession() { return Optional.empty(); }
                public URI uri() { return req.uri(); }
                public Version version() { return Version.HTTP_1_1; }
            };
        }

        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h) { throw new UnsupportedOperationException(); }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h, HttpResponse.PushPromiseHandler<T> p) { throw new UnsupportedOperationException(); }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { return null; }
        @Override public SSLParameters sslParameters() { return null; }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
    }
}
