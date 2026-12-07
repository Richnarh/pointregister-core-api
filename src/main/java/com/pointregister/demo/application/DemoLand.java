package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.land.application.LandService;
import com.pointregister.land.domain.LandDocument;
import com.pointregister.land.domain.LandEncroachment;
import com.pointregister.land.domain.LandHearing;
import com.pointregister.land.domain.LandPayment;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * The Land pilot's own features (Phase 9): a family's land bank around Koforidua: sixty parcels with their boundaries
 * (a few without, or with an area that disagrees), tenure, use and GhanaPost addresses; leases to lessees (some ending
 * soon, two expired) with ground rent and rates paid over two years and some overdue; suits in court with their
 * hearings (some adjourned, one judgment given, the next ones in the diary); patrols over the year finding
 * encroachments (a kiosk, farming, sand winning), some resolved after a warning letter or the police; and the documents
 * of each parcel (indenture, site plan, title, receipts). Once (when it has no hearing yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoLand {
    private static final String[] TENURE = {"Customary freehold", "Leasehold", "Family land", "Stool or skin land", "Freehold", "Leasehold"};
    private static final String[] LESSEES = {"Kwame Boateng", "Accra Homes Ltd", "Efua Mensah", "Koforidua Poly Staff Union", "Yaw Asante",
            "Golden Tulip Developers", "Abena Owusu", "Eastern Agro Ltd", "Nana Agyeman", "Kojo Frimpong"};
    private static final String[] AREAS = {"Adweso", "Effiduase", "Asokore", "Oyoko", "Jumapo", "Nsukwao", "Srodae", "Ada"};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final LandService land;

    DemoLand(DemoOrganisations orgs, AssetService assets, LandService land) {
        this.orgs = orgs;
        this.assets = assets;
        this.land = land;
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Land pilot)", "@land.pilot.test", 9000L + "LAND".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "land_hearing")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " land");
        Random r = d.random;
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("LAND").forEach(x -> leaf.put(x.code(), x.id())));
        List<UUID> branches = new ArrayList<>();
        for (String k : List.of("head", "north", "depot")) if (d.branch.get(k) != null) branches.add(d.branch.get(k));
        String[] kinds = {"RESIDENTIAL_PLOTS", "RESIDENTIAL_PLOTS", "COMMERCIAL_PLOTS", "AGRICULTURAL_LAND", "UNDEVELOPED_LAND"};
        List<UUID> parcels = new ArrayList<>();
        List<Boolean> leased = new ArrayList<>();
        LocalDate today = AppTime.today();
        d.as("owner", () -> {
            for (int i = 0; i < 60; i++) {
                int k = i;
                String kind = kinds[k % kinds.length];
                UUID cat = leaf.get(kind);
                if (cat == null) continue;
                boolean farm = kind.equals("AGRICULTURAL_LAND");
                double side = farm ? 0.004 + r.nextDouble() * 0.004 : 0.0006 + r.nextDouble() * 0.0008;
                double lat = 6.07 + (k % 10) * 0.006;
                double lng = -0.27 + (k / 10) * 0.007;
                ObjectNode a = JsonNodeFactory.instance.objectNode();
                String area = AREAS[k % AREAS.length];
                a.put("parcel_number", area.substring(0, 3).toUpperCase(Locale.ROOT) + "/" + String.format("%03d", k + 1) + "/" + (2005 + k % 18));
                a.put("land_tenure", TENURE[k % TENURE.length]);
                a.put("land_use", farm ? "Agricultural" : kind.equals("COMMERCIAL_PLOTS") ? "Commercial" : kind.equals("UNDEVELOPED_LAND") ? "Vacant" : "Residential");
                a.put("digital_address", "EN-" + (100 + k * 7) + "-" + (4000 + k * 13));
                // the boundary: four corners, a little out of square; a few parcels not yet surveyed
                if (k % 13 != 7) {
                    double skew = side * 0.05 * (r.nextDouble() - 0.5);
                    a.put("gps_boundary", String.format(Locale.ROOT, "%.6f, %.6f%n%.6f, %.6f%n%.6f, %.6f%n%.6f, %.6f",
                            lat, lng, lat + side, lng + skew, lat + side + skew, lng + side, lat - skew, lng + side));
                }
                double acres = side * 110_540 * side * 111_320 * Math.cos(Math.toRadians(lat)) / 4046.86;
                // the recorded area agrees with the survey, but for a few
                a.put("area_acres", BigDecimal.valueOf(k % 11 == 4 ? acres * 1.6 : acres).setScale(2, java.math.RoundingMode.HALF_UP));
                a.put("site_plan_number", "SP/" + (2005 + k % 18) + "/" + (300 + k));
                boolean lease = k % 3 != 0;
                if (lease) {
                    a.put("lessee", LESSEES[k % LESSEES.length]);
                    a.put("lease_start", LocalDate.of(1995 + k % 25, 1 + k % 12, 1).toString());
                    LocalDate end = k % 17 == 5 ? today.minusDays(40 + k) : k % 9 == 2 ? today.plusDays(30 + k) : today.plusYears(5 + k % 40);
                    a.put("lease_expiry", end.toString());
                    a.put("ground_rent_amount", 600 + (k % 8) * 250);
                    a.put("ground_rent_due", today.withDayOfMonth(1).minusMonths(k % 4 == 1 ? 2 : -(1 + k % 9)).toString());
                }
                a.put("property_rates_due", today.withDayOfMonth(1).minusMonths(k % 6 == 2 ? 1 : -(2 + k % 10)).toString());
                a.put("litigation_status", "None");
                a.put("encroachment", false);
                // a few parcels have no title yet
                if (k % 4 != 3) a.put("land_title_number", "LC/EA/" + (1200 + k * 3));
                UUID branch = branches.get(k % branches.size());
                String name = (farm ? "Farmland at " : kind.equals("COMMERCIAL_PLOTS") ? "Commercial plot at " : kind.equals("UNDEVELOPED_LAND")
                        ? "Undeveloped land at " : "Plot at ") + area + " " + (k + 1);
                LocalDate acquired = LocalDate.of(1990 + k % 30, 1 + k % 12, 1);
                c.run("parcel", () -> {
                    UUID id = assets.create(new AssetService.NewAsset(cat, branch, null, null, null, null, name, "Family land", Asset.Status.IN_USE,
                            Asset.Condition.GOOD, Asset.Condition.GOOD, acquired, BigDecimal.valueOf(farm ? 80000 + k * 900L : 150000 + k * 4000L), "GHS",
                            null, null, acquired, null, a)).id();
                    parcels.add(id);
                    leased.add(lease);
                });
            }
            // the documents of each parcel
            for (int i = 0; i < parcels.size(); i++) {
                UUID p = parcels.get(i);
                int k = i;
                c.run("document", () -> land.fileDocument(new LandService.DocumentIn(p, LandDocument.DocType.INDENTURE, "Indenture", "IND/" + (500 + k),
                        LocalDate.of(1995 + k % 25, 3, 1), null, d.document("Indenture " + (k + 1)), null)));
                c.run("document", () -> land.fileDocument(new LandService.DocumentIn(p, LandDocument.DocType.SITE_PLAN, "Site plan", "SP/" + (300 + k),
                        null, null, d.document("Site plan " + (k + 1)), null)));
                if (k % 4 != 3) {
                    c.run("document", () -> land.fileDocument(new LandService.DocumentIn(p, LandDocument.DocType.LAND_TITLE, "Land title certificate",
                            "LC/EA/" + (1200 + k * 3), LocalDate.of(2008 + k % 15, 6, 1), null, d.document("Title " + (k + 1)), null)));
                }
                if (k % 7 == 0) {
                    c.run("document", () -> land.fileDocument(new LandService.DocumentIn(p, LandDocument.DocType.SEARCH_REPORT, "Lands Commission search",
                            "SR/" + (900 + k), today.minusMonths(2), today.plusMonths(4), d.document("Search " + (k + 1)), "Valid six months")));
                }
            }
        });
        // ground rent and rates over the last two years
        d.as("finance", () -> {
            for (int i = 0; i < parcels.size(); i++) {
                UUID p = parcels.get(i);
                int k = i;
                for (int y = today.getYear() - 2; y < today.getYear(); y++) {
                    int year = y;
                    if (leased.get(k) && k % 4 != 1) {
                        c.run("ground rent", () -> land.pay(p, new LandService.PaymentIn(LandPayment.Kind.GROUND_RENT, year,
                                BigDecimal.valueOf(600 + (k % 8) * 250L), "GHS", LocalDate.of(year, 3, 10 + k % 15), "Abuakwa Traditional Council",
                                "GR/" + year + "/" + (100 + k))));
                    }
                    if (k % 6 != 2) {
                        c.run("rates", () -> land.pay(p, new LandService.PaymentIn(LandPayment.Kind.PROPERTY_RATE, year,
                                BigDecimal.valueOf(150 + (k % 5) * 90L), "GHS", LocalDate.of(year, 5, 5 + k % 20), "New Juaben South Municipal Assembly",
                                "RT/" + year + "/" + (400 + k))));
                    }
                }
            }
        });
        // suits in court: their hearings, some adjourned, one judgment
        d.as("manager", () -> {
            String[] courts = {"High Court, Land Division, Koforidua", "Circuit Court, Koforidua", "Court of Appeal, Accra"};
            for (int i = 0; i < Math.min(8, parcels.size()); i++) {
                UUID p = parcels.get(i * 7 % parcels.size());
                int k = i;
                c.run("suit", () -> {
                    var h = land.addHearing(p, new LandService.HearingIn(null, "E" + (1 + k % 3) + "/" + (40 + k * 9) + "/" + (2023 + k % 3),
                            courts[k % courts.length], today.minusDays(60 - k * 5), "Mention", k % 2 == 0 ? "Ama Ofori Esq." : "Kwesi Bonsu Esq.",
                            null, null, null));
                    if (k == 0) {
                        land.updateHearing(h.id(), new LandService.HearingIn(h.version(), null, null, null, null, null, LandHearing.Status.JUDGMENT,
                                "Judgment for the family; costs awarded", null));
                    } else {
                        land.updateHearing(h.id(), new LandService.HearingIn(h.version(), null, null, null, null, null, LandHearing.Status.ADJOURNED,
                                "Adjourned for hearing", today.plusDays(3 + k * 6)));
                    }
                });
            }
        });
        // patrols over the year; encroachments found, some resolved
        d.as("manager", () -> {
            LandEncroachment.Kind[] what = {LandEncroachment.Kind.STRUCTURE, LandEncroachment.Kind.FARMING, LandEncroachment.Kind.SAND_WINNING,
                    LandEncroachment.Kind.FENCE, LandEncroachment.Kind.DUMPING};
            for (int i = 0; i < parcels.size(); i++) {
                UUID p = parcels.get(i);
                int k = i;
                if (k % 5 == 4) continue;
                boolean found = k % 6 == 1;
                LocalDate on = today.minusDays(k % 3 == 0 ? 220 + k : 5 + k * 3);
                c.run("patrol", () -> land.patrol(p, new LandService.PatrolIn(on, "Caretaker " + (1 + k % 4), k % 9 != 3, k % 7 != 2,
                        found ? "Found on the north side" : "All in order", BigDecimal.valueOf(6.07 + (k % 10) * 0.006), BigDecimal.valueOf(-0.27 + (k / 10) * 0.007),
                        found ? List.of(new LandService.EncroachmentIn(what[k % what.length], new String[]{"A kiosk put up over the pillar",
                                "Cassava farm on the eastern half", "Sand being won near the stream", "A fence moved two metres in",
                                "Refuse dumped at the gate"}[k % 5], k % 4 == 0 ? null : LESSEES[(k + 3) % LESSEES.length])) : List.of(),
                        List.of(d.photo("Patrol " + (k + 1))))));
            }
            for (var e : land.encroachments(LandEncroachment.Status.OPEN, null, null)) {
                int k = Math.abs(e.id().hashCode());
                c.run("encroachment action", () -> {
                    var warned = land.act(e.id(), new LandService.ActionIn(e.version(), before(e.foundOn().plusDays(3), today), "WARNING_LETTER", "Served by the caretaker", false));
                    if (k % 3 == 0) land.act(e.id(), new LandService.ActionIn(warned.version(), before(e.foundOn().plusDays(20), today), "POLICE",
                            "Reported at the district police", true));
                });
            }
        });
        c.report();
    }

    /** An action's day: as planned, but not after today (an action is dated between the find and today). */
    private static LocalDate before(LocalDate planned, LocalDate today) {
        return planned.isAfter(today) ? today : planned;
    }
}
