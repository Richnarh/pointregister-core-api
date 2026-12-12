package com.pointregister.storage;

import com.pointregister.storage.ObjectStorage.Bucket;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ImageKit paths, signing and upload tokens (no network), and that every file stays in its organisation's folder. */
class ImageKitStorageTest {
    private static final String ENDPOINT = "https://ik.imagekit.io/demo";
    private static final Instant NOW = Instant.parse("2026-12-07T10:01:00Z");
    private static final UUID ORG_A = UUID.fromString("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b");
    private static final UUID ORG_B = UUID.fromString("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5c");

    private static StorageProperties props(String publicKey, String privateKey, String endpoint, String folder) {
        return new StorageProperties("imagekit", "", "auto", "", "", "", "", "", 15L << 20, 300, 300, "",
                publicKey, privateKey, endpoint, folder, "https://api.imagekit.io/v1", "https://upload.imagekit.io/api");
    }

    private static ImageKitStorage store() {
        return new ImageKitStorage(props("public_abc", "private_xyz", ENDPOINT + "/", "pointregister"), HttpClient.newHttpClient(),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static String hmacHex(String key, String msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        return HexFormat.of().formatHex(mac.doFinal(msg.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void each_organisations_files_live_in_its_own_folder() {
        ImageKitStorage s = store();
        String a = Uploads.prefix(ORG_A, "media") + "f1.jpg";
        String b = Uploads.prefix(ORG_B, "media") + "f1.jpg";
        assertThat(s.filePath(Bucket.PRIVATE, a)).isEqualTo("/pointregister/private/org/" + ORG_A + "/media/f1.jpg");
        assertThat(s.filePath(Bucket.PRIVATE, b)).isEqualTo("/pointregister/private/org/" + ORG_B + "/media/f1.jpg");
        assertThat(s.folder(Bucket.PRIVATE, Uploads.prefix(ORG_A, "media") + "incoming/u1.jpg"))
                .isEqualTo("/pointregister/private/org/" + ORG_A + "/media/incoming");
    }

    @Test
    void a_key_outside_an_organisations_folder_is_refused() {
        ImageKitStorage s = store();
        for (String bad : new String[] {"f1.jpg", "media/f1.jpg", "org/f1.jpg", "org/" + ORG_A + "/f1.jpg", "org/not-a-uuid/media/f1.jpg",
                "org/" + ORG_A.toString().toUpperCase() + "/media/f1.jpg", "org/" + ORG_A + "/../" + ORG_B + "/media/f1.jpg",
                "x/org/" + ORG_A + "/media/f1.jpg", "/org/" + ORG_A + "/media/f1.jpg"}) {
            assertThatThrownBy(() -> s.filePath(Bucket.PRIVATE, bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> s.presignUpload(Bucket.PRIVATE, bad, "image/jpeg", 10, Duration.ofMinutes(5))).as(bad)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> s.signedUrl(Bucket.PRIVATE, bad, Duration.ofMinutes(5), null)).as(bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void private_links_are_signed_over_the_path_and_expiry() throws Exception {
        ImageKitStorage s = store();
        String key = Uploads.prefix(ORG_A, "media") + "f1.pdf";
        String url = s.signedUrl(Bucket.PRIVATE, key, Duration.ofMinutes(5), null).orElseThrow();
        // the expiry rounds up to the next 5 minutes, so repeated links are the same (cacheable) URL
        long exp = Instant.parse("2026-12-07T10:10:00Z").getEpochSecond();
        String path = "pointregister/private/org/" + ORG_A + "/media/f1.pdf";
        assertThat(url).isEqualTo(ENDPOINT + "/" + path + "?ik-t=" + exp + "&ik-s=" + hmacHex("private_xyz", path + exp));
        // a link is for one file: another organisation's same-named file has another signature
        String other = s.signedUrl(Bucket.PRIVATE, Uploads.prefix(ORG_B, "media") + "f1.pdf", Duration.ofMinutes(5), null).orElseThrow();
        assertThat(other.substring(other.indexOf("ik-s="))).isNotEqualTo(url.substring(url.indexOf("ik-s=")));
    }

    @Test
    void download_names_are_signed_with_the_link() throws Exception {
        String key = Uploads.prefix(ORG_A, "exports") + "q1.pdf";
        String url = store().signedUrl(Bucket.PRIVATE, key, Duration.ofMinutes(5), "Quote Q-1.pdf").orElseThrow();
        long exp = Instant.parse("2026-12-07T10:10:00Z").getEpochSecond();
        String rel = "pointregister/private/org/" + ORG_A + "/exports/q1.pdf?ik-attachment=true&ik-attachment-filename=Quote%20Q-1.pdf";
        assertThat(url).isEqualTo(ENDPOINT + "/" + rel + "&ik-t=" + exp + "&ik-s=" + hmacHex("private_xyz", rel + exp));
    }

    @Test
    void a_browser_upload_token_locks_the_organisations_folder_name_and_privacy() throws Exception {
        String key = Uploads.prefix(ORG_A, "media") + "incoming/u1.jpg";
        ObjectStorage.PresignedUpload up = store().presignUpload(Bucket.PRIVATE, key, "image/jpeg", 1234, Duration.ofMinutes(5)).orElseThrow();
        assertThat(up.url()).isEqualTo("https://upload.imagekit.io/api/v2/files/upload");
        assertThat(up.method()).isEqualTo("POST");
        Map<String, String> f = up.form();
        assertThat(f).containsEntry("fileName", "u1.jpg").containsEntry("folder", "/pointregister/private/org/" + ORG_A + "/media/incoming")
                .containsEntry("isPrivateFile", "true").containsEntry("useUniqueFileName", "false").containsEntry("overwriteFile", "false");
        // tagged for the sweep of abandoned uploads, and capped at the declared size
        assertThat(f).containsEntry("tags", "pointregister-incoming").containsEntry("checks", "\"file.size\" <= 1234");
        assertThat(f.keySet()).last().isEqualTo("token");

        String[] jwt = f.get("token").split("\\.");
        assertThat(jwt).hasSize(3);
        JsonMapper json = JsonMapper.builder().build();
        JsonNode header = json.readTree(Base64.getUrlDecoder().decode(jwt[0]));
        JsonNode payload = json.readTree(Base64.getUrlDecoder().decode(jwt[1]));
        assertThat(header.get("alg").asString()).isEqualTo("HS256");
        assertThat(header.get("kid").asString()).isEqualTo("public_abc");
        for (String k : new String[] {"fileName", "folder", "isPrivateFile", "useUniqueFileName", "overwriteFile", "tags", "checks"}) {
            assertThat(payload.get(k).asString()).as(k).isEqualTo(f.get(k));
        }
        assertThat(payload.get("iat").asLong()).isEqualTo(NOW.getEpochSecond());
        assertThat(payload.get("exp").asLong()).isEqualTo(NOW.getEpochSecond() + 300);
        assertThat(payload.has("token")).isFalse();

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("private_xyz".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        assertThat(jwt[2]).isEqualTo(Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void the_ticket_carries_the_form() {
        Uploads uploads = new Uploads(store());
        Uploads.Ticket t = uploads.ticket(ORG_A, "media", "image/jpeg", 1234, 15L << 20, Uploads.PHOTO_TYPES);
        assertThat(t.key()).startsWith(Uploads.prefix(ORG_A, "media") + "incoming/");
        assertThat(t.form()).containsEntry("folder", "/pointregister/private/org/" + ORG_A + "/media/incoming")
                .containsKey("token");
        assertThat(t.headers()).isEmpty();
    }

    @Test
    void only_an_incoming_upload_is_tagged_for_the_sweep() {
        String finalKey = Uploads.prefix(ORG_A, "media") + "f1.jpg";
        Map<String, String> f = store().presignUpload(Bucket.PRIVATE, finalKey, "image/jpeg", 10, Duration.ofMinutes(5)).orElseThrow().form();
        assertThat(f).doesNotContainKey("tags").containsKey("checks");
    }

    @Test
    void server_uploads_are_multipart_with_the_file_last() {
        byte[] body = ImageKitStorage.multipart("B", Map.of("fileName", "a.jpg"), "a.jpg", "image/jpeg", new byte[] {1, 2});
        String s = new String(body, StandardCharsets.ISO_8859_1);
        assertThat(s).startsWith("--B\r\nContent-Disposition: form-data; name=\"fileName\"\r\n\r\na.jpg\r\n")
                .contains("name=\"file\"; filename=\"a.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n\u0001\u0002\r\n--B--\r\n");
    }

    @Test
    void it_refuses_to_start_without_its_settings() {
        assertThatThrownBy(() -> new ImageKitStorage(props("", "", "", "pointregister"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ImageKitStorage(props("p", "k", "http://ik.imagekit.io/demo", "pointregister")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ImageKitStorage(props("p", "k", ENDPOINT, "a/b"))).isInstanceOf(IllegalStateException.class);
    }
}
