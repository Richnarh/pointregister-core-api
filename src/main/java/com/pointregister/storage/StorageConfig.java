package com.pointregister.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

/** Picks the {@link ObjectStorage} from {@code STORAGE_PROVIDER}: local (default), r2, s3 or imagekit (as in Bluekios). */
@Configuration
public class StorageConfig {
    private static final Logger log = LoggerFactory.getLogger(StorageConfig.class);

    @Bean
    ObjectStorage objectStorage(StorageProperties props, Environment env,
                                @Value("${storage.local.dir:${user.home}/.asset-api/storage}") String localDir,
                                @Value("${storage.api-base-url:}") String apiBaseUrl) {
        if (props.isS3()) {
            log.info("File storage: {} at {} (public bucket {}, private bucket {})", props.provider(), props.endpoint(),
                    props.publicBucket(), props.privateBucket());
            return new S3Storage(props);
        }
        if (props.isImageKit()) {
            log.info("File storage: ImageKit at {} (folder /{})", props.imagekitUrlEndpoint(), props.imagekitFolder());
            return new ImageKitStorage(props);
        }
        if (!props.provider().equals("local")) {
            throw new IllegalStateException("Unknown STORAGE_PROVIDER '" + props.provider() + "' (local, r2, s3 or imagekit)");
        }
        if (Arrays.asList(env.getActiveProfiles()).contains("prod") || Arrays.asList(env.getActiveProfiles()).contains("staging")) {
            throw new IllegalStateException("Staging and production store files in ImageKit, R2 or S3: set STORAGE_PROVIDER");
        }
        byte[] key;
        if (props.signingKey().isBlank()) {
            log.warn("storage.signing-key is not set: local file links use a random key (they stop working on restart)");
            key = new byte[32];
            new SecureRandom().nextBytes(key);
        } else {
            key = sha256(props.signingKey());
        }
        Path root = Path.of(localDir);
        return new LocalDiskStorage(root.resolve("public"), root.resolve("private"), apiBaseUrl, new LocalLinks(key));
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
