package com.pointregister.storage;

import com.pointregister.exception.ApiError;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Direct uploads for any module: a pre-signed ticket for one object under the organisation's key prefix, and the
 * checks that run when the client confirms it (the key is the organisation's, the object exists, its size is within
 * the limit, and its first bytes match the declared type, so a renamed executable is refused).
 * <p>
 * Keys look like {@code org/<orgId>/<area>/<uuid>.<ext>}; every check compares the prefix with the signed-in
 * organisation, so one organisation's keys can never be confirmed, linked or downloaded by another.
 */
@Service
public class Uploads {
    static final Duration UPLOAD_TTL = Duration.ofMinutes(10);
    /** How long a download link works. */
    public static final Duration DOWNLOAD_TTL = Duration.ofMinutes(5);

    /** Where uploads land before they are confirmed: the only keys an upload link can write. */
    static final String INCOMING = "incoming/";

    public static final Map<String, String> IMAGE_TYPES = Map.of("image/png", "png", "image/jpeg", "jpg");
    public static final Map<String, String> DOCUMENT_TYPES = Map.of("image/png", "png", "image/jpeg", "jpg", "application/pdf", "pdf");
    /** Photos as phones take them, including HEIC (iPhone) and WebP. */
    public static final Map<String, String> PHOTO_TYPES = Map.of("image/png", "png", "image/jpeg", "jpg", "image/webp", "webp",
            "image/heic", "heic");
    /** Short videos: MP4 and QuickTime (iPhone). */
    public static final Map<String, String> VIDEO_TYPES = Map.of("video/mp4", "mp4", "video/quicktime", "mov");
    public static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    /** Spreadsheets for imports: Excel workbooks (.xlsx) only. */
    public static final Map<String, String> SPREADSHEET_TYPES = Map.of(XLSX, "xlsx");

    private final ObjectStorage storage;

    public Uploads(ObjectStorage storage) {
        this.storage = storage;
    }

    /**
     * What the client needs to upload, then confirm {@code key}. With {@code form} null: send {@code method} to
     * {@code url} with {@code headers} and the file as the body. With {@code form} (ImageKit): POST
     * {@code multipart/form-data} to {@code url}, these fields in order, then the file as the field {@code file}.
     */
    public record Ticket(String key, String url, String method, Map<String, String> headers, Map<String, String> form,
                         Instant expiresAt) {
    }

    public Ticket ticket(UUID organisationId, String area, String contentType, long size, long maxBytes,
                         Map<String, String> allowedTypes) {
        String type = contentType == null ? "" : contentType.trim().toLowerCase(Locale.ROOT);
        String ext = allowedTypes.get(type);
        if (ext == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This file type is not accepted.", "FILE_TYPE_INVALID");
        }
        if (size <= 0 || size > maxBytes) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The file is too large (at most " + (maxBytes / (1024 * 1024)) + " MB).", "FILE_TOO_LARGE");
        }
        String key = prefix(organisationId, area) + INCOMING + JavaUtils.genId() + "." + ext;
        ObjectStorage.PresignedUpload upload = storage.presignUpload(ObjectStorage.Bucket.PRIVATE, key, type, size, UPLOAD_TTL)
                .orElseThrow(() -> new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "Uploads are not available.", "STORAGE_UNAVAILABLE"));
        return new Ticket(key, upload.url(), upload.method(), upload.headers(), upload.form(), upload.expiresAt());
    }

    /**
     * Checks an uploaded key before it is used: an upload under the organisation's {@code area}, present, at most
     * {@code maxBytes}, and its content one of {@code allowedTypes} by its signature. 400 otherwise (404 for another
     * organisation's key). The checked bytes are copied to the returned final key, new for every confirm, which no upload link can write
     * (a link stays valid for minutes and could otherwise replace the file after the check); the upload is deleted.
     */
    public String confirm(UUID organisationId, String area, String key, long maxBytes, Set<String> allowedTypes) {
        return confirmFile(organisationId, area, key, maxBytes, allowedTypes).key();
    }

    /** A confirmed upload: its final key, size, the type its content shows, and the SHA-256 of its bytes (hex). */
    public record Confirmed(String key, long size, String contentType, String sha256) {
    }

    /** {@link #confirm}, also giving what the checks found: size, type by signature and checksum. */
    public Confirmed confirmFile(UUID organisationId, String area, String key, long maxBytes, Set<String> allowedTypes) {
        if (key == null || !key.startsWith(prefix(organisationId, area) + INCOMING)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Upload not found", "NOT_FOUND");
        }
        ObjectStorage.checkKey(key);
        Optional<Long> size = storage.size(ObjectStorage.Bucket.PRIVATE, key);
        if (size.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Upload the file first.", "UPLOAD_MISSING");
        if (size.get() > maxBytes) {
            storage.delete(ObjectStorage.Bucket.PRIVATE, key);
            throw new ApiError(HttpStatus.BAD_REQUEST, "The file is too large.", "FILE_TOO_LARGE");
        }
        ObjectStorage.StoredObject object = storage.get(ObjectStorage.Bucket.PRIVATE, key)
                .orElseThrow(() -> new ApiError(HttpStatus.BAD_REQUEST, "Upload the file first.", "UPLOAD_MISSING"));
        byte[] content = object.content();
        String sniffed = sniff(content);
        if (content.length > maxBytes || sniffed == null || !allowedTypes.contains(sniffed)) {
            storage.delete(ObjectStorage.Bucket.PRIVATE, key);
            throw new ApiError(HttpStatus.BAD_REQUEST, "The file's content is not an accepted type.", "FILE_TYPE_INVALID");
        }
        // a fresh key every time: an upload link stays valid for minutes, so the same upload key can be filled and
        // confirmed again; a final key derived from it would let that overwrite a file already confirmed (and in use)
        String name = key.substring((prefix(organisationId, area) + INCOMING).length());
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.')) : "";
        String finalKey = prefix(organisationId, area) + JavaUtils.genId() + ext;
        storage.put(ObjectStorage.Bucket.PRIVATE, finalKey, content, sniffed);
        storage.delete(ObjectStorage.Bucket.PRIVATE, key);
        return new Confirmed(finalKey, content.length, sniffed, sha256Hex(content));
    }

    static String sha256Hex(byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether a key is one of the organisation's confirmed files in {@code area}. */
    public static boolean isConfirmedKey(UUID organisationId, String area, String key) {
        return key != null && key.startsWith(prefix(organisationId, area)) && !key.startsWith(prefix(organisationId, area) + INCOMING);
    }

    /**
     * The bytes of one of the organisation's confirmed files in {@code area} (an import read again at commit). 404 for
     * any other key: an upload not yet confirmed, another area's or another organisation's.
     */
    public byte[] read(UUID organisationId, String area, String key) {
        if (!isConfirmedKey(organisationId, area, key)) throw new ApiError(HttpStatus.NOT_FOUND, "File not found", "NOT_FOUND");
        ObjectStorage.checkKey(key);
        return storage.get(ObjectStorage.Bucket.PRIVATE, key)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "File not found", "NOT_FOUND"))
                .content();
    }

    /**
     * Stores a file the server made itself (a data export) at {@code org/<id>/<area>/<name>} in private storage, never
     * under {@code incoming/}; returns its key. {@code name} is a plain file name made by the server.
     */
    public String store(UUID organisationId, String area, String name, byte[] content, String contentType) {
        if (name == null || !name.matches("[A-Za-z0-9._-]{1,120}") || name.startsWith(".")) {
            throw new IllegalArgumentException("Not a plain file name: " + name);
        }
        String key = prefix(organisationId, area) + name;
        ObjectStorage.checkKey(key);
        storage.put(ObjectStorage.Bucket.PRIVATE, key, content, contentType);
        return key;
    }

    /** A short-lived link to read the object, or null when there is no key. */
    public String downloadUrl(String key) {
        if (key == null) return null;
        return storage.signedUrl(ObjectStorage.Bucket.PRIVATE, key, DOWNLOAD_TTL, null).orElse(null);
    }

    public void delete(String key) {
        if (key != null) storage.delete(ObjectStorage.Bucket.PRIVATE, key);
    }

    public static String prefix(UUID organisationId, String area) {
        return "org/" + organisationId + "/" + area + "/";
    }

    /**
     * The type a file's first bytes show: PNG, JPEG, WebP, HEIC, MP4, QuickTime, PDF or an Excel workbook; null for anything else. Each
     * area accepts only its own list, so a type known here is not accepted everywhere.
     */
    static String sniff(byte[] b) {
        if (b.length >= 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        if (b.length >= 3 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8 && (b[2] & 0xff) == 0xFF) return "image/jpeg";
        if (b.length >= 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-') return "application/pdf";
        if (b.length >= 12 && ascii(b, 0, "RIFF") && ascii(b, 8, "WEBP")) return "image/webp";
        // a ZIP holding a workbook: .xlsx (any other ZIP, .docx included, is not a spreadsheet)
        if (b.length >= 4 && b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4) return isWorkbook(b) ? XLSX : null;
        // ISO base media files (HEIC, MP4, QuickTime): a box of type "ftyp" first, then the major brand
        if (b.length >= 12 && ascii(b, 4, "ftyp")) {
            String brand = new String(b, 8, 4, java.nio.charset.StandardCharsets.US_ASCII);
            return switch (brand) {
                case "heic", "heix", "heim", "heis", "mif1", "msf1" -> "image/heic";
                case "qt  " -> "video/quicktime";
                case "isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "M4V ", "dash", "MSNV" -> "video/mp4";
                default -> null;
            };
        }
        return null;
    }

    /** Whether a ZIP has the workbook part of an Excel file. Reads entry names only, never their content. */
    static boolean isWorkbook(byte[] zip) {
        try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            for (int i = 0; i < 10_000; i++) {
                var entry = in.getNextEntry();
                if (entry == null) return false;
                if ("xl/workbook.xml".equals(entry.getName())) return true;
            }
            return false;
        } catch (java.io.IOException | IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean ascii(byte[] b, int offset, String text) {
        for (int i = 0; i < text.length(); i++) if (b[offset + i] != text.charAt(i)) return false;
        return true;
    }
}
