package com.pointregister.webhook.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Outgoing webhooks without a database: events, URLs and addresses, the signature, the retry schedule. */
public final class WebhookRules {
    private WebhookRules() {
    }

    public static final String ASSET_CREATED = "asset.created";
    public static final String ASSET_MOVED = "asset.moved";
    public static final String ASSET_TRANSFERRED = "asset.transferred";
    public static final String ASSET_DISPOSED = "asset.disposed";
    public static final String WORK_ORDER_CLOSED = "work_order.closed";
    public static final String ASSET_UPDATED = "asset.updated";
    public static final String MOVEMENT_APPROVED = "movement.approved";
    public static final String MOVEMENT_DISPATCHED = "movement.dispatched";
    public static final String MOVEMENT_RECEIVED = "movement.received";
    public static final String STOCKTAKE_COMPLETED = "stocktake.completed";
    public static final String WORK_ORDER_CREATED = "work_order.created";
    public static final String DEPRECIATION_POSTED = "depreciation.posted";
    public static final String JOURNAL_EXPORTED = "journal.exported";
    public static final String TRANSFER_INCOMING = "transfer.incoming";
    public static final String IMPORT_COMPLETED = "import.completed";
    public static final String TEST = "webhook.test";

    /** The events an endpoint may subscribe to, with what each means (webhook.test is sent by the test, to any endpoint). */
    public static final Map<String, String> EVENTS;

    static {
        Map<String, String> e = new LinkedHashMap<>();
        e.put(ASSET_CREATED, "An asset is registered: one at a time, from an import or from a request.");
        e.put(ASSET_MOVED, "An asset's branch or location changes: a movement received, a move, a stock-take correction.");
        e.put(ASSET_TRANSFERRED, "An asset's holder changes (custody handed out or returned), or it leaves for another organisation.");
        e.put(ASSET_DISPOSED, "A disposal or exit completes: the asset leaves the register.");
        e.put(ASSET_UPDATED, "An asset's status, condition, cost, category, name or a custom field changes (a move or a new holder is asset.moved or asset.transferred).");
        e.put(MOVEMENT_APPROVED, "A movement is approved and may be dispatched.");
        e.put(MOVEMENT_DISPATCHED, "A movement's assets are scanned out.");
        e.put(MOVEMENT_RECEIVED, "A movement's assets are received at the other end, all or some of them.");
        e.put(STOCKTAKE_COMPLETED, "A stock-take is closed, its differences settled.");
        e.put(WORK_ORDER_CREATED, "A work order is opened.");
        e.put(WORK_ORDER_CLOSED, "A work order is closed, its costs locked.");
        e.put(DEPRECIATION_POSTED, "A month's depreciation run is posted to the books.");
        e.put(JOURNAL_EXPORTED, "A journal export file is produced for the accounting system.");
        e.put(TRANSFER_INCOMING, "Another organisation sends assets to this one.");
        e.put(IMPORT_COMPLETED, "An Excel import is done: how many assets it created or changed.");
        EVENTS = Map.copyOf(e);
    }

    /** In the order they are listed. */
    public static final List<String> EVENT_ORDER = List.of(ASSET_CREATED, ASSET_UPDATED, ASSET_MOVED, ASSET_TRANSFERRED, ASSET_DISPOSED,
            MOVEMENT_APPROVED, MOVEMENT_DISPATCHED, MOVEMENT_RECEIVED, STOCKTAKE_COMPLETED, WORK_ORDER_CREATED, WORK_ORDER_CLOSED,
            DEPRECIATION_POSTED, JOURNAL_EXPORTED, TRANSFER_INCOMING, IMPORT_COMPLETED);

    /** The asset fields whose change is asset.updated: status, condition, cost, category, name, and custom fields ("attributes.*"). */
    private static final Set<String> UPDATED_FIELDS = Set.of("status", "currentCondition", "acquisitionCost", "categoryId", "name");

    /** The ledger's event types that register an asset, and those that take it out of the organisation. */
    private static final Set<String> CREATES = Set.of("REGISTERED", "TRANSFERRED_IN");
    private static final Set<String> DISPOSALS = Set.of("DISPOSED");
    private static final Set<String> LEAVES = Set.of("TRANSFERRED_OUT");

    /**
     * The webhook events an asset ledger event raises: {@code changes} is the event's {@code {"field": [old, new]}}. A
     * registration is created only; a disposal disposed only; a move of branch or location is moved; a new holder, or
     * leaving for another organisation, is transferred; a change of status, condition, cost, category, name or a custom
     * field is updated. One ledger event can raise several (updated first).
     */
    public static List<String> eventsOf(String ledgerType, Set<String> changedFields) {
        if (ledgerType == null) return List.of();
        if (CREATES.contains(ledgerType)) return List.of(ASSET_CREATED);
        if (DISPOSALS.contains(ledgerType)) return List.of(ASSET_DISPOSED);
        if (LEAVES.contains(ledgerType)) return List.of(ASSET_TRANSFERRED);
        Set<String> c = changedFields == null ? Set.of() : changedFields;
        List<String> out = new ArrayList<>();
        if (c.contains("branchId") || c.contains("locationId")) out.add(ASSET_MOVED);
        if (c.contains("custodianMembershipId")) out.add(ASSET_TRANSFERRED);
        if (c.stream().anyMatch(f -> UPDATED_FIELDS.contains(f) || f.startsWith("attributes."))) out.addFirst(ASSET_UPDATED);
        return out;
    }

    /** 400 {@code EVENTS_INVALID} unless 1 or more known events, each once; returned in the listed order. */
    public static List<String> events(Collection<String> in) {
        if (in == null || in.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one event.", "EVENTS_INVALID");
        Set<String> out = new LinkedHashSet<>();
        for (String s : in) {
            String e = s == null ? "" : s.strip().toLowerCase(Locale.ROOT);
            if (!EVENTS.containsKey(e)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown event " + s + ".", "EVENTS_INVALID");
            }
            out.add(e);
        }
        return EVENT_ORDER.stream().filter(out::contains).toList();
    }

    // ---- the URL and the address it reaches

    /**
     * The endpoint URL, checked: https with a host, no user or password in it, at most 2000 characters. With
     * {@code localDev} (the local profile only) http to localhost is allowed too. 400 {@code URL_INVALID}.
     */
    public static URI url(String raw, boolean localDev) {
        if (raw == null || raw.isBlank() || raw.strip().length() > 2000) throw urlInvalid("Give the endpoint's https address.");
        URI u;
        try {
            u = new URI(raw.strip()).normalize();
        } catch (Exception e) {
            throw urlInvalid("That is not a web address.");
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        String host = u.getHost();
        if (host == null || host.isBlank()) throw urlInvalid("That is not a web address.");
        if (u.getRawUserInfo() != null) throw urlInvalid("Leave the user name and password out of the address.");
        if (u.getRawFragment() != null) throw urlInvalid("Leave the #fragment out of the address.");
        boolean local = isLocalhost(host);
        if (!"https".equals(scheme) && !(localDev && local && "http".equals(scheme))) {
            throw urlInvalid("The address must start with https://.");
        }
        if (local && !localDev) throw urlInvalid("The address must be reachable on the internet.");
        if (!(local && localDev) && literalAddress(host) != null && refused(literalAddress(host))) throw urlInvalid("The address must be reachable on the internet.");
        return u;
    }

    static boolean isLocalhost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.endsWith(".localhost") || h.equals("127.0.0.1") || h.equals("[::1]") || h.equals("::1");
    }

    /** The host as an address when it is written as one (1.2.3.4, [::1]); null for a name. */
    static InetAddress literalAddress(String host) {
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (!h.matches("^[0-9.]+$") && !h.contains(":")) return null;
        try {
            return InetAddress.getByName(h);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Whether an address is inside a network rather than on the internet: unspecified, loopback, private (10/8,
     * 172.16/12, 192.168/16, fc00::/7), link-local (169.254/16 and the cloud metadata address, fe80::/10), shared
     * (100.64/10), multicast, and the reserved 0/8 and 240/4; IPv4 inside IPv6 is judged as IPv4.
     */
    public static boolean refused(InetAddress a) {
        if (a == null) return true;
        if (a instanceof Inet6Address v6) {
            byte[] b = v6.getAddress();
            // ::ffff:a.b.c.d and the NAT64 well-known prefix 64:ff9b::/96: the IPv4 address inside
            boolean mapped = true;
            for (int i = 0; i < 10; i++) mapped &= b[i] == 0;
            mapped &= (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
            boolean nat64 = (b[0] & 0xff) == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b;
            for (int i = 4; i < 12 && nat64; i++) nat64 = b[i] == 0;
            if (mapped || nat64) {
                try {
                    return refused(InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (Exception e) {
                    return true;
                }
            }
            if ((b[0] & 0xfe) == 0xfc) return true; // unique local fc00::/7
        }
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) {
            return true;
        }
        if (a instanceof Inet4Address) {
            byte[] b = a.getAddress();
            int first = b[0] & 0xff, second = b[1] & 0xff;
            if (first == 0 || first >= 240) return true;
            if (first == 100 && second >= 64 && second <= 127) return true; // shared address space
            if (first == 192 && second == 0 && (b[2] & 0xff) == 0) return true; // IETF protocol assignments
            if (first == 198 && (second == 18 || second == 19)) return true; // benchmarking
        }
        return false;
    }

    private static ApiError urlInvalid(String message) {
        return new ApiError(HttpStatus.BAD_REQUEST, message, "URL_INVALID");
    }

    // ---- the secret and the signature

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    /** A new signing secret: {@code whsec_} and 32 base62 characters (about 190 bits). */
    public static String newSecret() {
        StringBuilder s = new StringBuilder("whsec_");
        for (int i = 0; i < 32; i++) s.append(BASE62.charAt(RANDOM.nextInt(BASE62.length())));
        return s.toString();
    }

    /** The hex HMAC-SHA256 of {@code "<t>.<body>"} with the secret. */
    public static String sign(String secret, long t, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    /**
     * The {@code PointRegister-Signature} header: {@code t=<unix seconds>,v1=<hex>}, and a second {@code v1} with the
     * previous secret while it still signs (the 24 hours after a rotation).
     */
    public static String signatureHeader(String secret, String previousSecret, long t, String body) {
        String header = "t=" + t + ",v1=" + sign(secret, t, body);
        if (previousSecret != null) header += ",v1=" + sign(previousSecret, t, body);
        return header;
    }

    // ---- retries

    /** The waits after the 1st to 7th failed try; after the 8th the delivery is FAILED. */
    public static final List<Duration> RETRIES = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30),
            Duration.ofHours(2), Duration.ofHours(6), Duration.ofHours(12), Duration.ofHours(24));

    /** When to try again after the {@code attempts}-th failed try (1-based), or null when there are no tries left. */
    public static OffsetDateTime nextAttempt(int attempts, OffsetDateTime now) {
        if (attempts < 1 || attempts > RETRIES.size()) return null;
        return now.plus(RETRIES.get(attempts - 1));
    }

    /** How long an endpoint may fail without a single success before it is turned off. */
    public static final Duration DISABLE_AFTER = Duration.ofDays(3);

    /** Whether an endpoint failing since {@code failingSince} has failed long enough to be turned off. */
    public static boolean failedTooLong(OffsetDateTime failingSince, OffsetDateTime now) {
        return failingSince != null && !failingSince.plus(DISABLE_AFTER).isAfter(now);
    }

    /** Any 2xx answer is a success. */
    public static boolean success(int status) {
        return status >= 200 && status < 300;
    }

    // ---- what the receiver says

    /** 410 Gone: the receiver says the endpoint is gone for good; it is turned off at once. */
    public static final int GONE = 410;

    /** Answers that say the request itself is refused; 24 hours of only these turn the endpoint off. */
    public static final Set<Integer> CLIENT_ERRORS = Set.of(400, 401, 403, 404, 405, 413, 422);

    /** How long an endpoint may answer only {@link #CLIENT_ERRORS} before it is turned off. */
    public static final Duration CLIENT_ERRORS_DISABLE_AFTER = Duration.ofHours(24);

    /** A delivery waits as the receiver asks (429 or 503 with Retry-After) at most this many times, then follows the schedule. */
    public static final int MAX_DEFERRALS = 5;
    static final Duration DEFER_MIN = Duration.ofSeconds(30);
    static final Duration DEFER_MAX = Duration.ofHours(24);

    public static boolean clientError(Integer status) {
        return status != null && CLIENT_ERRORS.contains(status);
    }

    /** Whether an endpoint answering only client errors since {@code since} has done so long enough to be turned off. */
    public static boolean clientErrorsTooLong(OffsetDateTime since, OffsetDateTime now) {
        return since != null && !since.plus(CLIENT_ERRORS_DISABLE_AFTER).isAfter(now);
    }

    /**
     * How long to wait when the receiver asks for it: a 429 or 503 with a Retry-After (seconds, or an HTTP date),
     * clamped to 30 seconds to 24 hours, while the delivery has been deferred fewer than {@link #MAX_DEFERRALS}
     * times. Null: follow the retry schedule.
     */
    public static Duration deferral(Integer status, String retryAfter, int deferrals, OffsetDateTime now) {
        if (status == null || (status != 429 && status != 503) || deferrals >= MAX_DEFERRALS) return null;
        Duration wait = retryAfter(retryAfter, now);
        if (wait == null) return null;
        if (wait.compareTo(DEFER_MIN) < 0) return DEFER_MIN;
        return wait.compareTo(DEFER_MAX) > 0 ? DEFER_MAX : wait;
    }

    /** A Retry-After header as a wait from {@code now}: delta seconds or an HTTP date; null when absent or not readable. */
    static Duration retryAfter(String header, OffsetDateTime now) {
        if (header == null || header.isBlank()) return null;
        String h = header.strip();
        if (h.matches("^[0-9]{1,10}$")) return Duration.ofSeconds(Long.parseLong(h));
        try {
            OffsetDateTime at = OffsetDateTime.parse(h, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration d = Duration.between(now, at);
            return d.isNegative() ? Duration.ZERO : d;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The first 2 KB of a response body (2048 characters at most), or null for none. */
    public static String excerpt(String body) {
        if (body == null || body.isEmpty()) return null;
        String b = clean(body);
        return b.length() <= 2048 ? b : b.substring(0, 2048);
    }

    /** A message cut to 500 characters. */
    public static String error(String message) {
        if (message == null) return null;
        String m = clean(message);
        return m.length() <= 500 ? m : m.substring(0, 500);
    }

    /** Without NUL (PostgreSQL text refuses it) and the other control characters but tab and line breaks. */
    static String clean(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x20 || c == '\t' || c == '\n' || c == '\r') out.append(c);
        }
        return out.toString();
    }
}
