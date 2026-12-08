package com.pointregister.apikey.application;

import com.pointregister.exception.ApiError;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The key itself: {@code pr_live_<prefix>_<secret>}, an 8-character prefix (stored and shown) and a 32-character
 * secret (about 190 bits), both base62. Only the SHA-256 of the whole key is stored, so a lost key cannot be shown
 * again. Also the IP allow-list's CIDR ranges.
 */
public final class ApiKeySecrets {
    private ApiKeySecrets() {
    }

    public static final String START = "pr_live_";
    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final Pattern KEY = Pattern.compile("^pr_live_([A-Za-z0-9]{8})_([A-Za-z0-9]{32})$");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A new key and its prefix. */
    public record Generated(String key, String prefix) {
    }

    public static Generated generate() {
        String prefix = random(8);
        return new Generated(START + prefix + "_" + random(32), prefix);
    }

    /** A new secret for an existing prefix (a rotation keeps the prefix, so lists and logs still name the key). */
    public static String rotate(String prefix) {
        return START + prefix + "_" + random(32);
    }

    private static String random(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    /** True when the bearer token looks like a key (it is then never tried as an access token). */
    public static boolean isKey(String token) {
        return token != null && token.startsWith(START);
    }

    /** The prefix of a well-formed key, else null. */
    public static String prefixOf(String key) {
        Matcher m = KEY.matcher(key == null ? "" : key);
        return m.matches() ? m.group(1) : null;
    }

    public static String hash(String key) {
        return JavaUtils.sha256(key);
    }

    /** Constant-time comparison of the key's hash with a stored hash. */
    public static boolean matches(String key, String storedHash) {
        if (storedHash == null) return false;
        return MessageDigest.isEqual(hash(key).getBytes(StandardCharsets.US_ASCII), storedHash.getBytes(StandardCharsets.US_ASCII));
    }

    // ---- the IP allow-list

    /** An address range: the network's bytes and the prefix length. */
    record Cidr(byte[] network, int bits) {
        boolean contains(InetAddress address) {
            byte[] a = address.getAddress();
            if (a.length != network.length) return false;
            int full = bits / 8;
            for (int i = 0; i < full; i++) if (a[i] != network[i]) return false;
            int rest = bits % 8;
            if (rest == 0) return true;
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (a[full] & mask) == (network[full] & mask);
        }
    }

    /** Literal IPv4 or IPv6 only: never a host name (no DNS lookup). */
    private static final Pattern LITERAL = Pattern.compile("^[0-9a-fA-F:.]+$");
    private static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}$");

    static Cidr parseCidr(String raw) {
        String s = raw.strip();
        int slash = s.indexOf('/');
        String host = slash < 0 ? s : s.substring(0, slash);
        if (!LITERAL.matcher(host).matches() || host.isEmpty()) throw badIp(raw);
        // IPv4 in full dotted form only (InetAddress also takes the legacy 10.0.0 and 10.1 forms)
        if (!host.contains(":") && !IPV4.matcher(host).matches()) throw badIp(raw);
        byte[] bytes;
        try {
            bytes = InetAddress.getByName(host).getAddress();
        } catch (UnknownHostException e) {
            throw badIp(raw);
        }
        if (host.contains(":") != (bytes.length == 16)) throw badIp(raw);
        int max = bytes.length * 8;
        int bits;
        try {
            bits = slash < 0 ? max : Integer.parseInt(s.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw badIp(raw);
        }
        if (bits < 0 || bits > max) throw badIp(raw);
        // the network itself: host bits cleared, so 10.1.2.3/8 is stored as 10.0.0.0/8
        BigInteger value = new BigInteger(1, bytes);
        BigInteger mask = bits == 0 ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(max).subtract(BigInteger.ONE)
                .shiftRight(max - bits).shiftLeft(max - bits);
        byte[] raw2 = value.and(mask).toByteArray();
        byte[] network = new byte[bytes.length];
        int copy = Math.min(raw2.length, network.length);
        System.arraycopy(raw2, raw2.length - copy, network, network.length - copy, copy);
        return new Cidr(network, bits);
    }

    private static ApiError badIp(String raw) {
        return new ApiError(HttpStatus.BAD_REQUEST, "Not an IP address or range: " + raw.strip() + ". Use forms like 203.0.113.7 or 203.0.113.0/24.",
                "IP_RANGE_INVALID", Map.of("field", "allowedIps", "value", raw.strip()));
    }

    /** The allow-list as stored: each range in its canonical form, no repeats, at most 50 (400 {@code IP_RANGE_INVALID}). */
    public static List<String> normaliseIps(List<String> requested) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String raw : requested == null ? List.<String>of() : requested) {
            if (raw == null || raw.isBlank()) continue;
            Cidr c = parseCidr(raw);
            try {
                out.add(InetAddress.getByAddress(c.network()).getHostAddress() + "/" + c.bits());
            } catch (UnknownHostException e) {
                throw badIp(raw);
            }
        }
        if (out.size() > 50) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A key takes at most 50 address ranges.", "IP_RANGE_INVALID",
                    Map.of("field", "allowedIps", "max", 50));
        }
        return new ArrayList<>(out);
    }

    /** True when the list is empty or one of its ranges holds {@code ip}. A malformed address is never allowed. */
    public static boolean ipAllowed(List<String> ranges, String ip) {
        if (ranges == null || ranges.isEmpty()) return true;
        if (ip == null || !LITERAL.matcher(ip).matches()) return false;
        InetAddress address;
        try {
            address = InetAddress.getByName(ip);
        } catch (UnknownHostException e) {
            return false;
        }
        for (String r : ranges) {
            try {
                if (parseCidr(r).contains(address)) return true;
            } catch (ApiError ignored) {
                // a stored range is always valid; skip anything else
            }
        }
        return false;
    }
}
