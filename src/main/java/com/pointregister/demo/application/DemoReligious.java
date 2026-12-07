package com.pointregister.demo.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.CustodyService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.booking.application.BookingService;
import com.pointregister.religious.application.ReligiousService;
import com.pointregister.religious.domain.RentalPayment;
import com.pointregister.religious.domain.Resolution;
import com.pointregister.utils.AppTime;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The Religious pilot's own features (Phase 9): the faith body's tree (Headquarters, Areas, Districts, Local
 * assemblies); gifts from twenty donors (instruments, sound, pews, a bus) and their letters of appreciation; chairs and
 * canopies for hire with four months of hires (paid, part paid, owed) and some to come; ministers' items handed over at
 * postings; five trustees, chapels and land vested in them, a lease approved and a sale awaiting their vote. Once (when
 * no trustee is appointed yet).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoReligious {
    private static final String[] DONORS = {"Mr. Kofi Mensah", "Mrs. Akua Boateng", "Elder Yaw Asante", "Deaconess Efua Quaye", "Dr. Kwame Ofori",
            "The Youth Ministry", "The Women's Fellowship", "Mr. & Mrs. Adjei", "Nana Agyeman", "Apostle J. K. Darko (rtd)", "Ama Serwaa Foods Ltd",
            "Brother Kojo Frimpong", "Sister Abena Owusu", "Elder Mawuli Agbeko", "The Men's Fellowship", "Mrs. Esi Nkrumah", "Mr. Ibrahim Mahama",
            "Emmanuel Tetteh & Family", "The Choir", "An anonymous member"};
    private static final String[][] GIFTS = {{"INSTRUMENTS", "Yamaha keyboard", "8500"}, {"INSTRUMENTS", "Drum set", "14000"},
            {"INSTRUMENTS", "Bass guitar", "4200"}, {"PUBLIC_ADDRESS", "Mixer (16 channels)", "9800"}, {"PUBLIC_ADDRESS", "Wireless microphones (4)", "3600"},
            {"PUBLIC_ADDRESS", "Speaker pair", "12000"}, {"FURNITURE", "Pews (lot of 20)", "18000"}, {"FURNITURE", "Pulpit", "5500"},
            {"OFFICE_EQUIPMENT", "Projector", "6800"}, {"OFFICE_EQUIPMENT", "Laptop for the media team", "9500"}, {"VEHICLES", "Toyota Coaster bus", "420000"}};

    private final DemoOrganisations orgs;
    private final AssetService assets;
    private final CustodyService custody;
    private final BookingService bookings;
    private final ReligiousService rel;
    private final com.pointregister.organisation.application.BranchService branches;

    DemoReligious(DemoOrganisations orgs, AssetService assets, CustodyService custody, BookingService bookings, ReligiousService rel,
                  com.pointregister.organisation.application.BranchService branches) {
        this.orgs = orgs;
        this.assets = assets;
        this.custody = custody;
        this.bookings = bookings;
        this.rel = rel;
        this.branches = branches;
    }

    void build(String pilotName) {
        DemoContext d = orgs.context(pilotName + " (Religious pilot)", "@religious.pilot.test", 9000L + "RELIGIOUS".hashCode());
        if (!orgs.exists(d.email("owner"))) return;
        orgs.load(d, Map.of("north", "BR1", "depot", "DP1"), Map.of());
        if (orgs.has(d, "rel_trustee")) return;
        DemoVolume.Counter c = new DemoVolume.Counter(d.name + " religious");
        lots.clear();
        lotSize.clear();
        Random r = d.random;
        Map<String, UUID> leaf = new HashMap<>();
        d.as("owner", () -> d.leaves("RELIGIOUS").forEach(x -> leaf.put(x.code(), x.id())));
        UUID head = d.branch.get("head");
        List<UUID> assemblies = new ArrayList<>();
        // the tree: the head office, two Areas (the pilot's branches), Districts, Local assemblies
        d.as("owner", () -> {
            c.run("level", () -> rel.setLevel(head, new ReligiousService.LevelIn("Headquarters")));
            for (String k : List.of("north", "depot")) {
                UUID area = d.branch.get(k);
                if (area == null) continue;
                // the pilot's two branches become the Areas, named as a faith body names them
                c.run("area name", () -> {
                    var dto = new com.pointregister.organisation.api.BranchDTO();
                    dto.setVersion(branches.findById(area).getVersion());
                    dto.setName(k.equals("north") ? "Greater Accra Area" : "Central Area");
                    branches.update(area, dto);
                });
                c.run("level", () -> rel.setLevel(area, new ReligiousService.LevelIn("Area")));
                c.run("districts", () -> {
                    var tree = rel.addNodes(new ReligiousService.NodesIn(area, "District",
                            List.of(k.equals("north") ? "Bethel District" : "Zion District", k.equals("north") ? "Ebenezer District" : "Shiloh District")));
                    for (var n : tree) {
                        if (!area.equals(n.parentId())) continue;
                        var more = rel.addNodes(new ReligiousService.NodesIn(n.branchId(), "Local assembly",
                                List.of(n.name().replace(" District", "") + " Central", n.name().replace(" District", "") + " New Town",
                                        n.name().replace(" District", "") + " Hill")));
                        more.stream().filter(m -> n.branchId().equals(m.parentId())).forEach(m -> assemblies.add(m.branchId()));
                    }
                });
            }
        });
        List<UUID> places = new ArrayList<>(assemblies);
        if (places.isEmpty()) places.add(head);
        // the gifts, and the property: chapels, mission houses and land, most vested in the trustees
        List<UUID> chapels = new ArrayList<>();
        List<UUID> houses = new ArrayList<>();
        List<UUID> giftsHeld = new ArrayList<>();
        d.as("owner", () -> {
            for (int i = 0; i < 60; i++) {
                String[] g = GIFTS[i % GIFTS.length];
                if (i % GIFTS.length == GIFTS.length - 1 && i > GIFTS.length) continue;
                int k = i;
                UUID cat = leaf.get(g[0]);
                if (cat == null) continue;
                ObjectNode a = JsonNodeFactory.instance.objectNode();
                a.put("acquired_by", "Donated");
                a.put("donor_name", DONORS[k % DONORS.length]);
                LocalDate given = AppTime.today().minusDays(10 + k * 17L % 700);
                a.put("donation_date", given.toString());
                if (g[0].equals("INSTRUMENTS") || g[0].equals("PUBLIC_ADDRESS")) {
                    a.put("brand", g[1].startsWith("Yamaha") ? "Yamaha" : "Behringer");
                    a.put("serial_number", "SN-" + (70000 + k * 31));
                    a.put("dedicated_on", given.plusDays(7).toString());
                }
                if (g[0].equals("VEHICLES")) a.put("registration_number", "GE " + (2200 + k) + "-24");
                if (g[0].equals("FURNITURE") && g[1].startsWith("Pews")) a.put("quantity", 20);
                UUID branch = places.get(k % places.size());
                c.run("gift", () -> giftsHeld.add(register(cat, branch, g[1], a, new BigDecimal(g[2]), given)));
            }
            String[][] property = {{"WORSHIP_BUILDINGS", "Chapel"}, {"MISSION_HOUSES", "Mission house"}, {"LAND", "Plot for a new chapel"}};
            for (int i = 0; i < places.size(); i++) {
                for (String[] p : property) {
                    if (p[0].equals("LAND") && i % 3 != 0) continue;
                    UUID cat = leaf.get(p[0]);
                    if (cat == null) continue;
                    int k = i;
                    ObjectNode a = JsonNodeFactory.instance.objectNode();
                    a.put("acquired_by", k % 4 == 1 ? "Donated" : "Built by members");
                    if (k % 4 == 1) a.put("donor_name", DONORS[(k * 3) % DONORS.length]);
                    a.put("land_title_number", "LC/" + (4000 + k * 7));
                    a.put("trustees_vested", k % 5 != 4);
                    if (p[0].equals("WORSHIP_BUILDINGS")) a.put("seating_capacity", 150 + k * 25);
                    a.put("insurance_expiry", AppTime.today().plusDays(k % 6 == 2 ? -20 : 60 + k * 9).toString());
                    UUID branch = places.get(k);
                    c.run("property", () -> {
                        UUID id = register(cat, branch, p[1], a, BigDecimal.valueOf(p[0].equals("LAND") ? 120000 : 450000 + k * 20000L),
                                LocalDate.of(1995 + k % 25, 1, 1));
                        if (p[0].equals("WORSHIP_BUILDINGS")) chapels.add(id);
                        if (p[0].equals("MISSION_HOUSES")) houses.add(id);
                    });
                }
            }
            // chairs and canopies for hire at the head office and the two Areas
            List<UUID> hireAt = new ArrayList<>(List.of(head));
            for (String k : List.of("north", "depot")) if (d.branch.get(k) != null) hireAt.add(d.branch.get(k));
            for (UUID b : hireAt) {
                c.run("for hire", () -> register(leaf.get("RENTABLE"), b, "Plastic chairs (lot)", attrs("Purchased", 2, 300), new BigDecimal("9000"), AppTime.today().minusYears(2)));
                c.run("for hire", () -> register(leaf.get("RENTABLE"), b, "Canopies (lot)", attrs("Purchased", 150, 6), new BigDecimal("13500"), AppTime.today().minusYears(2)));
                c.run("for hire", () -> register(leaf.get("RENTABLE"), b, "Round tables (lot)", attrs("Purchased", 15, 20), new BigDecimal("8000"), AppTime.today().minusYears(1)));
            }
            // letters of appreciation to most donors
            for (int i = 0; i < DONORS.length; i++) {
                if (i % 5 == 4) continue;
                String donor = DONORS[i];
                c.run("letter", () -> rel.issueLetter(new ReligiousService.LetterIn(donor, null, "Rev. Dr. Samuel Asamoah, General Superintendent", null,
                        AppTime.today().minusDays(3))));
            }
        });
        // four months of hires, and some to come
        d.as("manager", () -> {
            String[] customers = {"Mrs. Efua Quaye (wedding)", "The Asante family (funeral)", "Osu Youth Club (fun day)", "Mr. Kofi Adjei (naming)",
                    "Ama Serwaa Foods Ltd (launch)", "St Mary's School (speech day)"};
            List<UUID> lots = List.copyOf(this.lots);
            for (int i = 0; i < 30 && !lots.isEmpty(); i++) {
                int k = i;
                OffsetDateTime start = AppTime.now().truncatedTo(ChronoUnit.HOURS).minusDays(120 - k * 5L).withHour(7);
                OffsetDateTime end = start.plusHours(k % 3 == 0 ? 48 : 30);
                UUID lot = lots.get(k % lots.size());
                c.run("hire", () -> {
                    var q = rel.quote(new ReligiousService.QuoteIn(List.of(new ReligiousService.QuoteItem(lot, k % 4 == 0 ? null : 1 + (k * 37) % lotSize.getOrDefault(lot, 1))), start, end));
                    var line = q.lines().getFirst();
                    var b = bookings.create(new BookingService.NewBooking(null, customers[k % customers.length], "+23324400" + (1000 + k), null,
                            "Hire", null, start, end, List.of(new BookingService.ItemIn(lot, line.lotPerDay())), BigDecimal.ZERO, "GHS", null, true));
                    if (end.isBefore(AppTime.now())) {
                        b = bookings.checkOut(b.id(), new BookingService.CheckOut(b.version(), null));
                        bookings.giveBack(b.id(), new BookingService.Return(b.version(), null, null, k % 7 == 3 ? "Two chairs broken" : null));
                        BigDecimal due = q.total();
                        BigDecimal pay = k % 6 == 5 ? null : k % 4 == 1 ? due.divide(BigDecimal.valueOf(2), 2, java.math.RoundingMode.HALF_UP) : due;
                        if (pay != null && pay.signum() > 0) {
                            rel.pay(b.id(), new ReligiousService.PaymentIn(pay, end.toLocalDate().isAfter(AppTime.today()) ? AppTime.today() : end.toLocalDate(),
                                    RentalPayment.Method.values()[k % 3], customers[k % customers.length].replaceAll(" \\(.*", ""), "REF-" + (300 + k)));
                        }
                    }
                });
            }
        });
        // postings: ministers' items handed over
        d.as("owner", () -> {
            List<String> ministers = List.of("manager", "admin", "finance");
            for (int i = 0; i < Math.min(houses.size(), 3); i++) {
                UUID house = houses.get(i);
                UUID outgoing = d.membership(ministers.get(i));
                UUID incoming = d.membership(ministers.get((i + 1) % ministers.size()));
                int k = i;
                c.run("posting", () -> {
                    AssetService.AssetView h = assets.get(house);
                    custody.assign(house, new CustodyService.HandOut(h.version(), outgoing, null, null, "Resident minister", null));
                    List<UUID> extra = giftsHeld.stream().filter(g -> h.branchId().equals(assets.get(g).branchId())).limit(2).toList();
                    for (UUID g : extra) {
                        AssetService.AssetView gv = assets.get(g);
                        if (gv.custodianMembershipId() == null) custody.assign(g, new CustodyService.HandOut(gv.version(), outgoing, null, null, null, null));
                    }
                    rel.post(new ReligiousService.PostingIn(outgoing, incoming, h.branchId(), null, AppTime.today().minusDays(30 - k * 10),
                            "Posted at the annual conference", null));
                });
            }
        });
        // trustees: five appointed; a lease approved, a sale awaiting their vote
        List<String> trustees = List.of("owner", "admin", "finance", "finance2", "auditor");
        d.as("owner", () -> {
            for (String t : trustees) {
                c.run("trustee", () -> rel.appoint(new ReligiousService.TrusteeIn(d.membership(t), AppTime.today().minusYears(3))));
            }
        });
        if (!chapels.isEmpty()) {
            UUID[] res = new UUID[2];
            d.as("manager", () -> {
                c.run("resolution", () -> res[0] = rel.propose(new ReligiousService.ResolutionIn(Resolution.Action.LEASE, List.of(chapels.getFirst()),
                        "Lease the chapel hall on weekdays to the Montessori school for five years")).id());
                if (chapels.size() > 1) {
                    c.run("resolution", () -> res[1] = rel.propose(new ReligiousService.ResolutionIn(Resolution.Action.DISPOSE, List.of(chapels.get(1)),
                            "Sell the old chapel now the congregation meets in the new one")).id());
                }
            });
            for (String t : List.of("owner", "admin", "finance")) {
                d.as(t, () -> c.run("vote", () -> {
                    if (res[0] == null) return;
                    var now = rel.resolutions(null).stream().filter(x -> x.id().equals(res[0])).findFirst().orElseThrow();
                    if (now.status() != Resolution.Status.PENDING) return;
                    rel.vote(res[0], new ReligiousService.VoteIn(now.version(), true, null));
                }));
            }
            if (res[1] != null) {
                d.as("finance2", () -> c.run("vote", () -> {
                    var now = rel.resolutions(null).stream().filter(x -> x.id().equals(res[1])).findFirst().orElseThrow();
                    rel.vote(res[1], new ReligiousService.VoteIn(now.version(), true, "Agreed, at a fair price"));
                }));
            }
        }
        c.report();
    }

    /** The lots for hire registered by this build (for its hires). */
    private final List<UUID> lots = new ArrayList<>();
    private final Map<UUID, Integer> lotSize = new java.util.HashMap<>();

    private UUID register(UUID category, UUID branch, String name, ObjectNode attrs, BigDecimal cost, LocalDate on) {
        UUID id = assets.create(new AssetService.NewAsset(category, branch, null, null, null, null, name, "Faith body asset", Asset.Status.IN_USE,
                Asset.Condition.GOOD, Asset.Condition.GOOD, on, cost, "GHS", null, null, on, name.startsWith("Plot") ? null : 120, attrs)).id();
        if (attrs.has("rental_rate")) {
            lots.add(id);
            lotSize.put(id, Math.max(1, attrs.path("quantity").asInt(1)));
        }
        return id;
    }

    private static ObjectNode attrs(String acquiredBy, int rate, int quantity) {
        ObjectNode a = JsonNodeFactory.instance.objectNode();
        a.put("acquired_by", acquiredBy);
        a.put("rental_rate", rate);
        a.put("quantity", quantity);
        return a;
    }
}
