package com.pointregister.media.application;

import com.pointregister.exception.ApiError;
import com.pointregister.media.domain.Media;
import com.pointregister.storage.Uploads;
import org.springframework.http.HttpStatus;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** What each kind of file may be, and the checks on what a client sends with it. No database. */
public final class MediaRules {
    public static final long PHOTO_MAX = 15L * 1024 * 1024;
    /** Confirming reads the whole file into memory (no streaming yet), so videos stay short. */
    public static final long VIDEO_MAX = 25L * 1024 * 1024;
    public static final long DOCUMENT_MAX = 20L * 1024 * 1024;

    /** The target types media can be attached to; each is owned by a module that implements {@link MediaTargets}. */
    public static final Set<String> TARGET_TYPES = Set.of("asset", "asset_event", "movement", "work_order", "fault_request", "value_adjustment",
            "service_contract", "disposal", "inspection", "re_document", "data_wipe", "land_document", "land_patrol");

    private MediaRules() {
    }

    /** The content types a kind accepts (declared at upload, then checked against the file's first bytes). */
    public static Map<String, String> types(Media.Kind kind) {
        return switch (kind) {
            case PHOTO -> Uploads.PHOTO_TYPES;
            case VIDEO -> Uploads.VIDEO_TYPES;
            case DOCUMENT -> Uploads.DOCUMENT_TYPES;
        };
    }

    public static long maxBytes(Media.Kind kind) {
        return switch (kind) {
            case PHOTO -> PHOTO_MAX;
            case VIDEO -> VIDEO_MAX;
            case DOCUMENT -> DOCUMENT_MAX;
        };
    }

    /** A checksum the client computed, as 64 lower-case hex digits; null when none was sent. 400 when malformed. */
    public static String checksum(String sha256) {
        if (sha256 == null || sha256.isBlank()) return null;
        String value = sha256.trim().toLowerCase(Locale.ROOT);
        if (!value.matches("[0-9a-f]{64}")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The checksum must be the file's SHA-256 in hex.", "CHECKSUM_INVALID");
        }
        return value;
    }

    /**
     * The file name to show: the last path part, without control or format characters (so no bidi override can make
     * an .exe read as a .pdf), at most 200 characters keeping the end (the extension); null for blank.
     */
    public static String fileName(String name) {
        if (name == null) return null;
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[\\p{Cc}\\p{Cf}]", "").trim();
        if (base.isEmpty()) return null;
        int points = base.codePointCount(0, base.length());
        return points > 200 ? base.substring(base.offsetByCodePoints(0, points - 200)) : base;
    }

    public static void requireTargetType(String targetType) {
        if (targetType == null || !TARGET_TYPES.contains(targetType)) {
            throw new IllegalArgumentException("Unknown media target type: " + targetType);
        }
    }
}
