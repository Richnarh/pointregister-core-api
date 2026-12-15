package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.finance.domain.Disposal;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/** The pure rules of the disposal workflow: numbers, checks, the extra approval steps and how proceeds are shared. */
final class DisposalRules {
    static final int MAX_ASSETS = 500;

    /** Extra approval steps that a sector always needs (board of survey, trustees, donor), on top of the approval levels. */
    static final Map<String, String> SECTOR_STEPS = Map.of(
            "PUBLIC_SECTOR", "BOARD_OF_SURVEY",
            "RELIGIOUS", "TRUSTEES",
            "NGO", "DONOR");
    /**
     * The extra steps there are. MINISTER and PARLIAMENT are the outside authority a public-sector write-off needs
     * (PFM Act 2016 s.52(7)-(9)): the Minister (or the officer the Minister delegated) for worn-out stores, Parliament
     * for a loss (an asset missing). Their reference is the approval letter or the delegation.
     */
    static final Set<String> EXTRA_STEPS = Set.of("BOARD_OF_SURVEY", "TRUSTEES", "DONOR", "MINISTER", "PARLIAMENT");

    /** Methods where nothing is received. */
    static final Set<Disposal.Method> NO_PROCEEDS = EnumSet.of(Disposal.Method.DONATION, Disposal.Method.WRITE_OFF, Disposal.Method.DESTROYED);
    /** Methods that name a buyer or recipient. */
    static final Set<Disposal.Method> COUNTERPARTY = EnumSet.of(Disposal.Method.SALE, Disposal.Method.AUCTION, Disposal.Method.TENDER,
            Disposal.Method.TRADE_IN, Disposal.Method.DONATION);
    /** Methods sold to the highest bidder against a reserve price (Act 663 s.84). */
    static final Set<Disposal.Method> BIDDING = EnumSet.of(Disposal.Method.AUCTION, Disposal.Method.TENDER);

    /** Which certificate an executed disposal gets: of sale (Form SMM11), of destruction (Form SMM12), or the general one. */
    enum Certificate {
        SALE("Certificate of sale (Form SMM11)"), DESTRUCTION("Certificate of destruction (Form SMM12)"), GENERAL("Disposal certificate");

        final String title;

        Certificate(String title) {
            this.title = title;
        }
    }

    static Certificate certificate(Disposal.Method m) {
        return switch (m) {
            case SALE, AUCTION, TENDER -> Certificate.SALE;
            case SCRAP, DESTROYED -> Certificate.DESTRUCTION;
            default -> Certificate.GENERAL;
        };
    }

    /** 400 {@code RESERVE_PRICE_REQUIRED}: a public-sector auction or tender is sold against a reserve price. */
    static void requireReserve(Disposal.Method m, Collection<String> sectorCodes, BigDecimal reserve) {
        if (BIDDING.contains(m) && sectorCodes.contains("PUBLIC_SECTOR") && (reserve == null || reserve.signum() == 0)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Set the reserve price for the " + m.name().toLowerCase(Locale.ROOT) + ".", "RESERVE_PRICE_REQUIRED");
        }
    }

    /** 409 {@code BELOW_RESERVE_PRICE}: an auction or tender is not sold for less than its reserve price. */
    static void requireAtLeastReserve(Disposal.Method m, BigDecimal reserve, BigDecimal proceeds) {
        if (BIDDING.contains(m) && reserve != null && proceeds != null && proceeds.compareTo(reserve) < 0) {
            throw new ApiError(HttpStatus.CONFLICT, "The proceeds are below the reserve price: offer it again or have the reserve price approved anew.",
                    "BELOW_RESERVE_PRICE");
        }
    }

    /** The witnesses named: at most 10, each at most 160 characters (400 {@code TEXT_TOO_LONG}, {@code TOO_MANY_WITNESSES}). */
    static List<String> witnesses(List<String> in) {
        List<String> out = new ArrayList<>();
        if (in == null) return out;
        for (String w : in) {
            if (w == null || w.isBlank()) continue;
            String v = w.strip();
            if (v.length() > 160) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 160 characters.", "TEXT_TOO_LONG");
            if (!out.contains(v)) out.add(v);
        }
        if (out.size() > 10) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 10 witnesses.", "TOO_MANY_WITNESSES");
        return out;
    }

    private DisposalRules() {
    }

    static String number(int year, long n) {
        return String.format("DSP-%d-%05d", year, n);
    }

    /** 400 {@code METHOD_REQUIRED}; {@code METHOD_INVALID} for TRANSFER, which only a transfer to another organisation makes. */
    static Disposal.Method method(Disposal.Method m) {
        if (m == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose how the assets are disposed of.", "METHOD_REQUIRED");
        if (m == Disposal.Method.TRANSFER) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Transfers to another organisation are made from Transfers.", "METHOD_INVALID");
        }
        return m;
    }

    /** 400 {@code REASON_REQUIRED}, {@code TEXT_TOO_LONG}. */
    static String reason(String reason) {
        String r = reason == null ? null : reason.strip();
        if (r == null || r.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the assets are disposed of.", "REASON_REQUIRED");
        if (r.length() > 2000) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 2000 characters.", "TEXT_TOO_LONG");
        return r;
    }

    /** The distinct assets of a request: 400 {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}. */
    static List<UUID> assets(List<UUID> ids) {
        List<UUID> out = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
        if (out.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one asset.", "ASSETS_REQUIRED");
        if (out.size() > MAX_ASSETS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + MAX_ASSETS + " assets in one disposal.", "TOO_MANY_ASSETS");
        }
        return out;
    }

    /** 400 {@code AMOUNT_INVALID} for a negative amount or one with more than 2 decimals. */
    static BigDecimal amount(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.stripTrailingZeros().scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Amounts are 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** 400 {@code CURRENCY_INVALID}; null when not given. */
    static String currency(String currency) {
        if (currency == null || currency.isBlank()) return null;
        String c = currency.strip().toUpperCase(Locale.ROOT);
        if (!c.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "Use a 3-letter currency code.", "CURRENCY_INVALID");
        return c;
    }

    /** The extra steps asked for: 400 {@code EXTRA_STEP_INVALID} for an unknown one. */
    static Set<String> extraSteps(Collection<String> asked) {
        Set<String> out = new TreeSet<>();
        if (asked == null) return out;
        for (String s : asked) {
            if (s == null || s.isBlank()) continue;
            String k = s.strip().toUpperCase(Locale.ROOT);
            if (!EXTRA_STEPS.contains(k)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Extra steps are BOARD_OF_SURVEY, TRUSTEES, DONOR, MINISTER and PARLIAMENT.",
                        "EXTRA_STEP_INVALID");
            }
            out.add(k);
        }
        return out;
    }

    /** The steps the assets' sectors need, with those asked for. */
    static Set<String> requiredSteps(Collection<String> sectorCodes, Collection<String> asked) {
        Set<String> out = new TreeSet<>(extraSteps(asked));
        for (String s : sectorCodes) {
            String step = s == null ? null : SECTOR_STEPS.get(s);
            if (step != null) out.add(step);
        }
        return out;
    }

    /**
     * As above, with the outside authority of a public-sector write-off (PFM Act s.52(7)-(9)): PARLIAMENT when an asset of
     * the lot is missing (a loss), else MINISTER (worn-out stores written off).
     */
    static Set<String> requiredSteps(Collection<String> sectorCodes, Collection<String> asked, Disposal.Method method, boolean anyMissing) {
        Set<String> out = requiredSteps(sectorCodes, asked);
        // PARLIAMENT asked for (a board found the assets missing) stands in for the Minister
        if (method == Disposal.Method.WRITE_OFF && sectorCodes.contains("PUBLIC_SECTOR")) out.add(anyMissing || out.contains("PARLIAMENT") ? "PARLIAMENT" : "MINISTER");
        return out;
    }

    /**
     * The carrying-out checks: 400 {@code DATE_REQUIRED}, {@code DATE_IN_FUTURE}, {@code PROCEEDS_REQUIRED},
     * {@code PROCEEDS_NOT_ALLOWED} (a donation, write-off or destruction receives nothing), {@code BUYER_REQUIRED}.
     */
    static void requireExecution(Disposal.Method method, LocalDate date, LocalDate today, BigDecimal proceeds, String buyer) {
        if (date == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the date of the disposal.", "DATE_REQUIRED");
        if (date.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, "The disposal cannot be dated in the future.", "DATE_IN_FUTURE");
        if (proceeds == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the proceeds received (0 for none).", "PROCEEDS_REQUIRED");
        if (NO_PROCEEDS.contains(method) && proceeds.signum() > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A " + method.name().toLowerCase(Locale.ROOT).replace('_', '-') + " receives nothing.",
                    "PROCEEDS_NOT_ALLOWED");
        }
        if (COUNTERPARTY.contains(method) && (buyer == null || buyer.isBlank())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Name the buyer or recipient.", "BUYER_REQUIRED");
        }
    }

    /**
     * Shares {@code total} across the assets in proportion to {@code weights} (their net book values), to the cent; the
     * last asset takes the rounding. With no weight at all, equal shares.
     */
    static Map<UUID, BigDecimal> allocate(BigDecimal total, LinkedHashMap<UUID, BigDecimal> weights) {
        Map<UUID, BigDecimal> out = new LinkedHashMap<>();
        if (weights.isEmpty()) return out;
        BigDecimal t = total == null || total.signum() <= 0 ? BigDecimal.ZERO : total.setScale(2, RoundingMode.DOWN);
        Map<UUID, BigDecimal> w = new LinkedHashMap<>();
        weights.forEach((id, v) -> w.put(id, v == null || v.signum() < 0 ? BigDecimal.ZERO : v));
        BigDecimal sum = w.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        // no weight at all: equal shares
        if (sum.signum() == 0) w.replaceAll((id, v) -> BigDecimal.ONE);
        BigDecimal weightSum = sum.signum() == 0 ? BigDecimal.valueOf(w.size()) : sum;
        // each share rounded down to the cent, then the cents left over to the largest remainders: never negative,
        // never anything to a weight of 0 while another weight is above 0
        BigDecimal cents = t.movePointRight(2);
        Map<UUID, BigDecimal> remainder = new LinkedHashMap<>();
        BigDecimal given = BigDecimal.ZERO;
        for (Map.Entry<UUID, BigDecimal> e : w.entrySet()) {
            BigDecimal exact = cents.multiply(e.getValue()).divide(weightSum, 10, RoundingMode.DOWN);
            BigDecimal floor = exact.setScale(0, RoundingMode.DOWN);
            out.put(e.getKey(), floor);
            remainder.put(e.getKey(), exact.subtract(floor));
            given = given.add(floor);
        }
        int left = cents.subtract(given).intValueExact();
        List<UUID> order = new ArrayList<>(w.keySet());
        order.removeIf(id -> w.get(id).signum() == 0);
        order.sort((a, b) -> remainder.get(b).compareTo(remainder.get(a)));
        for (int i = 0; i < left && !order.isEmpty(); i++) {
            UUID id = order.get(i % order.size());
            out.put(id, out.get(id).add(BigDecimal.ONE));
        }
        out.replaceAll((id, v) -> v.movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY));
        return out;
    }

    /**
     * Shares given by hand: one per asset of the disposal and adding up to the proceeds (400 {@code SHARES_INVALID}).
     */
    static Map<UUID, BigDecimal> manual(BigDecimal total, Collection<UUID> assets, Map<UUID, BigDecimal> shares) {
        if (shares == null || !shares.keySet().equals(new HashSet<>(assets))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give a share of the proceeds for each asset of the disposal.", "SHARES_INVALID");
        }
        Map<UUID, BigDecimal> out = new LinkedHashMap<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (UUID a : assets) {
            BigDecimal s = amount(shares.get(a));
            if (s == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give a share of the proceeds for each asset of the disposal.", "SHARES_INVALID");
            out.put(a, s);
            sum = sum.add(s);
        }
        if (sum.compareTo(total == null ? BigDecimal.ZERO : total) != 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The shares add up to " + sum.toPlainString() + ", not the proceeds.", "SHARES_INVALID");
        }
        return out;
    }

    /** The disposal method of an exit type (Phase 3). */
    static Disposal.Method methodOfExit(String exitType) {
        return switch (exitType) {
            case "SOLD" -> Disposal.Method.SALE;
            case "DONATED" -> Disposal.Method.DONATION;
            case "SCRAPPED" -> Disposal.Method.SCRAP;
            case "DESTROYED" -> Disposal.Method.DESTROYED;
            default -> Disposal.Method.WRITE_OFF; // lost, stolen, returned to the lessor
        };
    }
}
