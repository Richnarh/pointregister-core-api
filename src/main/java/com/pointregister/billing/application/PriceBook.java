package com.pointregister.billing.application;

import com.pointregister.billing.domain.Subscription;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/**
 * The platform's billing tables as the API reads them: tiers, prices, coupons and the billing settings
 * ({@code billing.*} keys of {@code platform_setting}). Only the platform console changes them.
 */
@Component
public class PriceBook {
    public static final String DISCOUNT_STEPS = "billing.discount_steps";
    public static final String GRACE_DAYS = "billing.grace_days";
    public static final String VAT_ENABLED = "billing.vat_enabled";
    public static final String TAXES = "billing.taxes";
    public static final String BANK_DETAILS = "billing.bank_details";
    public static final String TIN = "billing.tin";
    public static final String ASSET_GRACE_PERCENT = "billing.asset_grace_percent";
    public static final int DEFAULT_GRACE_DAYS = 14;

    private final CrudService cs;
    private final tools.jackson.databind.json.JsonMapper json = tools.jackson.databind.json.JsonMapper.builder().build();

    public PriceBook(CrudService cs) {
        this.cs = cs;
    }

    /**
     * {@code assetLimit} null: no limit; {@code sectorCodes} empty: open to every sector. {@code apiKeyLimit},
     * {@code webhookEndpointLimit}: how many an organisation on the tier may have (0: none); {@code apiRateLimit}: the
     * most requests a minute one key may be given.
     */
    public record Tier(String code, String name, Integer assetLimit, long storageMb, List<String> sectorCodes, boolean free, int sortOrder,
                       boolean active, int apiKeyLimit, int webhookEndpointLimit, int apiRateLimit, boolean quoted) {
        public Tier(String code, String name, Integer assetLimit, long storageMb, List<String> sectorCodes, boolean free, int sortOrder,
                    boolean active, int apiKeyLimit, int webhookEndpointLimit, int apiRateLimit) {
            this(code, name, assetLimit, storageMb, sectorCodes, free, sortOrder, active, apiKeyLimit, webhookEndpointLimit, apiRateLimit, false);
        }

        public boolean openTo(String sector) {
            return sectorCodes.isEmpty() || sectorCodes.contains(sector);
        }

        public Long storageBytes() {
            return storageMb * 1024L * 1024L;
        }
    }

    public record Price(UUID id, String sectorCode, String tierCode, Subscription.Interval interval, BigDecimal amount, String currency) {
    }

    public record Coupon(UUID id, String code, String description, BigDecimal percentOff, BigDecimal amountOff, String currency, String duration,
                         Integer durationCycles, List<String> sectorCodes, Integer maxRedemptions, java.time.LocalDate redeemBy, boolean active,
                         boolean platformOnly) {
        public BillingRules.CouponTerms terms() {
            return new BillingRules.CouponTerms(code, percentOff, amountOff, new HashSet<>(sectorCodes));
        }
    }

    public List<Tier> tiers() {
        return cs.sql("""
                        SELECT code, name, asset_limit, storage_mb, sector_codes, is_free, sort_order, is_active, api_key_limit,
                               webhook_endpoint_limit, api_rate_limit, quoted FROM plan_tier
                        ORDER BY sort_order, code""")
                .list(r -> new Tier(r.getString(0), r.getString(1), r.getInt(2),
                        r.longValue(3), list(r.getStringList(4)), r.bool(5), r.intValue(6), r.bool(7), r.intValue(8), r.intValue(9),
                        r.intValue(10), r.bool(11)));
    }

    public Optional<Tier> tier(String code) {
        return tiers().stream().filter(t -> t.code().equals(code)).findFirst();
    }

    /** 400 {@code TIER_UNKNOWN}. */
    public Tier requireTier(String code) {
        String c = code == null ? null : code.strip().toUpperCase(Locale.ROOT);
        return tier(c).filter(Tier::active).orElseThrow(() -> new ApiError(HttpStatus.BAD_REQUEST, "Unknown tier: " + code, "TIER_UNKNOWN"));
    }

    public List<Price> prices() {
        return cs.sql("""
                        SELECT id, sector_code, tier_code, billing_interval, amount, currency FROM price WHERE is_active
                        ORDER BY sector_code, tier_code, billing_interval, currency""")
                .list(r -> new Price((UUID) r.get(0), r.getString(1), r.getString(2), Subscription.Interval.valueOf(r.getString(3)),
                        r.getBigDecimal(4), r.getString(5)));
    }

    /** The price in force, or empty. */
    public Optional<Price> price(String sector, String tier, Subscription.Interval interval, String currency) {
        return prices().stream().filter(p -> p.sectorCode().equals(sector) && p.tierCode().equals(tier) && p.interval() == interval
                && p.currency().equals(currency)).findFirst();
    }

    /** The price of a whole cycle; zero on a free tier. 409 {@code PRICE_NOT_SET} when the tier has none. */
    public BigDecimal requirePrice(String sector, Tier tier, Subscription.Interval interval, String currency) {
        if (tier.free()) return BigDecimal.ZERO.setScale(2);
        return price(sector, tier.code(), interval, currency).map(Price::amount)
                .orElseThrow(() -> new ApiError(HttpStatus.CONFLICT, "No " + interval.name().toLowerCase(Locale.ROOT) + " price is set for "
                        + sector + " on the " + tier.name() + " tier yet.", "PRICE_NOT_SET"));
    }

    public Optional<Coupon> coupon(UUID id) {
        return coupons("WHERE id = :id", Map.of("id", id)).stream().findFirst();
    }

    public Optional<Coupon> couponByCode(String code) {
        if (code == null || code.isBlank()) return Optional.empty();
        return coupons("WHERE upper(code) = upper(:code)", Map.of("code", code.strip())).stream().findFirst();
    }

    private List<Coupon> coupons(String where, Map<String, Object> p) {
        return cs.sql("""
                        SELECT id, code, description, percent_off, amount_off, currency, duration, duration_cycles, sector_codes,
                               max_redemptions, redeem_by, is_active, platform_only FROM coupon\s""" + where)
                .params(p)
                .list(r -> new Coupon((UUID) r.get(0), r.getString(1), r.getString(2), r.getBigDecimal(3), r.getBigDecimal(4), r.getString(5),
                        r.getString(6), r.getInt(7), list(r.getStringList(8)),
                        r.getInt(9), r.getLocalDate(10), r.bool(11), r.bool(12)));
    }

    /** How often the coupon was redeemed, by every organisation. */
    public long redemptions(UUID couponId) {
        Long n = cs.sql("SELECT billing_coupon_redemptions(CAST(:id AS uuid))").param("id", couponId.toString()).scalar(Long.class);
        return n == null ? 0 : n;
    }

    // ---- settings

    public Map<String, String> settings() {
        Map<String, String> out = new HashMap<>();
        cs.sql("SELECT key, value FROM platform_setting WHERE key LIKE 'billing.%'").list(r -> out.put(r.getString(0), r.getString(1)));
        return out;
    }

    public List<BigDecimal> discountSteps() {
        return BillingRules.steps(settings().get(DISCOUNT_STEPS));
    }

    public int graceDays() {
        try {
            return Integer.parseInt(settings().getOrDefault(GRACE_DAYS, String.valueOf(DEFAULT_GRACE_DAYS)).strip());
        } catch (NumberFormatException e) {
            return DEFAULT_GRACE_DAYS;
        }
    }

    /** The share over a tier's asset limit a sector may go before new assets are refused (default 10). */
    public int assetGracePercent() {
        try {
            return Math.max(0, Math.min(100, Integer.parseInt(settings().getOrDefault(ASSET_GRACE_PERCENT, "10").strip())));
        } catch (NumberFormatException e) {
            return 10;
        }
    }

    /** The lowest monthly price of a tier across sectors in the currency (a quoted tier's "from" price), or null. */
    public BigDecimal fromAmount(String tierCode, String currency) {
        return prices().stream().filter(p -> p.tierCode().equals(tierCode) && p.interval() == Subscription.Interval.MONTHLY
                && p.currency().equals(currency)).map(Price::amount).min(BigDecimal::compareTo).orElse(null);
    }

    /** The taxes charged on invoices: none while VAT is off. */
    public List<BillingRules.Tax> taxes() {
        Map<String, String> s = settings();
        if (!"true".equalsIgnoreCase(s.getOrDefault(VAT_ENABLED, "false"))) return List.of();
        return parseTaxes(s.get(TAXES));
    }

    public List<BillingRules.Tax> parseTaxes(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<BillingRules.Tax> out = new ArrayList<>();
        for (var node : json.readTree(text)) {
            out.add(new BillingRules.Tax(node.path("name").asString(), new BigDecimal(node.path("rate").asString())));
        }
        return out;
    }

    private static List<String> list(List<String> l) {
        return l == null ? List.of() : List.copyOf(l);
    }
}
