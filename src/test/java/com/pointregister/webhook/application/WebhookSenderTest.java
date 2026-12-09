package com.pointregister.webhook.application;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSenderTest {

    @Test
    void readsTheFirst2KbOfABodyThenStops() {
        WebhookSender.FirstBytes body = new WebhookSender.FirstBytes(2048);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger requested = new AtomicInteger();
        body.onSubscribe(new Flow.Subscription() {
            public void request(long n) { requested.incrementAndGet(); }
            public void cancel() { cancelled.set(true); }
        });
        body.onNext(List.of(ByteBuffer.wrap(new byte[1500])));
        assertThat(cancelled).isFalse();
        body.onNext(List.of(ByteBuffer.wrap(new byte[1500])));
        // an endless body is cut off at 2 KB: no more is asked for
        assertThat(cancelled).isTrue();
        assertThat(requested.get()).isEqualTo(2);
        assertThat(body.getBody().toCompletableFuture().join()).hasSize(2048);
    }

    @Test
    void aShortBodyIsKeptWhole() {
        WebhookSender.FirstBytes body = new WebhookSender.FirstBytes(2048);
        body.onSubscribe(new Flow.Subscription() {
            public void request(long n) { }
            public void cancel() { }
        });
        body.onNext(List.of(ByteBuffer.wrap("{\"ok\":true}".getBytes())));
        body.onComplete();
        assertThat(new String(body.getBody().toCompletableFuture().join())).isEqualTo("{\"ok\":true}");
    }
}
