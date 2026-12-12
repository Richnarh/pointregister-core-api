package com.pointregister.webhook.application;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSenderTest {

    private static InetAddress ip(String a) throws UnknownHostException {
        return InetAddress.getByName(a);
    }

    @Test
    void connectsOnlyToTheAddressThatWasChecked() throws Exception {
        // a name that answers a public address to the check and a private one to any later lookup
        AtomicInteger lookups = new AtomicInteger();
        InetAddress publicIp = ip("93.184.216.34");
        InetAddress privateIp = ip("10.0.0.5");
        WebhookSender.Resolver rebinding = host -> new InetAddress[]{lookups.getAndIncrement() == 0 ? publicIp : privateIp};
        AtomicReference<List<InetAddress>> reached = new AtomicReference<>();
        WebhookSender sender = new WebhookSender(false, rebinding, (uri, addresses, headers, body, started) -> {
            reached.set(addresses);
            return new WebhookSender.Result(200, null, 1, null);
        });

        WebhookSender.Result r = sender.send("https://hooks.example.com/in", "{}", "asset.created", "e1", "t=1,v1=x");

        assertThat(r.ok()).isTrue();
        assertThat(lookups.get()).isEqualTo(1);
        assertThat(reached.get()).containsExactly(publicIp);
        // the connection's own resolver answers the checked address, whatever the name says now
        var pinned = WebhookSender.pinned("hooks.example.com", reached.get());
        assertThat(pinned.resolve("hooks.example.com")).containsExactly(publicIp);
        assertThat(pinned.resolve("HOOKS.example.com")).containsExactly(publicIp);
        assertThatThrownBy(() -> pinned.resolve("other.example.com")).isInstanceOf(UnknownHostException.class);
        assertThat(lookups.get()).isEqualTo(1);
    }

    @Test
    void dropsAddressesInsideANetworkAndRefusesAHostWithNoneLeft() throws Exception {
        InetAddress publicIp = ip("93.184.216.34");
        List<List<InetAddress>> calls = new ArrayList<>();
        WebhookSender.Connector connector = (uri, addresses, headers, body, started) -> {
            calls.add(addresses);
            return new WebhookSender.Result(200, null, 1, null);
        };
        WebhookSender mixed = new WebhookSender(false, host -> new InetAddress[]{ip("10.0.0.5"), publicIp, ip("169.254.169.254")}, connector);
        assertThat(mixed.send("https://hooks.example.com/in", "{}", "asset.created", "e1", "s").ok()).isTrue();
        assertThat(calls.getFirst()).containsExactly(publicIp);

        WebhookSender inside = new WebhookSender(false, host -> new InetAddress[]{ip("10.0.0.5"), ip("127.0.0.1")}, connector);
        WebhookSender.Result r = inside.send("https://hooks.example.com/in", "{}", "asset.created", "e1", "s");
        assertThat(r.status()).isNull();
        assertThat(r.error()).contains("private network");
        assertThat(calls).hasSize(1);

        WebhookSender unknown = new WebhookSender(false, host -> {
            throw new UnknownHostException(host);
        }, connector);
        assertThat(unknown.send("https://nowhere.example.com/in", "{}", "asset.created", "e1", "s").error()).contains("could not be found");
    }

    @Test
    void postsSignedAndKeepsTheFirst2KbAndTheRetryAfter() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        server.createContext("/in", exchange -> {
            seen.set(Map.of("event", exchange.getRequestHeaders().getFirst("PointRegister-Event"),
                    "signature", exchange.getRequestHeaders().getFirst("PointRegister-Signature"),
                    "type", exchange.getRequestHeaders().getFirst("Content-Type"),
                    "body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            exchange.getResponseHeaders().add("Retry-After", "120");
            byte[] big = "x".repeat(10_000).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(429, big.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(big);
            }
        });
        server.start();
        try {
            // the local profile lets http reach this machine; the name is pinned to the loopback address checked
            WebhookSender sender = new WebhookSender(true, InetAddress::getAllByName, WebhookSender::connect);
            String url = "http://localhost:" + server.getAddress().getPort() + "/in";
            WebhookSender.Result r = sender.send(url, "{\"id\":1}", "asset.created", "e1", "t=1,v1=abc");

            assertThat(r.status()).isEqualTo(429);
            assertThat(r.retryAfter()).isEqualTo("120");
            assertThat(r.body()).hasSize(2048);
            assertThat(seen.get()).containsEntry("event", "asset.created").containsEntry("signature", "t=1,v1=abc")
                    .containsEntry("body", "{\"id\":1}");
            assertThat(seen.get().get("type")).startsWith("application/json");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aReceiverThatAcceptsAndKeepsStreamingIsASuccessNotATimeout() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/in", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 0); // chunked, never ends on its own
            try (OutputStream out = exchange.getResponseBody()) {
                byte[] chunk = "y".repeat(4096).getBytes(StandardCharsets.UTF_8);
                long until = System.nanoTime() + 15_000_000_000L;
                while (System.nanoTime() < until) {
                    out.write(chunk);
                    out.flush();
                }
            } catch (java.io.IOException closed) {
                // the sender stopped reading: expected
            }
        });
        server.start();
        try {
            long start = System.nanoTime();
            WebhookSender.Result r = WebhookSender.connect(URI.create("http://localhost:" + server.getAddress().getPort() + "/in"),
                    List.of(InetAddress.getLoopbackAddress()), Map.of(), "{}", start);
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.error()).isNull();
            assertThat(r.body()).hasSize(2048);
            assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5_000);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRefusedConnectionIsAnAnswerlessTry() {
        // pinned to an address nobody listens on: no answer, and the reason
        WebhookSender.Result r = WebhookSender.connect(URI.create("http://localhost:1/in"), List.of(InetAddress.getLoopbackAddress()),
                Map.of(), "{}", System.nanoTime());
        assertThat(r.status()).isNull();
        assertThat(r.error()).startsWith("Could not connect");
    }
}
