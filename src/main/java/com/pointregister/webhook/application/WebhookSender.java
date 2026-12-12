package com.pointregister.webhook.application;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * POSTs one delivery: 10 seconds at most, no redirects followed, and only to an address on the internet. The host is
 * resolved once per try; the addresses inside a network ({@link WebhookRules#refused}) are dropped, and the connection
 * goes to one of the addresses that were checked, never to a second lookup's answer (so a name that changes its address
 * between the check and the connection cannot reach inside our network). TLS still checks the certificate against the
 * host name, which is also sent as SNI.
 */
@Component
class WebhookSender {
    static final Duration TIMEOUT = Duration.ofSeconds(10);
    static final int BODY_LIMIT = 2048;

    /**
     * {@code status} null: no answer came, {@code error} says why. {@code retryAfter}: the answer's Retry-After header,
     * as sent.
     */
    record Result(Integer status, String body, int durationMs, String error, String retryAfter) {
        Result(Integer status, String body, int durationMs, String error) {
            this(status, body, durationMs, error, null);
        }

        boolean ok() {
            return status != null && WebhookRules.success(status);
        }
    }

    /** Looks a host name up: the system's resolver, or a fake in tests. */
    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** Makes the POST to one of {@code addresses} (already checked), within the time left. */
    interface Connector {
        Result post(URI uri, List<InetAddress> addresses, Map<String, String> headers, String body, long started);
    }

    private final boolean localDev;
    private final Resolver resolver;
    private final Connector connector;

    @Autowired
    WebhookSender(Environment env) {
        this(env.acceptsProfiles(Profiles.of("local")), InetAddress::getAllByName, WebhookSender::connect);
    }

    WebhookSender(boolean localDev, Resolver resolver, Connector connector) {
        this.localDev = localDev;
        this.resolver = resolver;
        this.connector = connector;
    }

    Result send(String url, String body, String eventType, String eventId, String signature) {
        long start = System.nanoTime();
        URI uri;
        try {
            uri = WebhookRules.url(url, localDev);
        } catch (RuntimeException e) {
            return new Result(null, null, 0, "The endpoint's address is not allowed.");
        }
        Checked checked = check(uri.getHost());
        if (checked.refusal() != null) return new Result(null, null, millis(start), checked.refusal());
        Map<String, String> headers = Map.of(
                "User-Agent", "PointRegister-Webhooks/1",
                "PointRegister-Event", eventType,
                "PointRegister-Event-Id", eventId,
                "PointRegister-Signature", signature);
        return connector.post(uri, checked.addresses(), headers, body, start);
    }

    /** The addresses a try may connect to, or why none. */
    record Checked(List<InetAddress> addresses, String refusal) {
    }

    /**
     * Resolves the host once and keeps the addresses on the internet; on the local profile, localhost is kept as it is.
     * A host with none left is refused.
     */
    Checked check(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        InetAddress[] all;
        try {
            all = resolver.resolve(h);
        } catch (Exception e) {
            return new Checked(List.of(), "The endpoint's host name could not be found.");
        }
        if (all == null || all.length == 0) return new Checked(List.of(), "The endpoint's host name could not be found.");
        boolean local = localDev && WebhookRules.isLocalhost(host);
        List<InetAddress> kept = new ArrayList<>();
        for (InetAddress a : all) {
            if (local || !WebhookRules.refused(a)) kept.add(a);
        }
        if (kept.isEmpty()) return new Checked(List.of(), "The endpoint's address is inside a private network: refused.");
        return new Checked(List.copyOf(kept), null);
    }

    /**
     * A resolver that answers the checked addresses for the endpoint's host, and nothing for any other name: the
     * connection cannot look the name up again.
     */
    static DnsResolver pinned(String host, List<InetAddress> addresses) {
        String expected = bare(host).toLowerCase(Locale.ROOT);
        InetAddress[] fixed = addresses.toArray(InetAddress[]::new);
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String name) throws UnknownHostException {
                if (name == null || !bare(name).toLowerCase(Locale.ROOT).equals(expected)) throw new UnknownHostException(name);
                return fixed.clone();
            }

            @Override
            public String resolveCanonicalHostname(String name) {
                return name;
            }
        };
    }

    private static String bare(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    /**
     * The real POST: a client of its own for this try, whose resolver is pinned to the checked addresses, with no proxy,
     * no redirects, no retries and no cookies. The whole try, the answer's body included, keeps to the 10 seconds; at
     * most the first 2 KB of the body is read.
     */
    static Result connect(URI uri, List<InetAddress> addresses, Map<String, String> headers, String body, long started) {
        Timeout timeout = Timeout.of(TIMEOUT);
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(pinned(uri.getHost(), addresses))
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout).setSocketTimeout(timeout).build())
                .setMaxConnTotal(1)
                .build();
        CloseableHttpClient client = HttpClients.custom()
                .setConnectionManager(manager)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableAuthCaching()
                .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(timeout).setConnectionRequestTimeout(timeout).build())
                .build();
        HttpPost post = new HttpPost(uri);
        headers.forEach(post::setHeader);
        post.setEntity(new StringEntity(body, ContentType.APPLICATION_JSON.withCharset(StandardCharsets.UTF_8)));
        CompletableFuture<Result> call = new CompletableFuture<>();
        Thread.ofVirtual().name("webhook-send").start(() -> {
            try {
                // opened, not executed with a handler: a handler's end drains the rest of the body, so a receiver that
                // answers 200 with a large or endless body would be recorded as a timeout. Read 2 KB, then abort.
                var response = client.executeOpen(null, post, null);
                try {
                    Header retry = response.getFirstHeader("Retry-After");
                    HttpEntity entity = response.getEntity();
                    String excerpt = null;
                    if (entity != null) {
                        InputStream in = entity.getContent();
                        excerpt = WebhookRules.excerpt(new String(in.readNBytes(BODY_LIMIT), StandardCharsets.UTF_8));
                    }
                    call.complete(new Result(response.getCode(), excerpt, millis(started), null, retry == null ? null : retry.getValue()));
                } finally {
                    post.cancel();
                    response.close();
                }
            } catch (UnknownHostException e) {
                call.complete(new Result(null, null, millis(started), "The endpoint's host name could not be found."));
            } catch (java.net.SocketTimeoutException e) {
                call.complete(new Result(null, null, millis(started), "No answer within 10 seconds."));
            } catch (Throwable e) {
                call.complete(new Result(null, null, millis(started), WebhookRules.error("Could not connect: " + e.getClass().getSimpleName())));
            }
        });
        try {
            long left = Math.max(1, TIMEOUT.toMillis() - (System.nanoTime() - started) / 1_000_000);
            return call.get(left, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            post.cancel();
            return new Result(null, null, millis(started), "No answer within 10 seconds.");
        } catch (InterruptedException e) {
            post.cancel();
            Thread.currentThread().interrupt();
            return new Result(null, null, millis(started), "The try was interrupted.");
        } catch (ExecutionException e) {
            return new Result(null, null, millis(started), "The try could not be made.");
        } finally {
            client.close(CloseMode.IMMEDIATE);
        }
    }

    private static int millis(long start) {
        return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - start) / 1_000_000);
    }
}
