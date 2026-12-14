package com.pointregister;

import com.pointregister.identity.application.Totp;
import com.pointregister.notification.Mailer;
import com.pointregister.support.ApiClient;
import com.pointregister.support.ApiClient.Response;
import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * The generated cross-tenant suite (release blocker): every endpoint of the OpenAPI document that takes an id is
 * called with organisation A's Owner token and organisation B's real ids. Every call must answer 404, and B's data
 * must be unchanged afterwards. An endpoint whose id this suite cannot supply fails the test, so a new endpoint can
 * never skip it: add its id to {@link #idsOfB}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrossTenantApiTest {
    private static final String PASSWORD = "correct horse battery";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        String url = TestDatabases.create("asset_cross_tenant");
        dbUrl = url;
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> TestDatabases.APP_USER);
        registry.add("spring.datasource.password", () -> TestDatabases.APP_PASSWORD);
        registry.add("spring.flyway.user", () -> TestDatabases.OWNER_USER);
        registry.add("spring.flyway.password", () -> TestDatabases.OWNER_PASSWORD);
        registry.add("auth.refresh-cookie.secure", () -> "false");
        // the local file store signs its upload links with this
        registry.add("storage.signing-key", () -> "test-signing-key-test-signing-key");
    }

    @LocalServerPort
    int port;

    @MockitoBean(reset = MockReset.NONE)
    Mailer mailer;

    ApiClient api;
    String tokenA;
    String tokenB;
    String refreshB;
    /** Path parameter values of organisation B, by the path's first segment and parameter name. */
    final Map<String, String> idsOfB = new HashMap<>();
    /** The test database, to verify both organisations (transfers need it). */
    static String dbUrl;

    @BeforeAll
    void twoOrganisations() {
        api = new ApiClient(port);
        tokenA = owner("Alpha", "a@cross.test").data().path("accessToken").asString();

        Response b = owner("Bravo", "b@cross.test");
        tokenB = b.data().path("accessToken").asString();
        refreshB = b.refreshCookie().orElseThrow();
        String headB = b.data().path("session").path("homeBranch").path("id").asString();
        verifyEmail("b@cross.test", tokenB);
        String branchB = api.post("/branches", tokenB, Map.of("name", "Bravo North", "type", "BRANCH", "parentId", headB))
                .data().path("id").asString();
        api.post("/invitations", tokenB, Map.of("email", "staff@cross.test", "roleCode", "VIEWER", "homeBranchId", branchB));
        ArgumentCaptor<String> link = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendInvitation(eq("staff@cross.test"), anyString(), anyString(), anyString(), link.capture());
        String staffToken = api.post("/invitations/accept", null, Map.of("token", link.getValue(), "password", PASSWORD))
                .data().path("accessToken").asString();
        String memberB = api.get("/me", staffToken).data().path("membership").path("id").asString();
        api.post("/invitations", tokenB, Map.of("email", "pending@cross.test", "roleCode", "VIEWER", "homeBranchId", branchB));
        String invitationB = api.get("/invitations", tokenB).data().path("pageResult").get(0).path("id").asString();
        String secret = api.post("/me/mfa/totp/setup", tokenB, null).data().path("secret").asString();
        String factorB = api.get("/me/mfa", tokenB).data().path("factors").get(0).path("id").asString();
        String sessionB = api.send("GET", "/auth/sessions", tokenB, null, b.refreshCookie().orElseThrow())
                .data().get(0).path("id").asString();

        // B's own category and field, from its Education sector
        api.post("/organisation/sectors", tokenB, Map.of("sectorCodes", List.of("EDUCATION", "GENERAL_BUSINESS")));
        idsOfB.put("categories/id", api.get("/categories", tokenB).data().get(0).path("id").asString());
        idsOfB.put("fields/id", api.get("/fields", tokenB).data().get(0).path("id").asString());
        // B's asset: the first leaf category, so its fields are those of a real category
        String desksB = api.get("/categories?sector=EDUCATION", tokenB).data().get(0).path("children").get(0).path("id").asString();
        idsOfB.put("assets/id", api.post("/assets", tokenB, Map.of("categoryId", desksB, "branchId", headB, "name", "Desk 1"))
                .data().path("id").asString());
        // B's asset code: scanning it with A's token must find nothing
        idsOfB.put("scan/code", api.get("/assets/" + idsOfB.get("assets/id"), tokenB).data().path("code").asString());
        idsOfB.put("imports/id", uploadImport(tokenB));
        idsOfB.put("evidence-rules/id", api.post("/evidence-rules", tokenB, Map.of("eventType", "REGISTERED", "kind", "PHOTO"))
                .data().path("id").asString());
        idsOfB.put("assets/eventId", api.get("/assets/" + idsOfB.get("assets/id") + "/events", tokenB).data().get(0)
                .path("id").asString());
        // B's asset assigned to its staff member, a damage report on it, and an approval rule
        String assetB = idsOfB.get("assets/id");
        idsOfB.put("custody/id", api.post("/assets/" + assetB + "/assign", tokenB, Map.of("membershipId", memberB,
                "version", api.get("/assets/" + assetB, tokenB).data().path("version").asLong())).data().path("custody").path("id").asString());
        idsOfB.put("damage-reports/id", api.post("/assets/" + assetB + "/damage-reports", tokenB, Map.of("cause", "ACCIDENT",
                "severity", "MINOR", "description", "Scratched top", "mediaIds", List.of(uploadPhoto(tokenB)),
                "version", api.get("/assets/" + assetB, tokenB).data().path("version").asLong())).data().path("id").asString());
        idsOfB.put("approval-rules/id", api.post("/approval-rules", tokenB, Map.of("subjectType", "EXIT")).data().path("id").asString());
        // a second asset of B, whose exit waits for that rule's approval
        String chairB = api.post("/assets", tokenB, Map.of("categoryId", desksB, "branchId", headB, "name", "Chair 1"))
                .data().path("id").asString();
        idsOfB.put("asset-exits/id", api.post("/asset-exits", tokenB, Map.of("assetId", chairB, "type", "SCRAPPED",
                "version", api.get("/assets/" + chairB, tokenB).data().path("version").asLong(),
                "reason", "Broken", "mediaIds", List.of(uploadPhoto(tokenB)))).data().path("id").asString());
        // B's draft stock-take of its head office
        idsOfB.put("stocktakes/id", api.post("/stocktakes", tokenB, Map.of("name", "Year end", "branchId", headB))
                .data().path("id").asString());
        idsOfB.put("branches/id", branchB);
        idsOfB.put("locations/id", api.post("/locations", tokenB, Map.of("branchId", branchB, "type", "SITE", "name", "Bravo campus"))
                .data().path("id").asString());
        idsOfB.put("media/id", uploadPhoto(tokenB));
        idsOfB.put("saved-views/id", api.post("/saved-views", tokenB, Map.of("name", "Bravo desks", "shared", true))
                .data().path("id").asString());
        idsOfB.put("third-parties/id", api.post("/third-parties", tokenB, Map.of("name", "Bravo Repairs", "type", "VENDOR_REPAIRER"))
                .data().path("id").asString());
        JsonNode movementB = api.post("/movements", tokenB, Map.of("type", "BRANCH_TO_BRANCH", "toBranchId", branchB,
                "assetIds", List.of(idsOfB.get("assets/id")))).data();
        idsOfB.put("movements/id", movementB.path("movement").path("id").asString());
        idsOfB.put("movements/itemId", movementB.path("items").get(0).path("id").asString());
        // both organisations verified; B's draft transfer to A: A must not see it (a draft is the sender's alone)
        TestDatabases.exec(dbUrl, "UPDATE organisation SET verification_status = 'VERIFIED'");
        String codeA = api.get("/organisation", tokenA).data().path("code").asString();
        idsOfB.put("org-transfers/id", api.post("/org-transfers", tokenB, Map.of("receiverCode", codeA, "senderBranchId", headB,
                "reason", "DONATION")).data().path("id").asString());
        // B's maintenance: a plan for its desk every 3 months, and a corrective work order on it
        idsOfB.put("maintenance-plans/id", api.post("/maintenance-plans", tokenB, Map.of("name", "Desk check", "assetId", idsOfB.get("assets/id"),
                "calendarInterval", 3, "calendarUnit", "MONTH")).data().path("id").asString());
        idsOfB.put("work-orders/id", api.post("/work-orders", tokenB, Map.of("assetId", idsOfB.get("assets/id"), "type", "CORRECTIVE",
                "title", "Wobbly leg")).data().path("workOrder").path("id").asString());
        // B's finance: a drafted run (which makes its books), its accounting book, a tax pool; any id for an export
        idsOfB.put("depreciation-runs/id", api.post("/depreciation-runs", tokenB, Map.of("year", 2026, "month", 1)).data().path("id").asString());
        idsOfB.put("assets/bookId", api.get("/finance/books", tokenB).data().get(0).path("id").asString());
        idsOfB.put("tax/id", api.get("/tax/pools", tokenB).data().get(0).path("id").asString());
        idsOfB.put("tax/year", "2026");
        idsOfB.put("finance/categoryId", idsOfB.get("categories/id"));
        idsOfB.put("finance/id", UUID.randomUUID().toString());
        // a month's last day, not an id, from before any organisation existed: A finds no snapshot of its own (404)
        idsOfB.put("inventory/period", "2000-01-31");
        idsOfB.put("exports/id", api.post("/exports", tokenB, Map.of("includeMedia", false)).data().path("id").asString());
        idsOfB.put("members/id", memberB);
        idsOfB.put("invitations/id", invitationB);
        idsOfB.put("me/factorId", factorB);
        idsOfB.put("auth/id", sessionB);
        idsOfB.put("support-grants/id", api.post("/support-grants", tokenB, Map.of("durationHours", 2, "reason", "Help with import",
                "access", "READ")).data().path("id").asString());
        // B's maintenance records: a parts store, a part, a count of the store, a fault report and a service contract
        String storeB = api.post("/stores", tokenB, Map.of("name", "Bravo Store", "branchId", headB)).data().path("id").asString();
        idsOfB.put("stores/id", storeB);
        idsOfB.put("parts/id", api.post("/parts", tokenB, Map.of("partNumber", "BR-001", "name", "Bravo filter", "unit", "each"))
                .data().path("id").asString());
        idsOfB.put("store-counts/id", api.post("/store-counts", tokenB, Map.of("storeId", storeB, "name", "Bravo count"))
                .data().path("id").asString());
        idsOfB.put("fault-requests/id", api.post("/fault-requests", tokenB, Map.of("assetId", idsOfB.get("assets/id"),
                "description", "Leg loose", "usable", true)).data().path("id").asString());
        idsOfB.put("service-contracts/id", api.post("/service-contracts", tokenB, Map.of("vendorId", idsOfB.get("third-parties/id"),
                "number", "BR-AMC-1", "scope", Map.of("assetIds", List.of(idsOfB.get("assets/id"))), "startDate", "2026-01-01",
                "endDate", "2026-12-31"))
                .data().path("id").asString());
        idsOfB.put("maintenance/membershipId", memberB);
        idsOfB.put("maintenance/categoryId", idsOfB.get("categories/id"));
        // a cost or labour line of B's work order: any id (the work order is B's, so A gets 404 first)
        idsOfB.put("work-orders/lineId", UUID.randomUUID().toString());
        // B's disposal draft of a third asset
        String tableB = api.post("/assets", tokenB, Map.of("categoryId", desksB, "branchId", headB, "name", "Table 1"))
                .data().path("id").asString();
        idsOfB.put("disposals/id", api.post("/disposals", tokenB, Map.of("assetIds", List.of(tableB), "method", "SCRAP",
                "reason", "Broken")).data().path("id").asString());
        // B's reminder rule (also the id for a delivery's resend: B has no delivery A could reach), a tracked date field
        idsOfB.put("organisation/id", api.post("/organisation/reminder-rules", tokenB, Map.of("kind", "*", "offsets", List.of(30)))
                .data().path("id").asString());
        JsonNode dateFields = api.get("/organisation/tracked-fields", tokenB).data();
        idsOfB.put("organisation/fieldId", dateFields.isArray() && !dateFields.isEmpty() ? dateFields.get(0).path("id").asString()
                : UUID.randomUUID().toString());
        // ids of things B has none of yet, and names that are not ids: A must get 404 for each
        idsOfB.put("org-transfers/fileId", UUID.randomUUID().toString());
        idsOfB.put("notifications/id", UUID.randomUUID().toString());
        idsOfB.put("tracked-dates/id", UUID.randomUUID().toString());
        idsOfB.put("devices/id", UUID.randomUUID().toString());
        idsOfB.put("devices/blockId", UUID.randomUUID().toString());
        idsOfB.put("sync/id", UUID.randomUUID().toString());
        idsOfB.put("public/token", "no-such-token");
        idsOfB.put("public/publicCode", "NO-SUCH-CODE");
        idsOfB.put("webhooks/channel", "fax");
        idsOfB.put("webhooks/provider", "none");
        idsOfB.put("reports/type", "no-such-report");
        // a sector's code: B's Education, which A has not enabled (its upgrade is B's alone)
        idsOfB.put("organisation/code", "EDUCATION");
        // the shared building blocks of Phase 9: a map feature, an inspection and its template, a booking, a customer
        // site (a placement id: any), a biological group
        idsOfB.put("map/id", api.post("/map/features", tokenB, Map.of("kind", "SITE", "name", "Bravo site", "branchId", headB,
                "geometry", Map.of("type", "Point", "coordinates", List.of(-0.18, 5.6)))).data().path("id").asString());
        idsOfB.put("inspection-templates/id", api.post("/inspection-templates", tokenB, Map.of("name", "Bravo check", "kind", "GENERAL",
                "items", List.of(Map.of("key", "ok", "label", "All fine", "type", "CHECK")))).data().path("id").asString());
        idsOfB.put("inspections/id", api.post("/inspections", tokenB, Map.of("templateId", idsOfB.get("inspection-templates/id"),
                "assetId", idsOfB.get("assets/id"))).data().path("id").asString());
        idsOfB.put("bookings/id", api.post("/bookings", tokenB, Map.of("customerName", "Bravo customer", "startsAt", "2027-01-10T08:00:00Z",
                "endsAt", "2027-01-11T08:00:00Z", "items", List.of(Map.of("assetId", idsOfB.get("assets/id"))))).data().path("id").asString());
        idsOfB.put("sites/id", api.post("/sites", tokenB, Map.of("code", "BR-1", "name", "Bravo outlet", "branchId", headB))
                .data().path("id").asString());
        idsOfB.put("site-placements/id", UUID.randomUUID().toString());
        // the Fleet pack: B has no fleet (its sectors do not include it); any driver, trip or accident id must be 404
        idsOfB.put("fleet/id", UUID.randomUUID().toString());
        // the Real Estate pack: B has none of it; any lease or document id must be 404
        idsOfB.put("real-estate/id", UUID.randomUUID().toString());
        // the Manufacturing pack: a machine is an asset (B's), a parts-list line B has none of
        idsOfB.put("machines/id", idsOfB.get("assets/id"));
        idsOfB.put("machines/lineId", UUID.randomUUID().toString());
        // the Mining pack: a component or machine is an asset (B's)
        idsOfB.put("mining/id", idsOfB.get("assets/id"));
        // the Banking pack: a licence is an asset (B's); a seat and a wipe B has none of
        idsOfB.put("banking/id", idsOfB.get("assets/id"));
        idsOfB.put("banking/seatId", UUID.randomUUID().toString());
        // the Public Sector pack: a board of survey and its item B has none of
        idsOfB.put("public-sector/id", UUID.randomUUID().toString());
        idsOfB.put("public-sector/itemId", UUID.randomUUID().toString());
        // the Land pack: a parcel is an asset (B's); a hearing or an encroachment B has none of
        idsOfB.put("land/id", idsOfB.get("assets/id"));
        // the Religious pack: B's branch for the tree, B's booking for the rentals, ids B has none of for the rest
        idsOfB.put("religious/branchId", headB);
        idsOfB.put("religious/bookingId", idsOfB.get("bookings/id"));
        idsOfB.put("religious/id", UUID.randomUUID().toString());
        idsOfB.put("agriculture/id", UUID.randomUUID().toString());
        idsOfB.put("telecom/id", UUID.randomUUID().toString());
        idsOfB.put("telecom/assetId", idsOfB.get("assets/id"));
        idsOfB.put("hospitality/id", UUID.randomUUID().toString());
        idsOfB.put("energy/id", UUID.randomUUID().toString());
        idsOfB.put("energy/inspectionId", UUID.randomUUID().toString());
        // the Retail pack: an outlet is a customer site (B's)
        idsOfB.put("retail/siteId", idsOfB.get("sites/id"));
        idsOfB.put("retail/id", UUID.randomUUID().toString());
        idsOfB.put("ngo/id", UUID.randomUUID().toString());
        idsOfB.put("ngo/assetId", UUID.randomUUID().toString());
        // the Rental pack: B's booking; returns and charges by a random id
        idsOfB.put("rental/bookingId", idsOfB.get("bookings/id"));
        idsOfB.put("rental/id", UUID.randomUUID().toString());
        idsOfB.put("education/id", UUID.randomUUID().toString());
        idsOfB.put("business/id", UUID.randomUUID().toString());
        idsOfB.put("business/assetId", idsOfB.get("assets/id"));
        // B's invoices are unknown to A; a sector code A has not enabled is not a line of A's subscription
        idsOfB.put("billing/id", UUID.randomUUID().toString());
        idsOfB.put("billing/sectorCode", "NOT_A_SECTOR");
        idsOfB.put("billing/reference", UUID.randomUUID().toString());
        idsOfB.put("construction/id", UUID.randomUUID().toString());
        // B's label template
        idsOfB.put("label-templates/id", api.post("/label-templates", tokenB, Map.of("name", "B template", "layout", "A4_3X8",
                "symbol", "QR", "lines", List.of("CODE"), "isDefault", true)).data().path("id").asString());
        // B's API key (B signed in just now, as creating a key needs)
        idsOfB.put("api-keys/id", api.post("/api-keys", tokenB, Map.of("name", "Bravo reporting", "roleCode", "VIEWER",
                "scopes", List.of("register:read"))).data().path("apiKey").path("id").asString());
        idsOfB.put("biological-groups/id", api.post("/biological-groups", tokenB, Map.of("code", "BR-FLOCK", "name", "Bravo flock",
                "kind", "POULTRY", "branchId", headB)).data().path("id").asString());
        // B's webhook endpoint, and the delivery of its test event
        String hookB = api.post("/webhook-endpoints", tokenB, Map.of("url", "https://hooks.bravo.example/pr",
                "events", List.of("asset.created"))).data().path("endpoint").path("id").asString();
        idsOfB.put("webhook-endpoints/id", hookB);
        idsOfB.put("webhook-deliveries/id", api.post("/webhook-endpoints/" + hookB + "/test", tokenB, Map.of()).data().path("id").asString());
        // B's developer docs share link (B signed in just now, as creating one needs); a share link's token is not an id
        idsOfB.put("developer/id", api.post("/developer/share-links", tokenB, Map.of("label", "Bravo contractor"))
                .data().path("link").path("id").asString());
        idsOfB.put("developer/token", "no-such-token");
        // a request about personal data logged by B, and a copy of B's Owner's own data (theirs alone, whatever the organisation)
        idsOfB.put("data-requests/id", api.post("/data-requests", tokenB, Map.of("requesterName", "Ama Mensah",
                "requesterContact", "ama@example.com", "type", "ACCESS", "details", "A copy of my records")).data().path("id").asString());
        idsOfB.put("me/id", api.post("/me/data-export", tokenB, Map.of()).data().path("id").asString());
        assertThat(secret).isNotBlank();
    }

    @Test
    void organisationACannotReachAnyIdOfOrganisationB() {
        String before = snapshotOfB();
        JsonNode paths = api.get("/v3/api-docs", null).body().path("paths");
        assertThat(paths.isObject()).isTrue();
        List<String> called = new ArrayList<>();
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, JsonNode> path : paths.properties()) {
            String template = path.getKey();
            // the platform console has its own sign-in and is not tenant data (PlatformConsoleTest covers it)
            // setup steps are named (phone, branches, ...), not ids: they act on the caller's own account and
            // organisation only (PhoneBackupAndSetupTest covers them)
            // the sector catalogue is global and public: its {code} is the same for every organisation
            // (SectorCatalogueTest covers the organisation's own sectors, categories and fields)
            // a report's {type} is a name (register, by-branch ...), not an id: each organisation gets its own report
            // the legal documents are global and public: {type} and {version} are the same for everyone
            if (!template.contains("{") || template.startsWith("/platform/") || template.startsWith("/setup/steps/")
                    || template.startsWith("/legal/")
                    || template.startsWith("/sectors/") || template.equals("/reports/{type}")) continue;
            for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
                String method = op.getKey().toUpperCase(Locale.ROOT);
                // a public page is addressed by its link's token, not an organisation's id: an unknown token is 404 on
                // GET; a POST of this test's placeholder body is refused as unreadable (400) before the token is read
                if (template.startsWith("/public/") && !"GET".equals(method)) continue;
                // a device's code blocks answer only to that device's own session (401 DEVICE_UNKNOWN for any member's
                // token, before an id is read): DELETE /devices/{id} is the member's and stays checked
                if (template.startsWith("/devices/{id}/code-blocks")) continue;
                String url = fill(template);
                Map<String, Object> body = Set.of("POST", "PUT", "PATCH", "DELETE").contains(method)
                        ? Map.of("version", 0, "code", Totp.code("JBSWY3DPEHPK3PXP", Totp.step(Instant.now())),
                        "roleCode", "VIEWER", "name", "Hijacked") : null;
                Response r = api.send(method, url, tokenA, body, null);
                if (r.status() != 404) wrong.add(method + " " + template + " -> " + r.status() + " " + r.error());
                called.add(method + " " + template);
            }
        }
        // every route that answered anything but 404, at once
        assertThat(wrong).as("routes that did not answer 404 for B's ids").isEmpty();
        assertThat(called).hasSizeGreaterThanOrEqualTo(10);
        assertThat(snapshotOfB()).isEqualTo(before);
    }

    /** The template with B's ids; fails when an id is not known (a new endpoint needs an entry in idsOfB). */
    private String fill(String template) {
        String first = template.split("/")[1];
        StringBuilder out = new StringBuilder();
        for (String part : template.split("/")) {
            if (part.isEmpty()) continue;
            if (part.startsWith("{")) {
                String name = part.substring(1, part.length() - 1);
                String id = idsOfB.get(first + "/" + name);
                assertThat(id).as("no id of organisation B for {" + name + "} in " + template).isNotNull();
                out.append('/').append(id);
            } else {
                out.append('/').append(part);
            }
        }
        return out.toString();
    }

    /** B's Owner uploads a one-row Education workbook and has it checked; the import job's id. */
    private String uploadImport(String token) {
        byte[] xlsx;
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var out = new java.io.ByteArrayOutputStream()) {
            var sheet = wb.createSheet("Assets");
            var keys = sheet.createRow(1);
            keys.createCell(0).setCellValue("category");
            keys.createCell(1).setCellValue("name");
            var row = sheet.createRow(2);
            row.createCell(0).setCellValue("STUDENT_FURNITURE");
            row.createCell(1).setCellValue("Imported desk");
            wb.write(out);
            xlsx = out.toByteArray();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        JsonNode ticket = api.post("/imports/upload-url", token, Map.of("size", xlsx.length)).data();
        try {
            int put = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(ticket.path("url").asString()))
                            .header("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                            .PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(xlsx)).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            assertThat(put).as("upload to the local store").isEqualTo(200);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return api.post("/imports", token, Map.of("sectorCode", "EDUCATION", "key", ticket.path("key").asString()))
                .data().path("id").asString();
    }

    /** B's Owner uploads and confirms a photo, left unattached (so only they see it); its id. */
    private String uploadPhoto(String token) {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 'I', 'H', 'D', 'R'};
        JsonNode ticket = api.post("/media/upload-url", token, Map.of("kind", "PHOTO", "contentType", "image/png", "size", png.length)).data();
        try {
            int put = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(ticket.path("url").asString()))
                            .header("Content-Type", "image/png").PUT(java.net.http.HttpRequest.BodyPublishers.ofByteArray(png)).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            assertThat(put).as("upload to the local store").isEqualTo(200);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return api.post("/media", token, Map.of("kind", "PHOTO", "key", ticket.path("key").asString())).data().path("id").asString();
    }

    /** What B sees of its own data. */
    private String snapshotOfB() {
        return String.join("\n",
                api.get("/branches?view=tree&includeClosed=true", tokenB).data().toString(),
                api.get("/locations?size=100", tokenB).data().path("pageResult").toString(),
                api.get("/media/unattached", tokenB).data().toString(),
                api.get("/saved-views", tokenB).data().toString(),
                api.get("/members?size=100", tokenB).data().path("pageResult").toString(),
                api.get("/invitations?pending=false&size=100", tokenB).data().path("pageResult").toString(),
                api.get("/organisation", tokenB).data().toString(),
                api.get("/categories", tokenB).data().toString(),
                api.get("/fields", tokenB).data().toString(),
                api.get("/assets?size=100", tokenB).data().path("pageResult").toString(),
                api.get("/imports", tokenB).data().toString(),
                api.get("/evidence-rules", tokenB).data().toString(),
                api.get("/assets/" + idsOfB.get("assets/id") + "/events", tokenB).data().toString(),
                api.get("/me/mfa", tokenB).data().toString(),
                // the entries people's requests wrote (the system's own, such as a delivery retry of B's notices
                // running meanwhile, are left out), so a difference names the one added
                usersEntries(api.get("/audit-log?size=200", tokenB).data().path("pageResult")),
                api.send("GET", "/auth/sessions", tokenB, null, refreshB).data().toString());
    }

    private static String usersEntries(JsonNode entries) {
        StringBuilder out = new StringBuilder();
        for (JsonNode e : entries) if (!"SYSTEM".equals(e.path("actorType").asString())) out.append(e).append(System.lineSeparator());
        return out.toString();
    }

    private Response owner(String name, String email) {
        return api.post("/auth/signup", null, Map.of("organisationName", name, "regionCode", "GA", "email", email, "password", PASSWORD));
    }

    private void verifyEmail(String email, String token) {
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendEmailVerification(eq(email), any(), code.capture(), anyString());
        api.post("/auth/email/verify", token, Map.of("code", code.getValue()));
    }
}
