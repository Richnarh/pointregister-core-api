package com.pointregister;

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

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/** The sector catalogue, enabling sectors, and the categories and fields an organisation gets from the templates. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SectorCatalogueTest {
    private static final String PASSWORD = "correct horse battery";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        String url = TestDatabases.create("asset_sectors");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> TestDatabases.APP_USER);
        registry.add("spring.datasource.password", () -> TestDatabases.APP_PASSWORD);
        registry.add("spring.flyway.user", () -> TestDatabases.OWNER_USER);
        registry.add("spring.flyway.password", () -> TestDatabases.OWNER_PASSWORD);
        registry.add("auth.refresh-cookie.secure", () -> "false");
    }

    @LocalServerPort
    int port;

    @MockitoBean(reset = MockReset.NONE)
    Mailer mailer;

    ApiClient api;
    String owner;
    String other;

    @BeforeAll
    void organisations() {
        api = new ApiClient(port);
        owner = signUp("Hill School", "head@hill.test");
        other = signUp("Rival Ltd", "boss@rival.test");
    }

    @Test
    @Order(1)
    void theCatalogueIsPublic() {
        Response list = api.get("/sectors", null);
        assertThat(list.status()).isEqualTo(200);
        assertThat(codes(list.data(), "code")).containsExactly("EDUCATION", "GENERAL_BUSINESS");
        JsonNode education = list.data().get(0);
        // no price set yet: null values are left out of responses
        assertThat(education.has("monthlyPrice")).isFalse();
        assertThat(education.path("currency").asString()).isEqualTo("GHS");
        assertThat(education.path("trialDays").asInt()).isEqualTo(30);
        assertThat(education.path("templateVersion").asInt()).isEqualTo(2);
        assertThat(education.path("categoryCount").asInt()).isEqualTo(20);
        assertThat(education.path("fieldCount").asInt()).isEqualTo(26);

        JsonNode detail = api.get("/sectors/education", null).data();
        JsonNode furniture = find(detail.path("categories"), "code", "FURNITURE");
        assertThat(codes(furniture.path("children"), "code")).containsExactly("STUDENT_FURNITURE", "STAFF_FURNITURE", "STORAGE");
        JsonNode serial = find(detail.path("fields"), "key", "serial_number");
        assertThat(serial.path("type").asString()).isEqualTo("TEXT");
        assertThat(serial.path("validation").path("maxLength").asInt()).isEqualTo(80);
        assertThat(codes(serial.path("categoryCodes"), null)).containsExactly("ICT", "LABORATORY", "MUSIC");
        assertThat(find(detail.path("fields"), "key", "funding_source").path("options").size()).isEqualTo(6);

        assertThat(api.get("/sectors/MINING", null).error()).isEqualTo("SECTOR_NOT_FOUND");

        // the price list is public too (the pricing page): the four tiers, the discount steps
        Response prices = api.get("/prices", null);
        assertThat(prices.status()).isEqualTo(200);
        assertThat(codes(prices.data().path("tiers"), "code")).containsExactly("FREE", "STARTER", "GROWTH", "ENTERPRISE");
        assertThat(prices.data().path("discountSteps").size()).isEqualTo(3);
    }

    @Test
    @Order(2)
    void aSectorIsEnabledWithItsTemplatesCategoriesAndFields() {
        assertThat(step(api.get("/setup/progress", owner).data()).path("done").asBoolean()).isFalse();
        assertThat(api.get("/organisation/sectors", owner).data()).isEmpty();
        assertThat(api.post("/organisation/sectors", owner, Map.of("sectorCodes", List.of("MINING"))).error()).isEqualTo("SECTOR_UNKNOWN");
        assertThat(api.post("/organisation/sectors", owner, Map.of("sectorCodes", List.of())).status()).isEqualTo(400);

        Response enabled = api.post("/organisation/sectors", owner, Map.of("sectorCodes", List.of("EDUCATION")));
        assertThat(enabled.status()).isEqualTo(201);
        JsonNode sector = enabled.data().get(0);
        assertThat(sector.path("sectorCode").asString()).isEqualTo("EDUCATION");
        assertThat(sector.path("name").asString()).isEqualTo("Education");
        assertThat(sector.path("status").asString()).isEqualTo("TRIAL");
        assertThat(sector.path("templateVersion").asInt()).isEqualTo(2);
        OffsetDateTime trialEnds = OffsetDateTime.parse(sector.path("trialEndsAt").asString());
        assertThat(trialEnds).isBetween(OffsetDateTime.now().plusDays(29), OffsetDateTime.now().plusDays(31));

        JsonNode tree = api.get("/categories?sector=EDUCATION", owner).data();
        assertThat(tree).hasSize(9);
        assertThat(count(tree)).isEqualTo(20);
        JsonNode ict = find(tree, "code", "ICT");
        assertThat(ict.path("templateCode").asString()).isEqualTo("ICT");
        assertThat(ict.path("depth").asInt()).isEqualTo(1);
        JsonNode computers = find(ict.path("children"), "code", "COMPUTERS");
        assertThat(computers.path("depth").asInt()).isEqualTo(2);
        assertThat(computers.path("parentId").asString()).isEqualTo(ict.path("id").asString());
        assertThat(api.get("/fields?sector=EDUCATION", owner).data()).hasSize(26);

        assertThat(step(api.get("/setup/progress", owner).data()).path("done").asBoolean()).isTrue();
        JsonNode audit = api.get("/audit-log?action=SECTOR_ENABLED", owner).data().path("pageResult");
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).path("changes").path("categories").asInt()).isEqualTo(20);
        assertThat(audit.get(0).path("changes").path("fields").asInt()).isEqualTo(26);
    }

    @Test
    @Order(3)
    void anAssetOfACategoryGetsTheSectorsFieldsAndThoseOfTheCategoriesAboveIt() {
        JsonNode tree = api.get("/categories?sector=EDUCATION", owner).data();
        String computers = find(find(tree, "code", "ICT").path("children"), "code", "COMPUTERS").path("id").asString();
        List<String> keys = codes(api.get("/fields?categoryId=" + computers, owner).data(), "key");
        // sector-wide, from ICT above it, and its own
        assertThat(keys).contains("funding_source", "donor_name", "serial_number", "brand", "warranty_expiry", "processor", "ram_gb");
        assertThat(keys).doesNotContain("material", "seats", "registration_number", "volumes");

        String desks = find(find(tree, "code", "FURNITURE").path("children"), "code", "STUDENT_FURNITURE").path("id").asString();
        assertThat(codes(api.get("/fields?categoryId=" + desks, owner).data(), "key"))
                .containsExactly("funding_source", "donor_name", "material", "seats");
        assertThat(api.get("/fields?sector=GENERAL_BUSINESS&categoryId=" + desks, owner).error()).isEqualTo("CATEGORY_NOT_FOUND");
    }

    @Test
    @Order(4)
    void aSectorIsEnabledOnceAndAFailedRequestEnablesNothing() {
        assertThat(api.post("/organisation/sectors", owner, Map.of("sectorCodes", List.of("EDUCATION"))).error())
                .isEqualTo("SECTOR_ALREADY_ENABLED");
        assertThat(api.post("/organisation/sectors", owner, Map.of("sectorCodes", List.of("GENERAL_BUSINESS", "EDUCATION"))).error())
                .isEqualTo("SECTOR_ALREADY_ENABLED");
        assertThat(codes(api.get("/organisation/sectors", owner).data(), "sectorCode")).containsExactly("EDUCATION");

        Response both = api.post("/organisation/sectors", owner, Map.of("sectorCodes", List.of("general_business")));
        assertThat(both.status()).isEqualTo(201);
        assertThat(codes(both.data(), "sectorCode")).containsExactly("EDUCATION", "GENERAL_BUSINESS");
        // both sectors have a FURNITURE category: codes are per sector, tree labels per organisation
        assertThat(api.get("/categories", owner).data()).hasSize(9 + 7);
        assertThat(api.get("/fields", owner).data()).hasSize(26 + 18);
    }

    @Test
    @Order(5)
    void twoRequestsAtOnceEnableASectorOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> enable = () -> api.post("/organisation/sectors", other, Map.of("sectorCodes", List.of("GENERAL_BUSINESS"))).status();
            List<Future<Integer>> results = pool.invokeAll(List.of(enable, enable));
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : results) statuses.add(f.get(60, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count(api.get("/categories", other).data())).isEqualTo(13);
        assertThat(api.get("/fields", other).data()).hasSize(18);
    }

    @Test
    @Order(6)
    void anotherOrganisationsCategoriesStayOutOfReach() {
        String ownCategory = api.get("/categories?sector=GENERAL_BUSINESS", owner).data().get(0).path("id").asString();
        assertThat(api.get("/fields?categoryId=" + ownCategory, other).error()).isEqualTo("CATEGORY_NOT_FOUND");
        Set<String> otherIds = new HashSet<>(ids(api.get("/categories", other).data()));
        assertThat(ids(api.get("/categories", owner).data())).doesNotContainAnyElementsOf(otherIds);
    }

    @Test
    @Order(7)
    void onlyOwnersAndAdminsEnableSectors() {
        String head = api.get("/me", owner).data().path("homeBranch").path("id").asString();
        verifyEmail("head@hill.test", owner);
        assertThat(api.post("/invitations", owner, Map.of("email", "teacher@hill.test", "roleCode", "VIEWER", "homeBranchId", head))
                .status()).isEqualTo(201);
        ArgumentCaptor<String> link = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendInvitation(eq("teacher@hill.test"), anyString(), anyString(), anyString(), link.capture());
        String viewer = api.post("/invitations/accept", null, Map.of("token", link.getValue(), "password", PASSWORD))
                .data().path("accessToken").asString();

        assertThat(api.get("/categories", viewer).status()).isEqualTo(200);
        assertThat(api.get("/organisation/sectors", viewer).data()).hasSize(2);
        assertThat(api.post("/organisation/sectors", viewer, Map.of("sectorCodes", List.of("EDUCATION"))).status()).isEqualTo(403);
        // the sector step belongs to whoever can enable sectors
        assertThat(api.get("/setup/progress", viewer).data().path("steps").valueStream()
                .map(s -> s.path("key").asString())).doesNotContain("sectors");
    }

    private String signUp(String name, String email) {
        return api.post("/auth/signup", null, Map.of("organisationName", name, "regionCode", "GA", "email", email, "password", PASSWORD))
                .data().path("accessToken").asString();
    }

    private void verifyEmail(String email, String token) {
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendEmailVerification(eq(email), any(), code.capture(), anyString());
        api.post("/auth/email/verify", token, Map.of("code", code.getValue()));
    }

    private static JsonNode step(JsonNode progress) {
        return progress.path("steps").valueStream().filter(s -> s.path("key").asString().equals("sectors")).findFirst().orElseThrow();
    }

    private static JsonNode find(JsonNode list, String field, String value) {
        return list.valueStream().filter(n -> n.path(field).asString().equals(value)).findFirst()
                .orElseThrow(() -> new AssertionError("no " + field + "=" + value + " in " + list));
    }

    private static List<String> codes(JsonNode list, String field) {
        return list.valueStream().map(n -> field == null ? n.asString() : n.path(field).asString()).toList();
    }

    /** Nodes in the tree, children included. */
    private static int count(JsonNode tree) {
        int n = 0;
        for (JsonNode node : tree) n += 1 + count(node.path("children"));
        return n;
    }

    private static List<String> ids(JsonNode tree) {
        List<String> out = new ArrayList<>();
        for (JsonNode node : tree) {
            out.add(node.path("id").asString());
            out.addAll(ids(node.path("children")));
        }
        return out;
    }
}
