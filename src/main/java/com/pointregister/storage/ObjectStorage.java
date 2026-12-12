package com.pointregister.storage;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Where uploaded files live. Two buckets:
 * <ul>
 *   <li>{@link Bucket#PUBLIC}: files anyone with the URL may read (none yet).</li>
 *   <li>{@link Bucket#PRIVATE}: organisation logos, verification documents and, from Phase 2, asset media. Never
 *       public; read through an expiring signed link.</li>
 * </ul>
 * Keys are relative, slash-separated and start with the organisation ({@code org/<orgId>/<area>/<file>}). Three
 * implementations, carried over from Bluekios: {@link LocalDiskStorage} (default, dev and tests), {@link S3Storage}
 * (Cloudflare R2 or any S3-compatible store) and {@link ImageKitStorage} (ImageKit.io), picked by
 * {@code STORAGE_PROVIDER}.
 */
public interface ObjectStorage {

    enum Bucket { PUBLIC, PRIVATE }

    /** A stored object as read back. */
    record StoredObject(byte[] content, String contentType, long size) {}

    /**
     * A presigned upload. Without {@code form}: the browser sends {@code method} to {@code url} with exactly these
     * headers and the file as the body. With {@code form} (ImageKit): a {@code multipart/form-data} POST of these
     * fields, in this order, then the file as the field {@code file}.
     */
    record PresignedUpload(String url, String method, Map<String, String> headers, Map<String, String> form,
                           java.time.Instant expiresAt) {
        public PresignedUpload(String url, String method, Map<String, String> headers, java.time.Instant expiresAt) {
            this(url, method, headers, null, expiresAt);
        }
    }

    /** "local", "r2", "s3" or "imagekit". */
    String provider();

    void put(Bucket bucket, String key, byte[] content, String contentType);

    Optional<StoredObject> get(Bucket bucket, String key);

    /** Size of the object, or empty when it does not exist (no download). */
    Optional<Long> size(Bucket bucket, String key);

    default boolean exists(Bucket bucket, String key) {
        return size(bucket, key).isPresent();
    }

    void delete(Bucket bucket, String key);

    /** URL anyone can open for a public object (CDN on R2; a path under the API on local disk). */
    String publicUrl(String key);

    /** An expiring link to a private object, or empty when the provider can't sign one (local disk: the API streams it). */
    Optional<String> signedUrl(Bucket bucket, String key, Duration ttl, String downloadName);

    /** True when the browser may upload straight to the store ({@link #presignUpload}). */
    boolean supportsDirectUpload();

    /**
     * A short-lived upload link for exactly {@code size} bytes of {@code contentType} (both are signed, so the store
     * refuses anything else). Empty when {@link #supportsDirectUpload()} is false.
     */
    Optional<PresignedUpload> presignUpload(Bucket bucket, String key, String contentType, long size, Duration ttl);

    /**
     * Deletes uploads never confirmed (under an organisation's {@code incoming/}) from more than {@code olderThan} ago,
     * at most {@code maxFiles}; returns how many. None by default: R2 and S3 expire them with a bucket lifecycle rule,
     * and the local disk is for development.
     */
    default int sweepUnconfirmed(java.time.Duration olderThan, int maxFiles) {
        return 0;
    }

    /** Checks a key: relative, no "..", no backslashes, no empty segments, safe characters only. */
    static String checkKey(String key) {
        if (key == null || key.isBlank() || key.length() > 512 || key.startsWith("/") || key.contains("\\")
                || !key.matches("[A-Za-z0-9_./@-]+")) {
            throw new IllegalArgumentException("Bad storage key");
        }
        for (String s : key.split("/", -1)) {
            if (s.isEmpty() || s.equals(".") || s.equals("..")) throw new IllegalArgumentException("Bad storage key");
        }
        return key;
    }
}
