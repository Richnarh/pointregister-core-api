package com.pointregister.demo.application;

import com.pointregister.notification.Mailer;
import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The demo data, made end to end on a fresh database (small volumes): every part is made and no step is refused, as a
 * person testing on a new machine would get it; then made again, as on the next start, adding nothing twice. The
 * services' rules move on with each feature, and the demo, which carries on past a refusal, would otherwise go quietly
 * empty (a work order started before it is assigned, a plan without its branch).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DemoSeedSmokeTest {
    private static String dbUrl;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        DemoReport.clear();
        String url = TestDatabases.create("asset_demo_seed");
        dbUrl = url;
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> TestDatabases.APP_USER);
        registry.add("spring.datasource.password", () -> TestDatabases.APP_PASSWORD);
        registry.add("spring.flyway.user", () -> TestDatabases.OWNER_USER);
        registry.add("spring.flyway.password", () -> TestDatabases.OWNER_PASSWORD);
        registry.add("platform.datasource.url", () -> url);
        registry.add("platform.datasource.username", () -> TestDatabases.PLATFORM_USER);
        registry.add("platform.datasource.password", () -> TestDatabases.PLATFORM_PASSWORD);
        registry.add("auth.refresh-cookie.secure", () -> "false");
        registry.add("storage.signing-key", () -> "test-signing-key-test-signing-key");
        // the demo, small: Ridgeview as built, each sector pack's pilot with a dozen assets, no load-test organisations
        registry.add("pointregister.demo.enabled", () -> "true");
        registry.add("pointregister.demo.ridgeview-extra-assets", () -> "0");
        registry.add("pointregister.demo.pack-pilot-assets", () -> "12");
        registry.add("pointregister.demo.load.organisations", () -> "0");
    }

    @MockitoBean(reset = MockReset.NONE)
    Mailer mailer;

    @Autowired
    DemoSeeder seeder;

    @Test
    @Order(1)
    void everyPartIsMadeAndNoStepIsRefused() throws SQLException {
        // made when the application started
        assertThat(DemoReport.problems()).as("the demo's refused steps and failed parts").isEmpty();
        Map<String, Long> made = counts();
        assertThat(made.get("organisations")).as("Ridgeview, the transfer partner and the sixteen pilots").isGreaterThanOrEqualTo(17);
        // each pack pilot's own features have their data
        assertThat(made.get("re_lease")).isPositive();
        assertThat(made.get("fleet_driver")).isPositive();
        assertThat(made.get("machine_part")).isPositive();
        assertThat(made.get("plan_asset_state")).isPositive();
        assertThat(made.get("downtime")).isPositive();
        assertThat(made.get("mining_component_fit")).isPositive();
        assertThat(made.get("licence_seat")).isPositive();
        assertThat(made.get("data_wipe")).isPositive();
        assertThat(made.get("ps_embossing_check")).isPositive();
        assertThat(made.get("approved boards")).as("the Public Sector pilot's approved board of survey").isPositive();
        assertThat(made.get("depreciated public assets")).as("the Public Sector pilot's books").isPositive();
        assertThat(made.get("land_hearing")).isPositive();
        assertThat(made.get("land_encroachment")).isPositive();
        assertThat(made.get("land_payment")).isPositive();
        assertThat(made.get("rel_letter")).isPositive();
        assertThat(made.get("rel_rental_payment")).isPositive();
        assertThat(made.get("rel_posting_item")).isPositive();
        assertThat(made.get("approved resolutions")).as("the Religious pilot's trustees' approved lease").isPositive();
        assertThat(made.get("harvested seasons")).as("the Agriculture pilot's harvests").isPositive();
        assertThat(made.get("machine bookings")).as("the Agriculture pilot's tasks booked on its machines").isPositive();
        assertThat(made.get("farm stock")).as("the Agriculture pilot's flocks and herds").isPositive();
        assertThat(made.get("rack_mount")).as("the Telecom pilot's racked equipment").isPositive();
        assertThat(made.get("customer equipment out")).as("the Telecom pilot's equipment at customers").isPositive();
        assertThat(made.get("customer equipment recovered")).as("the Telecom pilot's recovered equipment").isPositive();
        assertThat(made.get("eol_plan")).as("the Telecom pilot's end-of-life plans").isPositive();
        assertThat(made.get("htl_room")).as("the Hospitality pilot's guest rooms").isPositive();
        assertThat(made.get("room checklists")).as("the Hospitality pilot's room checklists").isPositive();
        assertThat(made.get("paid damage")).as("the Hospitality pilot's guests' damage paid").isPositive();
        assertThat(made.get("htl_stock_entry")).as("the Hospitality pilot's linen counts").isPositive();
        assertThat(made.get("rtl_outlet")).as("the Retail pilot's outlets").isPositive();
        assertThat(made.get("rtl_volume")).as("the Retail pilot's monthly cases").isPositive();
        assertThat(made.get("retail audits")).as("the Retail pilot's field audits").isPositive();
        assertThat(made.get("retail recoveries asked")).as("the Retail pilot's recoveries asked for").isPositive();
        assertThat(made.get("rnt_return")).as("the Rental pilot's return inspections").isPositive();
        assertThat(made.get("rnt_charge")).as("the Rental pilot's charges").isPositive();
        assertThat(made.get("paid rental charges")).as("the Rental pilot's paid charges").isPositive();
        assertThat(made.get("rental deposits taken")).as("the Rental pilot's charges taken from deposits").isPositive();
        assertThat(made.get("rental hires out")).as("the Rental pilot's hires out now").isPositive();
        assertThat(made.get("compliance_certificate")).as("the Energy pilot's certificates").isPositive();
        assertThat(made.get("renewed certificates")).as("the Energy pilot's renewals").isPositive();
        assertThat(made.get("hse_round")).as("the Energy pilot's HSE rounds").isPositive();
        assertThat(made.get("HSE inspections")).as("the Energy pilot's HSE inspections").isPositive();
        assertThat(made.get("hse_action")).as("the Energy pilot's corrective actions").isPositive();
        assertThat(made.get("donor")).as("the NGO pilot's donors").isPositive();
        assertThat(made.get("donor_grant")).as("the NGO pilot's grants").isPositive();
        assertThat(made.get("donor_grant_asset")).as("the NGO pilot's funded assets").isGreaterThan(40);
        assertThat(made.get("approved donor approvals")).as("the NGO pilot's approvals given").isPositive();
        assertThat(made.get("awaited donor approvals")).as("the NGO pilot's approvals awaited").isPositive();
        assertThat(made.get("completed handovers")).as("the NGO pilot's handovers done").isPositive();
        assertThat(made.get("draft handovers")).as("the NGO pilot's handovers in draft").isPositive();
        assertThat(made.get("lowbed moves")).as("the Mining pilot's moves between pits").isPositive();
        assertThat(made.get("edu_term")).as("the Education pilot's terms").isGreaterThanOrEqualTo(3);
        assertThat(made.get("edu_pupil")).as("the Education pilot's pupils").isGreaterThanOrEqualTo(120);
        assertThat(made.get("edu_loan")).as("the Education pilot's loans").isPositive();
        assertThat(made.get("edu_charge")).as("the Education pilot's charges").isPositive();
        assertThat(made.get("biz_request")).as("Ridgeview's equipment requests").isGreaterThan(20);
        assertThat(made.get("fulfilled requests")).as("Ridgeview's requests fulfilled from the store").isPositive();
        assertThat(made.get("biz_request_issue")).as("Ridgeview's assets issued on requests").isPositive();
        assertThat(made.get("biz_policy")).as("Ridgeview's insurance policies").isGreaterThanOrEqualTo(7);
        assertThat(made.get("renewed policies")).as("Ridgeview's policy renewals").isPositive();
        assertThat(made.get("biz_policy_asset")).as("Ridgeview's insured assets").isGreaterThan(20);
        assertThat(made.get("settled claims")).as("Ridgeview's settled claims").isPositive();
        assertThat(made.get("biz_claim")).as("Ridgeview's insurance claims").isGreaterThanOrEqualTo(6);
        assertThat(made.get("cleared leavers")).as("Ridgeview's cleared leavers").isPositive();
        assertThat(made.get("open clearances")).as("Ridgeview's open clearances").isPositive();
        assertThat(made.get("lost on clearance")).as("Ridgeview's assets lost by a leaver").isPositive();
        for (String t : new String[]{"con_project", "con_allocation", "con_hire", "con_plant_log", "con_statutory", "overdue off-hires", "failed examinations"}) {
            assertThat(made.get(t)).as("the Construction pilot's " + t).isPositive();
        }
        for (String t : new String[]{"succeeded payments", "failed payments", "bank transfers", "paystack_authorization", "webhook_event"}) {
            assertThat(made.get(t)).as("the billing pilots' " + t).isPositive();
        }
    }

    @Test
    @Order(2)
    void madeAgainItAddsNothingTwice() throws SQLException {
        Map<String, Long> before = counts();
        DemoReport.clear();
        seeder.seed();
        assertThat(DemoReport.problems()).as("the demo's refused steps and failed parts on the next start").isEmpty();
        assertThat(counts()).isEqualTo(before);
    }

    /** Rows of the tables the demo fills, read as the superuser (every organisation). */
    private static Map<String, Long> counts() throws SQLException {
        Map<String, Long> out = new LinkedHashMap<>();
        try (Connection c = TestDatabases.connectAsOwner(dbUrl); Statement s = c.createStatement()) {
            for (String table : new String[]{"organisations:organisation", "assets:asset", "work_order", "re_lease", "fleet_driver", "machine_part",
                    "plan_asset_state", "downtime", "meter_reading", "service_contract",
                    "mining_component_fit", "lowbed moves:movement WHERE reference LIKE 'LB-%'", "licence_seat", "data_wipe",
                    "ps_embossing_check", "approved boards:ps_board_survey WHERE status = 'APPROVED'",
                    "depreciated public assets:asset_book ab JOIN asset a ON a.id = ab.asset_id WHERE a.sector_code = 'PUBLIC_SECTOR' AND ab.accumulated > 0",
                    "land_hearing", "land_encroachment", "land_payment", "rel_letter", "rel_rental_payment", "rel_posting_item",
                    "approved resolutions:rel_resolution WHERE status = 'APPROVED'", "agr_season", "agr_season_task",
                    "harvested seasons:agr_season WHERE status = 'HARVESTED'", "machine bookings:agr_season_task WHERE booking_id IS NOT NULL",
                    "farm stock:bio_group WHERE sector_code = 'AGRICULTURE'", "rack_mount", "eol_plan",
                    "customer equipment out:cpe_install WHERE status IN ('INSTALLED', 'RECOVERY_DUE')",
                    "customer equipment recovered:cpe_install WHERE status = 'RECOVERED'", "htl_room", "htl_damage", "htl_stock_entry",
                    "room checklists:inspection WHERE context_type = 'HOSPITALITY_ROOM'", "paid damage:htl_damage WHERE status = 'PAID'", "compliance_certificate", "hse_round", "hse_action",
                    "renewed certificates:compliance_certificate WHERE replaced_by_id IS NOT NULL",
                    "HSE inspections:inspection WHERE kind = 'HSE' AND status = 'COMPLETED'", "rtl_outlet", "rtl_volume",
                    "retail audits:site_audit x JOIN customer_site s ON s.id = x.site_id WHERE s.sector_code = 'RETAIL'",
                    "retail recoveries asked:site_placement p JOIN customer_site s ON s.id = p.site_id WHERE s.sector_code = 'RETAIL' AND p.status = 'RECOVERY_REQUESTED'",
                    "rnt_return", "rnt_charge", "paid rental charges:rnt_charge WHERE status = 'PAID'", "rental deposits taken:rnt_charge WHERE status = 'DEDUCTED'",
                    "rental hires out:booking k WHERE k.status = 'CHECKED_OUT' AND EXISTS (SELECT 1 FROM rnt_return r WHERE r.organisation_id = k.organisation_id)",
                    "donor", "donor_grant", "donor_grant_asset",
                    "approved donor approvals:donor_approval WHERE status = 'APPROVED'", "awaited donor approvals:donor_approval WHERE status = 'REQUESTED'",
                    "completed handovers:project_handover WHERE status = 'COMPLETED'", "draft handovers:project_handover WHERE status = 'DRAFT'",
                    "edu_term", "edu_pupil", "edu_loan", "edu_charge",
                    "biz_request", "fulfilled requests:biz_request WHERE status = 'FULFILLED'", "biz_request_issue", "biz_policy",
                    "renewed policies:biz_policy WHERE renewed_from_id IS NOT NULL", "biz_policy_asset", "biz_claim",
                    "settled claims:biz_claim WHERE status = 'SETTLED'", "cleared leavers:biz_clearance WHERE status = 'CLEARED'",
                    "open clearances:biz_clearance WHERE status = 'OPEN'", "lost on clearance:biz_clearance_item WHERE outcome = 'LOST'",
                    "con_project", "con_allocation", "con_hire", "con_plant_log", "con_statutory",
                    "overdue off-hires:con_hire WHERE status = 'ON_HIRE' AND expected_off_hire_on < CURRENT_DATE",
                    "failed examinations:con_statutory WHERE result = 'FAIL'",
                    "succeeded payments:payment WHERE status = 'SUCCEEDED'", "failed payments:payment WHERE status = 'FAILED'",
                    "bank transfers:payment WHERE source = 'BANK_TRANSFER'", "paystack_authorization", "webhook_event"}) {
                String[] k = table.split(":");
                String name = k.length == 2 ? k[1] : k[0];
                try (ResultSet r = s.executeQuery("SELECT count(*) FROM " + name)) {
                    r.next();
                    out.put(k[0], r.getLong(1));
                }
            }
        }
        return out;
    }
}
