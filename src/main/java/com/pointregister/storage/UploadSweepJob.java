package com.pointregister.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Hourly: deletes uploads that were never confirmed (a ticket used but the form abandoned, or a public fault photo
 * never sent with a report). An upload link lasts 10 minutes, so anything still under {@code incoming/} after an hour
 * is abandoned. Only the store decides what that is ({@link ObjectStorage#sweepUnconfirmed}); no database, no
 * organisation is read, and running it on several servers at once is harmless.
 */
@Component
class UploadSweepJob {
    private static final Logger log = LoggerFactory.getLogger(UploadSweepJob.class);
    static final Duration ABANDONED_AFTER = Duration.ofHours(1);
    static final int MAX_PER_RUN = 5_000;

    private final ObjectStorage storage;

    UploadSweepJob(ObjectStorage storage) {
        this.storage = storage;
    }

    @Scheduled(cron = "0 40 * * * *", zone = "Africa/Accra")
    void run() {
        try {
            int n = storage.sweepUnconfirmed(ABANDONED_AFTER, MAX_PER_RUN);
            if (n > 0) log.info("Deleted {} upload(s) never confirmed", n);
        } catch (RuntimeException e) {
            log.warn("Sweeping unconfirmed uploads failed: {}", e.getMessage());
        }
    }
}
