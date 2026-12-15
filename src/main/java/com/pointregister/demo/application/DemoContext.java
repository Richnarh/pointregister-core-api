package com.pointregister.demo.application;

import com.pointregister.access.application.PermissionCatalog;
import com.pointregister.asset.application.AssetService;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.media.application.MediaService;
import com.pointregister.media.domain.Media;
import com.pointregister.storage.ObjectStorage;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.*;
import java.util.List;
import java.util.function.Supplier;

/**
 * One demo organisation while it is built: who is in it, its branches, rooms and assets by key, and the helpers every
 * part of the demo uses (acting as a member, a photo uploaded as the app would, values for a category's fields).
 */
final class DemoContext {
    /** A demo member: their membership and what the request context needs. */
    record Person(String key, UUID userId, UUID membershipId, String role) {
    }

    final String name;
    final String domain;
    UUID org;
    final Map<String, Person> people = new LinkedHashMap<>();
    final Map<String, UUID> branch = new LinkedHashMap<>();
    final Map<String, UUID> room = new LinkedHashMap<>();
    final List<AssetService.AssetView> created = new ArrayList<>();
    /** Seeded so every build makes the same choices. */
    final Random random;
    private int imageNo;

    private final PermissionCatalog permissions;
    private final MediaService media;
    private final ObjectStorage storage;
    private final AssetService assets;
    private final CategoryService categories;

    DemoContext(String name, String domain, long seed, PermissionCatalog permissions, MediaService media, ObjectStorage storage,
                AssetService assets, CategoryService categories) {
        this.name = name;
        this.domain = domain;
        this.random = new Random(seed);
        this.permissions = permissions;
        this.media = media;
        this.storage = storage;
        this.assets = assets;
        this.categories = categories;
    }

    String email(String key) {
        return key + domain;
    }

    UUID membership(String key) {
        Person p = people.get(key);
        if (p == null) throw new IllegalStateException("No demo member " + key + " in " + name);
        return p.membershipId();
    }

    AssetService.AssetView named(String assetName) {
        return created.stream().filter(a -> a.name().equals(assetName)).findFirst()
                .orElseThrow(() -> new IllegalStateException("No demo asset named " + assetName + " in " + name));
    }

    long version(UUID assetId) {
        return assets.get(assetId).version();
    }

    /**
     * Up to {@code max} of {@code from} as they are now (re-read: custody, exits, moves and counts change them since
     * they were created) that {@code keep} accepts. Signed in.
     */
    List<AssetService.AssetView> live(List<AssetService.AssetView> from, java.util.function.Predicate<AssetService.AssetView> keep, int max) {
        List<AssetService.AssetView> out = new ArrayList<>();
        for (AssetService.AssetView a : from) {
            if (out.size() >= max) break;
            try {
                AssetService.AssetView now = assets.get(a.id());
                if (keep.test(now)) out.add(now);
            } catch (RuntimeException e) {
                // gone or out of reach: not a candidate
            }
        }
        return out;
    }

    /** On the register, in use or in store, held by nobody. */
    static boolean free(AssetService.AssetView a) {
        return a.custodianMembershipId() == null && (a.status() == com.pointregister.asset.domain.Asset.Status.IN_USE
                || a.status() == com.pointregister.asset.domain.Asset.Status.IN_STORE);
    }

    /** The assets still on the register (as created; their state may have moved on since). */
    List<AssetService.AssetView> inBranch(String branchKey) {
        UUID b = branch.get(branchKey);
        return created.stream().filter(a -> a.branchId().equals(b)).toList();
    }

    <T> T pick(List<T> list) {
        return list.get(random.nextInt(list.size()));
    }

    // ---- acting as a member

    /**
     * The first of {@code keys} that is a demo member other than the one signed in: who signs off what the signed-in
     * member prepared (segregation of duties, e.g. closing a stock-take they reconciled).
     */
    String other(String... keys) {
        UUID me = com.pointregister.utils.CurrentUser.membershipId();
        for (String k : keys) {
            Person p = people.get(k);
            if (p != null && !p.membershipId().equals(me)) return k;
        }
        throw new IllegalStateException("No other demo member in " + name);
    }

    void as(String key, Runnable work) {
        as(key, () -> {
            work.run();
            return null;
        });
    }

    /** Runs {@code work} signed in as the demo member, as a request with their access token would be. */
    <T> T as(String key, Supplier<T> work) {
        var previous = SecurityContextHolder.getContext().getAuthentication();
        Person p = people.get(key);
        if (p == null) throw new IllegalStateException("No demo member " + key + " in " + name);
        Instant now = Instant.now();
        RequestContext ctx = new RequestContext(p.userId(), org, p.membershipId(), p.role(), List.of("pwd"), now, false, now, null);
        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_" + p.role()));
        permissions.permissionsOf(p.role()).forEach(x -> authorities.add(new SimpleGrantedAuthority(x)));
        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(p.userId().toString(), null, authorities);
        token.setDetails(ctx);
        SecurityContextHolder.getContext().setAuthentication(token);
        try {
            return work.get();
        } finally {
            SecurityContextHolder.getContext().setAuthentication(previous);
        }
    }

    // ---- files

    /** A small PNG, uploaded and confirmed as the app's upload flow would, unattached; returns its media id. */
    UUID photo(String caption) {
        return file(Media.Kind.PHOTO, caption);
    }

    /** The same picture filed as a document (a signed note, a receipt, a certificate). */
    UUID document(String caption) {
        return file(Media.Kind.DOCUMENT, caption);
    }

    private UUID file(Media.Kind kind, String caption) {
        byte[] png = png(caption, name);
        var ticket = media.ticket(kind, "image/png", png.length);
        storage.put(ObjectStorage.Bucket.PRIVATE, ticket.key(), png, "image/png");
        return media.confirm(kind, ticket.key(), "demo-" + (++imageNo) + ".png", caption, null).id();
    }

    static byte[] png(String text, String organisation) {
        BufferedImage image = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(0xE8EEF4));
        g.fillRect(0, 0, 320, 200);
        g.setColor(new Color(0x1F3A5F));
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 18));
        g.drawString(text.length() > 30 ? text.substring(0, 30) : text, 16, 104);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        g.drawString(organisation + " · demo data", 16, 180);
        g.dispose();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- the catalogue

    /** The sector's visible leaf categories (those an asset can be registered in). */
    List<CategoryService.CategoryView> leaves(String sector) {
        return leaves(categories.tree(sector));
    }

    private static List<CategoryService.CategoryView> leaves(List<CategoryService.CategoryView> tree) {
        List<CategoryService.CategoryView> out = new ArrayList<>();
        for (CategoryService.CategoryView c : tree) {
            if (c.hidden()) continue;
            if (c.children() == null || c.children().isEmpty()) out.add(c);
            else out.addAll(leaves(c.children()));
        }
        return out;
    }

    /**
     * Values for the category's required fields, a serial number when it has one, and dates spread over the next few
     * months (so warranty and insurance reminders have something to say).
     */
    ObjectNode attributes(String sector, UUID categoryId, int serial) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        for (CategoryService.FieldView f : categories.fields(sector, categoryId)) {
            if (f.hidden()) continue;
            boolean serialField = f.key().contains("serial");
            boolean dateField = f.type() == com.pointregister.catalogue.domain.FieldType.DATE;
            if (!f.required() && !serialField && !dateField) continue;
            JsonNode options = f.options();
            switch (f.type()) {
                case TEXT, LONG_TEXT -> out.put(f.key(), fit(serialField ? "SN-" + (100000 + serial)
                        : f.key().contains("registration") ? "GR " + (1000 + serial % 9000) + "-24" : "Demo " + f.label(), f.validation()));
                case INTEGER, DECIMAL -> out.put(f.key(), number(f.validation(), 1));
                case BOOLEAN -> out.put(f.key(), true);
                // expiries from last month to a year and a half ahead; other dates in the past
                case DATE -> out.put(f.key(), (f.key().contains("expir") || f.key().contains("due") || f.key().contains("renew")
                        ? AppTime.today().plusDays(serial * 7L % 540 - 30) : AppTime.today().minusDays(30 + serial % 700)).toString());
                case SELECT -> {
                    if (options != null && !options.isEmpty()) out.put(f.key(), options.get(serial % options.size()).asString());
                }
                case MULTI_SELECT -> {
                    if (options != null && !options.isEmpty()) out.putArray(f.key()).add(options.get(0).asString());
                }
            }
        }
        return out;
    }

    private static String fit(String text, JsonNode validation) {
        if (validation != null && validation.has("maxLength")) {
            int max = validation.get("maxLength").asInt();
            if (max > 0 && text.length() > max) return text.substring(0, max);
        }
        return text;
    }

    private static long number(JsonNode validation, long fallback) {
        if (validation != null && validation.has("min")) return Math.max(fallback, validation.get("min").asLong());
        return fallback;
    }
}
