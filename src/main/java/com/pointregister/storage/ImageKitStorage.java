package com.pointregister.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * ImageKit.io as the object store (carried over from Bluekios). Every object lives in the ImageKit media library at
 * {@code /<folder>/private/org/<orgId>/<area>/<file>} ({@code STORAGE_IMAGEKIT_FOLDER}, default {@code pointregister});
 * private files are uploaded with {@code isPrivateFile=true} and are reachable only through signed, expiring URLs.
 * <p>
 * One organisation's files never reach another's:
 * <ul>
 *   <li>every key must be {@code org/<uuid>/<area>/...} ({@link #checkOrgKey}); the organisation's id is its folder, so
 *       a key can only ever name a file in one organisation's folder;</li>
 *   <li>{@link Uploads} makes the keys from the signed-in organisation and checks the prefix again on confirm, read
 *       and link, as for every provider;</li>
 *   <li>a browser upload carries a token over every field it may send (ImageKit refuses any other field or value):
 *       its organisation's {@code incoming/} folder, file name, privacy, no overwrite, the "incoming" tag and a cap on
 *       its size. Its type is checked by the bytes when it is confirmed ({@link Uploads#confirmFile});</li>
 *   <li>an upload never confirmed is deleted by {@link #sweepUnconfirmed} (the hourly {@link UploadSweepJob}).</li>
 *   <li>the private key stays on the server (Basic auth for writes, searches and deletes); links are signed per file
 *       and expire.</li>
 * </ul>
 */
public class ImageKitStorage implements ObjectStorage {
    private static final Logger log = LoggerFactory.getLogger(ImageKitStorage.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** The only keys this store takes: one organisation's folder, then at least an area and a file. */
    private static final Pattern ORG_KEY = Pattern.compile("org/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/[^/]+/.+");
    /** Originals fetched with {@code orig-true}: ImageKit would otherwise re-compress or convert them on delivery. */
    private static final Set<String> MEDIA_EXT = Set.of("jpg", "jpeg", "png", "webp", "gif", "avif", "heic", "mp4", "mov");
    /** Signed links end on a 5-minute boundary so repeated links are the same URL and hit the CDN cache. */
    private static final long EXPIRY_STEP_SECONDS = 300;

    private final StorageProperties props;
    private final ImageKitSigner signer;
    private final HttpClient http;
    private final Clock clock;

    public ImageKitStorage(StorageProperties props) {
        // no redirects: the API calls carry the private key, which must never follow a redirect to another host
        this(props, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build(),
                Clock.systemUTC());
    }

    ImageKitStorage(StorageProperties props, HttpClient http, Clock clock) {
        if (props.imagekitPublicKey().isBlank() || props.imagekitPrivateKey().isBlank() || props.imagekitUrlEndpoint().isBlank()
                || props.imagekitFolder().isBlank()) {
            throw new IllegalStateException("STORAGE_PROVIDER=imagekit needs STORAGE_IMAGEKIT_PUBLIC_KEY, STORAGE_IMAGEKIT_PRIVATE_KEY "
                    + "and STORAGE_IMAGEKIT_URL_ENDPOINT");
        }
        if (!props.imagekitUrlEndpoint().startsWith("https://")) {
            throw new IllegalStateException("STORAGE_IMAGEKIT_URL_ENDPOINT must be an https URL (https://ik.imagekit.io/<id>)");
        }
        if (!props.imagekitFolder().matches("[A-Za-z0-9_-]+")) {
            throw new IllegalStateException("STORAGE_IMAGEKIT_FOLDER must be one plain folder name");
        }
        this.props = props;
        this.signer = new ImageKitSigner(props.imagekitPublicKey(), props.imagekitPrivateKey());
        this.http = http;
        this.clock = clock;
    }

    @Override
    public String provider() {
        return "imagekit";
    }

    // ------------------------------------------------------------------ keys, paths and URLs

    /** A storage key that is one organisation's: {@code org/<uuid>/<area>/...}, and safe ({@link ObjectStorage#checkKey}). */
    static String checkOrgKey(String key) {
        String k = ObjectStorage.checkKey(key);
        if (!ORG_KEY.matcher(k).matches()) throw new IllegalArgumentException("Not an organisation's storage key");
        return k;
    }

    /** Media-library folder of a key, e.g. {@code /pointregister/private/org/<id>/media/incoming}. */
    String folder(Bucket bucket, String key) {
        String k = checkOrgKey(key);
        return "/" + props.imagekitFolder() + "/" + (bucket == Bucket.PUBLIC ? "public" : "private") + "/" + k.substring(0, k.lastIndexOf('/'));
    }

    static String fileName(String key) {
        String k = checkOrgKey(key);
        return k.substring(k.lastIndexOf('/') + 1);
    }

    /** Full media-library path, e.g. {@code /pointregister/private/org/<id>/media/<file>.jpg}. */
    String filePath(Bucket bucket, String key) {
        return folder(bucket, key) + "/" + fileName(key);
    }

    /** Delivery URL, with an optional path transformation ({@code tr:...}) and query, signed when private. */
    String deliveryUrl(Bucket bucket, String key, String transformation, String query, Duration ttl) {
        String url = props.imagekitUrlEndpoint() + "/" + (transformation == null ? "" : "tr:" + transformation + "/")
                + filePath(bucket, key).substring(1) + (query == null || query.isEmpty() ? "" : "?" + query);
        if (bucket == Bucket.PUBLIC) return url;
        return signer.signUrl(props.imagekitUrlEndpoint(), url, expiry(ttl));
    }

    private long expiry(Duration ttl) {
        long at = clock.instant().plus(ttl).getEpochSecond();
        return ((at + EXPIRY_STEP_SECONDS - 1) / EXPIRY_STEP_SECONDS) * EXPIRY_STEP_SECONDS;
    }

    private static boolean media(String key) {
        String name = fileName(key);
        int dot = name.lastIndexOf('.');
        return dot > 0 && MEDIA_EXT.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------ ObjectStorage

    @Override
    public void put(Bucket bucket, String key, byte[] content, String contentType) {
        boolean replacing = bucket == Bucket.PUBLIC && find(bucket, key).isPresent();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("fileName", fileName(key));
        fields.put("folder", folder(bucket, key));
        fields.put("useUniqueFileName", "false");
        fields.put("overwriteFile", "true");
        fields.put("isPrivateFile", Boolean.toString(bucket == Bucket.PRIVATE));
        String boundary = "----pointregister" + UUID.randomUUID().toString().replace("-", "");
        byte[] body = multipart(boundary, fields, fileName(key), contentType, content);
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.imagekitUploadUrl() + "/v1/files/upload"))
                .timeout(Duration.ofSeconds(120))
                .header("Authorization", signer.basicAuth())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<byte[]> r = send(req, "upload");
        if (r.statusCode() / 100 != 2) {
            throw new StorageException("ImageKit refused the upload (" + r.statusCode() + "): " + brief(r.body()), null);
        }
        // an overwritten public file would stay cached on the CDN
        if (replacing) purge(publicUrl(key));
    }

    @Override
    public Optional<StoredObject> get(Bucket bucket, String key) {
        return fetch(deliveryUrl(bucket, key, media(key) ? "orig-true" : null, null, Duration.ofMinutes(2)));
    }

    /**
     * The media library's size, or (when its search has not caught up with an upload made a moment ago) the length the
     * signed delivery URL answers with.
     */
    @Override
    public Optional<Long> size(Bucket bucket, String key) {
        Optional<Long> found = find(bucket, key).map(f -> f.path("size").asLong(0));
        return found.isPresent() ? found : head(deliveryUrl(bucket, key, "orig-true", null, Duration.ofMinutes(2)));
    }

    private Optional<Long> head(String url) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<byte[]> r = send(req, "head");
        if (r.statusCode() == 404) return Optional.empty();
        if (r.statusCode() / 100 != 2) throw new StorageException("ImageKit read failed (" + r.statusCode() + ")", null);
        return r.headers().firstValueAsLong("content-length").stream().boxed().findFirst();
    }

    @Override
    public void delete(Bucket bucket, String key) {
        Optional<JsonNode> f = find(bucket, key);
        // a file stored a moment ago may not be searchable yet: look again before taking it as already gone
        for (int i = 0; f.isEmpty() && i < 3; i++) {
            pause(Duration.ofMillis(700));
            f = find(bucket, key);
        }
        if (f.isEmpty()) {
            if (head(deliveryUrl(bucket, key, "orig-true", null, Duration.ofMinutes(2))).isPresent()) {
                log.warn("ImageKit delete: the file is delivered but not found in the media library; left in place");
            }
            return;
        }
        String id = f.get().path("fileId").asString("");
        if (id.isEmpty()) throw new StorageException("ImageKit gave no file id to delete", null);
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.imagekitApiUrl() + "/files/" + URLEncoder.encode(id, StandardCharsets.UTF_8)))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", signer.basicAuth())
                .DELETE()
                .build();
        HttpResponse<byte[]> r = send(req, "delete");
        if (r.statusCode() / 100 != 2 && r.statusCode() != 404) {
            throw new StorageException("ImageKit delete failed (" + r.statusCode() + "): " + brief(r.body()), null);
        }
        if (bucket == Bucket.PUBLIC) purge(publicUrl(key));
    }

    @Override
    public String publicUrl(String key) {
        return deliveryUrl(Bucket.PUBLIC, key, null, null, null);
    }

    @Override
    public Optional<String> signedUrl(Bucket bucket, String key, Duration ttl, String downloadName) {
        String query = null;
        if (downloadName != null && !downloadName.isBlank()) {
            String name = downloadName.replaceAll("[^A-Za-z0-9 ._-]", "_");
            query = "ik-attachment=true&ik-attachment-filename=" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        }
        // the original bytes: ImageKit would otherwise convert a photo (WebP, AVIF) and strip its details
        return Optional.of(deliveryUrl(bucket, key, media(key) ? "orig-true" : null, query, ttl));
    }

    private static void pause(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException("ImageKit request interrupted", e);
        }
    }

    @Override
    public boolean supportsDirectUpload() {
        return true;
    }

    /**
     * An Upload API v2 form for one file at {@code key}: its token locks the fields it carries (folder, name, privacy,
     * no overwrite), so the browser can create only this file. Its size and type are not locked here: they are checked
     * (by the bytes) when it is confirmed.
     */
    @Override
    public Optional<PresignedUpload> presignUpload(Bucket bucket, String key, String contentType, long size, Duration ttl) {
        Instant now = clock.instant();
        long seconds = Math.max(30, Math.min(ttl.toSeconds(), 3600));   // ImageKit allows at most an hour
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("fileName", fileName(key));
        fields.put("folder", folder(bucket, key));
        fields.put("useUniqueFileName", "false");
        fields.put("overwriteFile", "false");
        fields.put("isPrivateFile", Boolean.toString(bucket == Bucket.PRIVATE));
        // only an incoming file is tagged: a confirmed file is a fresh copy the server writes, without the tag
        if (key.contains("/" + Uploads.INCOMING)) fields.put("tags", incomingTag());
        // ImageKit refuses a file larger than the ticket's declared size (Upload API checks)
        fields.put("checks", "\"file.size\" <= " + Math.max(1, size));
        String token = signer.uploadToken(fields, now.getEpochSecond(), now.getEpochSecond() + seconds);
        Map<String, String> form = new LinkedHashMap<>(fields);
        form.put("token", token);
        return Optional.of(new PresignedUpload(props.imagekitUploadUrl() + "/v2/files/upload", "POST", Map.of(),
                java.util.Collections.unmodifiableMap(form), now.plusSeconds(seconds)));
    }

    /** The tag of browser uploads not yet confirmed, one per environment's folder. */
    String incomingTag() {
        return props.imagekitFolder() + "-incoming";
    }

    /**
     * Deletes browser uploads never confirmed: files tagged {@link #incomingTag()} in this environment's folder, uploaded
     * before {@code olderThan} ago, and only those whose path is an organisation's {@code incoming/} folder. At most
     * {@code maxFiles} a run; returns how many were deleted.
     */
    @Override
    public int sweepUnconfirmed(Duration olderThan, int maxFiles) {
        String root = "/" + props.imagekitFolder() + "/private/";
        String cutoff = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
                .format(clock.instant().minus(olderThan).atOffset(java.time.ZoneOffset.UTC));
        String search = "tags IN [\"" + incomingTag() + "\"] AND path : \"" + root + "org/\" AND createdAt < \"" + cutoff + "\"";
        Pattern incoming = Pattern.compile(Pattern.quote(root) + "org/[0-9a-f-]{36}/[^/]+/" + Pattern.quote(Uploads.INCOMING) + "[^/]+");
        int deleted = 0;
        while (deleted < maxFiles) {
            String q = "type=file&limit=100&searchQuery=" + URLEncoder.encode(search, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(URI.create(props.imagekitApiUrl() + "/files?" + q))
                    .timeout(Duration.ofSeconds(30)).header("Authorization", signer.basicAuth()).GET().build();
            HttpResponse<byte[]> r = send(req, "sweep search");
            if (r.statusCode() / 100 != 2) throw new StorageException("ImageKit search failed (" + r.statusCode() + "): " + brief(r.body()), null);
            java.util.List<String> ids = new java.util.ArrayList<>();
            JsonNode list = JSON.readTree(r.body());
            if (list != null && list.isArray()) {
                for (JsonNode f : list) {
                    String id = f.path("fileId").asString("");
                    // the search found it; the path check makes sure nothing but an incoming upload is ever removed
                    if (!id.isEmpty() && incoming.matcher(f.path("filePath").asString("")).matches()) ids.add(id);
                }
            }
            if (ids.isEmpty()) break;
            byte[] body = JSON.writeValueAsBytes(Map.of("fileIds", ids));
            HttpRequest del = HttpRequest.newBuilder(URI.create(props.imagekitApiUrl() + "/files/batch/deleteByFileIds"))
                    .timeout(Duration.ofSeconds(30)).header("Authorization", signer.basicAuth())
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            HttpResponse<byte[]> d = send(del, "sweep delete");
            if (d.statusCode() / 100 != 2) throw new StorageException("ImageKit batch delete failed (" + d.statusCode() + "): " + brief(d.body()), null);
            deleted += ids.size();
            if (ids.size() < 100 && list.size() < 100) break;
        }
        return deleted;
    }

    // ------------------------------------------------------------------ ImageKit APIs

    /** The media-library entry for a key (fileId, size, ...), or empty. Only an exact path match counts. */
    Optional<JsonNode> find(Bucket bucket, String key) {
        String folder = folder(bucket, key) + "/";
        String name = fileName(key);
        String path = filePath(bucket, key);
        String q = "type=file&limit=10&path=" + URLEncoder.encode(folder, StandardCharsets.UTF_8)
                + "&searchQuery=" + URLEncoder.encode("name = \"" + name + "\"", StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.imagekitApiUrl() + "/files?" + q))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", signer.basicAuth())
                .GET()
                .build();
        HttpResponse<byte[]> r = send(req, "find");
        if (r.statusCode() == 404) return Optional.empty();
        if (r.statusCode() / 100 != 2) throw new StorageException("ImageKit search failed (" + r.statusCode() + "): " + brief(r.body()), null);
        try {
            JsonNode list = JSON.readTree(r.body());
            if (list != null && list.isArray()) {
                for (JsonNode f : list) {
                    if (path.equals(f.path("filePath").asString(null))) return Optional.of(f);
                }
            }
            return Optional.empty();
        } catch (JacksonException e) {
            throw new StorageException("ImageKit search answer could not be read", e);
        }
    }

    /** Clears the CDN copies of a public URL and every transformation of it. Never throws (logged). */
    void purge(String url) {
        try {
            byte[] body = JSON.writeValueAsBytes(Map.of("url", url + "*"));
            HttpRequest req = HttpRequest.newBuilder(URI.create(props.imagekitApiUrl() + "/files/purge"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", signer.basicAuth())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            HttpResponse<byte[]> r = send(req, "purge");
            if (r.statusCode() / 100 != 2) log.warn("ImageKit cache purge refused ({}): {}", r.statusCode(), brief(r.body()));
        } catch (RuntimeException e) {
            log.warn("ImageKit cache purge failed: {}", e.getMessage());
        }
    }

    private Optional<StoredObject> fetch(String url) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).GET().build();
        HttpResponse<byte[]> r = send(req, "read");
        if (r.statusCode() == 404) return Optional.empty();
        if (r.statusCode() / 100 != 2) throw new StorageException("ImageKit read failed (" + r.statusCode() + ")", null);
        // a large transformation still being prepared: the original was asked for, so this is not expected
        if (r.headers().firstValue("is-intermediate-response").map("true"::equalsIgnoreCase).orElse(false)) {
            throw new StorageException("ImageKit answered with an intermediate response", null);
        }
        String type = r.headers().firstValue("content-type").orElse("application/octet-stream");
        return Optional.of(new StoredObject(r.body(), type, r.body().length));
    }

    private HttpResponse<byte[]> send(HttpRequest req, String what) {
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new StorageException("ImageKit request failed: " + what, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException("ImageKit request interrupted", e);
        }
    }

    static byte[] multipart(String boundary, Map<String, String> fields, String fileName, String contentType, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 1024);
        for (Map.Entry<String, String> f : fields.entrySet()) {
            write(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n" + f.getValue() + "\r\n");
        }
        write(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\nContent-Type: "
                + (contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType) + "\r\n\r\n");
        out.writeBytes(content);
        write(out, "\r\n--" + boundary + "--\r\n");
        return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, String s) {
        out.writeBytes(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String brief(byte[] body) {
        if (body == null) return "";
        String s = new String(body, StandardCharsets.UTF_8);
        return s.length() > 300 ? s.substring(0, 300) : s;
    }
}
