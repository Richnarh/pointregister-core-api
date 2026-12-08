package com.pointregister.demo.application;

import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Label templates of the demo (V90), for Ridgeview:
 * <ul>
 *     <li>"Asset sheet" (default): 24 QR labels on A4 with the standard lines;</li>
 *     <li>"Thermal with logo": 62 x 29 mm QR labels with the logo, the code, the name and the location;</li>
 *     <li>"Barcode with serial": 14 Code 128 labels on A4 with the name, the code and the serial number (the line is
 *     left out when no sector of the organisation has a serial_number field).</li>
 * </ul>
 * Once (an organisation with templates is left as it is).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoLabels {
    private final DemoOrganisations orgs;
    private final CrudService cs;

    DemoLabels(DemoOrganisations orgs, CrudService cs) {
        this.orgs = orgs;
        this.cs = cs;
    }

    void ridgeview(DemoContext d) {
        if (orgs.has(d, "label_template")) return;
        orgs.inOrganisation(d, () -> {
            boolean serial = Boolean.TRUE.equals(cs.sql("""
                            SELECT count(*) > 0 FROM field_definition WHERE organisation_id = :org AND field_key = 'serial_number'
                            AND deleted_at IS NULL""").param("org", d.org).scalar(Boolean.class));
            OffsetDateTime at = AppTime.now().minusDays(40);
            add(d, "Asset sheet", "A4_3X8", "QR", false, List.of("ORGANISATION", "NAME", "CODE", "BRANCH_CATEGORY"), true, at);
            add(d, "Thermal with logo", "THERMAL_62X29", "QR", true, List.of("CODE", "NAME", "LOCATION"), false, at.plusDays(2));
            List<String> barcode = new ArrayList<>(List.of("NAME", "CODE"));
            if (serial) barcode.add("field:serial_number");
            add(d, "Barcode with serial", "A4_2X7", "CODE128", false, barcode, false, at.plusDays(9));
            return null;
        });
    }

    private void add(DemoContext d, String name, String layout, String symbol, boolean logo, List<String> lines, boolean isDefault,
                     OffsetDateTime at) {
        cs.sql("""
                        INSERT INTO label_template (id, organisation_id, name, layout, symbol, show_logo, lines, is_default, created_at, created_by)
                        VALUES (:id, :org, :name, :layout, :symbol, :logo, CAST(:lines AS text[]), :isDefault, :at, :by)""")
                .param("id", JavaUtils.genId()).param("org", d.org).param("name", name).param("layout", layout).param("symbol", symbol)
                .param("logo", logo).param("lines", "{" + String.join(",", lines) + "}").param("isDefault", isDefault)
                .param("at", at).param("by", d.email("owner")).update();
    }
}
