package com.pointregister.webhook.application;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * POSTs one delivery: 10 seconds at most, no redirects followed, and only to an address on the internet. The host is
 * resolved at every try and each of its addresses checked ({@link WebhookRules#refused}), so an endpoint that once
 * pointed outside cannot later reach inside our network. (A name that changes its address between the check and the
 * connection is the remaining gap: the connection itself is not pinned to the checked address.)
 */
@Component
class WebhookSender {
    static final Duration TIMEOUT = Duration.ofSeconds(10);

    /** {@code status} null: no answer came, {@code error} says why. */
    record Result(Integer status, String body, int durationMs, String error) {
        boolean ok() {
            return status != null && WebhookRules.success(status);
        }
    }

    private final HttpClient http;
    private final boolean localDev;

    WebhookSender(Environment env) {
        this.localDev = env.acceptsProfiles(Profiles.of("local"));
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    Result send(String url, String body, String eventType, String eventId, String signature) {
        long start = System.nanoTime();
        URI uri;
        try {
            uri = WebhookRules.url(url, localDev);
        } catch (RuntimeException e) {
            return new Result(null, null, 0, "The endpoint's address is not allowed.");
        }
        String refusal = refusal(uri.getHost());
        if (refusal != null) return new Result(null, null, 0, refusal);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("User-Agent", "PointRegister-Webhooks/1")
                .header("PointRegister-Event", eventType)
                .header("PointRegister-Event-Id", eventId)
                .header("PointRegister-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        // the whole try, the answer's body included, within the 10 seconds: a receiver that trickles its body is cut off
        CompletableFuture<HttpResponse<byte[]>> call = http.sendAsync(request, info -> new FirstBytes(2048));
        try {
            HttpResponse<byte[]> response = call.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            String excerpt = WebhookRules.excerpt(new String(response.body(), StandardCharsets.UTF_8));
            return new Result(response.statusCode(), excerpt, millis(start), null);
        } catch (TimeoutException e) {
            call.cancel(true);
            return new Result(null, null, millis(start), "No answer within 10 seconds.");
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            return new Result(null, null, millis(start), "The try was interrupted.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof HttpTimeoutException) return new Result(null, null, millis(start), "No answer within 10 seconds.");
            return new Result(null, null, millis(start), WebhookRules.error("Could not connect: " + cause.getClass().getSimpleName()));
        }
    }

    /**
     * Keeps the first {@code limit} bytes of a body and then stops reading (the subscription is cancelled), so a
     * receiver cannot make us read a large or endless body.
     */
    static final class FirstBytes implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        FirstBytes(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer b : items) {
                int n = Math.min(b.remaining(), limit - kept.size());
                if (n > 0) {
                    byte[] chunk = new byte[n];
                    b.get(chunk);
                    kept.write(chunk, 0, n);
                }
            }
            if (kept.size() >= limit) {
                subscription.cancel();
                result.complete(kept.toByteArray());
            } else {
                subscription.request(1);
            }
        }

        @Override
        public void onError(Throwable t) {
            if (!result.isDone()) result.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            result.complete(kept.toByteArray());
        }
    }

    /** Why the host may not be reached now, or null when every address it has is on the internet. */
    String refusal(String host) {
        if (localDev && WebhookRules.isLocalhost(host)) return null;
        InetAddress[] addresses;
        try {
            String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            addresses = InetAddress.getAllByName(h);
        } catch (Exception e) {
            return "The endpoint's host name could not be found.";
        }
        if (addresses.length == 0) return "The endpoint's host name could not be found.";
        for (InetAddress a : addresses) {
            if (WebhookRules.refused(a)) return "The endpoint's address is inside a private network: refused.";
        }
        return null;
    }

    private static int millis(long start) {
        return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - start) / 1_000_000);
    }
}
