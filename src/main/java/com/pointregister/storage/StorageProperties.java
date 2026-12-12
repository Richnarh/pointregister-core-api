package com.pointregister.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Storage settings. Every value comes from an environment variable with a safe
 * local default, so a fresh checkout stores files on disk exactly as before.
 */
@Component
public class StorageProperties {
    private final String provider;
    private final String endpoint;
    private final String region;
    private final String accessKey;
    private final String secretKey;
    private final String publicBucket;
    private final String privateBucket;
    private final String publicBaseUrl;
    private final long maxUploadBytes;
    private final int uploadLinkSeconds;
    private final int downloadLinkSeconds;
    private final String signingKey;
    private final String imagekitPublicKey;
    private final String imagekitPrivateKey;
    private final String imagekitUrlEndpoint;
    private final String imagekitFolder;
    private final String imagekitApiUrl;
    private final String imagekitUploadUrl;

    public StorageProperties(@Value("${storage.provider:local}") String provider,
                             @Value("${storage.s3.endpoint:}") String endpoint,
                             @Value("${storage.s3.region:auto}") String region,
                             @Value("${storage.s3.access-key:}") String accessKey,
                             @Value("${storage.s3.secret-key:}") String secretKey,
                             @Value("${storage.s3.public-bucket:}") String publicBucket,
                             @Value("${storage.s3.private-bucket:}") String privateBucket,
                             @Value("${storage.public-base-url:}") String publicBaseUrl,
                             @Value("${storage.upload.max-bytes:15728640}") long maxUploadBytes,
                             @Value("${storage.upload.link-seconds:300}") int uploadLinkSeconds,
                             @Value("${storage.download.link-seconds:300}") int downloadLinkSeconds,
                             @Value("${storage.signing-key:}") String signingKey,
                             @Value("${storage.imagekit.public-key:}") String imagekitPublicKey,
                             @Value("${storage.imagekit.private-key:}") String imagekitPrivateKey,
                             @Value("${storage.imagekit.url-endpoint:}") String imagekitUrlEndpoint,
                             @Value("${storage.imagekit.folder:pointregister}") String imagekitFolder,
                             @Value("${storage.imagekit.api-url:https://api.imagekit.io/v1}") String imagekitApiUrl,
                             @Value("${storage.imagekit.upload-url:https://upload.imagekit.io/api}") String imagekitUploadUrl) {
        this.provider = provider == null || provider.isBlank() ? "local" : provider.trim().toLowerCase(java.util.Locale.ROOT);
        this.endpoint = trim(endpoint);
        this.region = region == null || region.isBlank() ? "auto" : region.trim();
        this.accessKey = trim(accessKey);
        this.secretKey = trim(secretKey);
        this.publicBucket = trim(publicBucket);
        this.privateBucket = trim(privateBucket);
        this.publicBaseUrl = trim(publicBaseUrl).replaceAll("/+$", "");
        this.maxUploadBytes = maxUploadBytes;
        this.uploadLinkSeconds = uploadLinkSeconds;
        this.downloadLinkSeconds = downloadLinkSeconds;
        this.signingKey = trim(signingKey);
        this.imagekitPublicKey = trim(imagekitPublicKey);
        this.imagekitPrivateKey = trim(imagekitPrivateKey);
        this.imagekitUrlEndpoint = trim(imagekitUrlEndpoint).replaceAll("/+$", "");
        this.imagekitFolder = trim(imagekitFolder).replaceAll("^/+|/+$", "");
        this.imagekitApiUrl = trim(imagekitApiUrl).replaceAll("/+$", "");
        this.imagekitUploadUrl = trim(imagekitUploadUrl).replaceAll("/+$", "");
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    public String provider() { return provider; }
    public String endpoint() { return endpoint; }
    public String region() { return region; }
    public String accessKey() { return accessKey; }
    public String secretKey() { return secretKey; }
    public String publicBucket() { return publicBucket; }
    public String privateBucket() { return privateBucket; }
    public String publicBaseUrl() { return publicBaseUrl; }
    public long maxUploadBytes() { return maxUploadBytes; }
    public int uploadLinkSeconds() { return uploadLinkSeconds; }
    public int downloadLinkSeconds() { return downloadLinkSeconds; }
    public String signingKey() { return signingKey; }
    public String imagekitPublicKey() { return imagekitPublicKey; }
    public String imagekitPrivateKey() { return imagekitPrivateKey; }
    public String imagekitUrlEndpoint() { return imagekitUrlEndpoint; }
    public String imagekitFolder() { return imagekitFolder; }
    public String imagekitApiUrl() { return imagekitApiUrl; }
    public String imagekitUploadUrl() { return imagekitUploadUrl; }

    public boolean isImageKit() {
        return provider.equals("imagekit");
    }

    public boolean isS3() {
        return provider.equals("r2") || provider.equals("s3");
    }
}
