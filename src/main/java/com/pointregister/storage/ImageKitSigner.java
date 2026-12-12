package com.pointregister.storage;

import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The two signatures ImageKit needs (carried over from Bluekios), kept apart from the HTTP code so they can be tested:
 * <ul>
 *   <li>signed delivery URLs: {@code ik-s = hex(HMAC-SHA1(privateKey, <url without the URL endpoint> + <ik-t>))},
 *       appended as {@code ?ik-t=<expiry>&ik-s=<signature>} (a transformation or query is part of the signed string);</li>
 *   <li>browser uploads (Upload API v2): an HS256 JWT whose header carries the public key as {@code kid} and whose
 *       payload holds every upload field (as strings) plus {@code iat}/{@code exp}. ImageKit refuses an upload whose
 *       fields differ from the payload, so the folder, file name and privacy are locked by the API.</li>
 * </ul>
 */
final class ImageKitSigner {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private final String publicKey;
    private final String privateKey;

    ImageKitSigner(String publicKey, String privateKey) {
        this.publicKey = publicKey;
        this.privateKey = privateKey;
    }

    /**
     * {@code url} with {@code ik-t}/{@code ik-s} added. {@code url} must start with {@code urlEndpoint} and may already
     * carry a query string (it is signed too).
     */
    String signUrl(String urlEndpoint, String url, long expiresEpochSeconds) {
        String endpoint = urlEndpoint.endsWith("/") ? urlEndpoint : urlEndpoint + "/";
        if (!url.startsWith(endpoint)) throw new IllegalArgumentException("URL is not under the ImageKit URL endpoint");
        String toSign = url.substring(endpoint.length()) + expiresEpochSeconds;
        String sig = HexFormat.of().formatHex(hmac("HmacSHA1", toSign));
        return url + (url.contains("?") ? "&" : "?") + "ik-t=" + expiresEpochSeconds + "&ik-s=" + sig;
    }

    /** The v2 upload token for exactly these upload fields (everything sent except {@code file} and {@code token}). */
    String uploadToken(Map<String, String> fields, long issuedAtEpochSeconds, long expiresEpochSeconds) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "HS256");
        header.put("typ", "JWT");
        header.put("kid", publicKey);
        Map<String, Object> payload = new LinkedHashMap<>(fields);
        payload.put("iat", issuedAtEpochSeconds);
        payload.put("exp", expiresEpochSeconds);
        String head = B64URL.encodeToString(JSON.writeValueAsBytes(header));
        String body = B64URL.encodeToString(JSON.writeValueAsBytes(payload));
        String signingInput = head + "." + body;
        return signingInput + "." + B64URL.encodeToString(hmac("HmacSHA256", signingInput));
    }

    /** {@code Authorization} header for the server-side APIs: Basic, private key as user name, empty password. */
    String basicAuth() {
        return "Basic " + Base64.getEncoder().encodeToString((privateKey + ":").getBytes(StandardCharsets.UTF_8));
    }

    private byte[] hmac(String algorithm, String message) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(privateKey.getBytes(StandardCharsets.UTF_8), algorithm));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
