package com.pointregister.catalogue.application;

import com.pointregister.factory.CrudService;
import com.pointregister.utils.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * The sector features: what a sector's template switches on beyond its categories and fields (a fuel log for Fleet,
 * a parcel map for Land). An organisation has a feature while one of its sectors in use (on trial or active) lists it,
 * and the sector is released to it (live, or the organisation is on its pilot list). Modules ask
 * {@link #enabled(String)} before offering a sector's feature; the web app reads {@code GET /organisation/features}.
 */
@Service
@Transactional(readOnly = true)
public class SectorFeatures {
    /** Every feature a template may name: the validator refuses any other. */
    public static final Set<String> KNOWN = Set.of(
            // shared building blocks
            "MAP", "BOOKINGS", "INSPECTIONS", "BIOLOGICAL_ASSETS", "THIRD_PARTY_SITES",
            // Fleet and Transport
            "FUEL_LOG", "DRIVERS", "TRIP_LOG", "ACCIDENT_REPORTS", "TRACKER",
            // Real Estate and Facilities
            "PROPERTY_TREE", "TENANT_FAULTS", "DOCUMENT_VAULT",
            // Healthcare
            "UPTIME_BY_DEPARTMENT", "CALIBRATION", "VENDOR_SERVICE_LEVELS",
            // Manufacturing
            "CRITICALITY", "CYCLE_MAINTENANCE", "PARTS_BY_MACHINE",
            // Mining and Heavy Equipment
            "COMPONENT_LIFE", "SITE_TRANSFERS", "AVAILABILITY_REPORT",
            // Banking and Finance
            "IT_ASSETS", "LICENCES", "CISD_REPORT", "DATA_WIPE",
            // Public Sector
            "PFM_REGISTER", "GV_PLATES", "AUDIT_PACK", "BOARD_OF_SURVEY",
            // Land
            "LAND_PARCELS", "LEASES", "COURT_DATES", "ENCROACHMENT",
            // Religious Organisations
            "FAITH_TREE", "DONATIONS", "RENTALS", "CLERGY_POSTINGS", "TRUSTEE_APPROVALS",
            // Agriculture
            "SEASONAL_PLANS", "SHARED_EQUIPMENT",
            // Hospitality
            "ROOM_CHECKLISTS", "GUEST_DAMAGE", "PAR_STOCK",
            // Retail and Warehousing
            "OUTLET_ASSETS", "FIELD_AUDITS", "RECOVERY",
            // Rental and Events
            "RETURN_INSPECTION", "DAMAGE_CHARGES", "UTILISATION",
            // NGOs and Development
            "DONOR_GRANTS", "DONOR_REPORTS", "PROJECT_HANDOVER", "DONOR_APPROVED_DISPOSAL",
            // Energy, Oil and Gas
            "CERTIFICATES", "HSE_INSPECTIONS",
            // Education
            "PUPIL_LOANS", "TERM_RETURNS", "FUNDING_REPORT",
            // Construction and Contracting
            "PROJECT_PLANT", "PLANT_HIRE", "PLANT_LOGS", "STATUTORY_INSPECTIONS",
            // Telecom and ICT Infrastructure
            "RACK_POSITIONS", "CUSTOMER_EQUIPMENT", "END_OF_LIFE",
            // General Business
            "EQUIPMENT_REQUESTS", "INSURANCE", "LEAVER_CLEARANCE");

    private final CrudService cs;

    public SectorFeatures(CrudService cs) {
        this.cs = cs;
    }

    /** The signed-in organisation's features, from its sectors in use that are released to it. */
    public Set<String> mine() {
        return of(CurrentUser.organisationId());
    }

    /** Whether the signed-in organisation has this feature. */
    public boolean enabled(String feature) {
        return mine().contains(feature);
    }

    /** The organisation's features (bound to it: row-level security reads its own sectors and pilots only). */
    public Set<String> of(UUID organisationId) {
        List<String[]> rows = cs.sql("""
                        SELECT array_to_string(s.features, ',') AS features, s.release AS release,
                               EXISTS (SELECT 1 FROM sector_pilot p WHERE p.sector_code = s.code AND p.organisation_id = :org
                                       AND p.deleted_at IS NULL) AS pilot
                        FROM organisation_sector o JOIN sector s ON s.code = o.sector_code
                        WHERE o.organisation_id = :org AND o.deleted_at IS NULL AND o.status IN ('TRIAL', 'ACTIVE')""")
                .param("org", organisationId)
                .list(r -> new String[]{r.getString(0), r.getString(1), String.valueOf(r.get(2))});
        Set<String> out = new TreeSet<>();
        for (String[] r : rows) {
            boolean released = "LIVE".equals(r[1]) || "true".equals(r[2]);
            if (!released || r[0] == null || r[0].isBlank()) continue;
            out.addAll(Arrays.asList(r[0].split(",")));
        }
        return out;
    }
}
