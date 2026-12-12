package com.pointregister.webhook.application;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookWorkerTest {

    private static WebhookWorker.Due due(UUID endpoint, int cap) {
        return new WebhookWorker.Due(UUID.randomUUID(), endpoint, UUID.randomUUID(), "asset.created", "{}", 0, 0,
                "https://hooks.example.com/" + endpoint, "whsec_x", null, cap);
    }

    @Test
    void neverOpensMoreThanTheEndpointsCapAtOnce() throws Exception {
        InetAddress publicIp = InetAddress.getByName("93.184.216.34");
        ConcurrentHashMap<String, AtomicInteger> open = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, Integer> most = new ConcurrentHashMap<>();
        WebhookSender sender = new WebhookSender(false, host -> new InetAddress[]{publicIp}, (uri, addresses, headers, body, started) -> {
            String key = uri.getPath();
            int now = open.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
            most.merge(key, now, Math::max);
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            open.get(key).decrementAndGet();
            return new WebhookSender.Result(200, null, 30, null);
        });
        WebhookWorker worker = new WebhookWorker(null, sender, null, null, null, null, null, new SimpleMeterRegistry());
        UUID busy = UUID.randomUUID();
        UUID single = UUID.randomUUID();
        List<WebhookWorker.Due> batch = new ArrayList<>();
        for (int i = 0; i < 20; i++) batch.add(due(busy, 4));
        for (int i = 0; i < 5; i++) batch.add(due(single, 1));

        List<WebhookSender.Result> results = worker.send(batch);

        assertThat(results).hasSize(25).allMatch(WebhookSender.Result::ok);
        assertThat(most.get("/" + busy)).isLessThanOrEqualTo(4).isGreaterThan(1);
        assertThat(most.get("/" + single)).isEqualTo(1);
    }

    @Test
    void theCapIsKeptTo1To10() {
        assertThat(WebhookWorker.cap(0)).isEqualTo(1);
        assertThat(WebhookWorker.cap(4)).isEqualTo(4);
        assertThat(WebhookWorker.cap(50)).isEqualTo(10);
    }
}
