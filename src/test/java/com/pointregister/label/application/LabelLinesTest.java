package com.pointregister.label.application;

import com.pointregister.label.domain.LabelTemplate;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A label template's lines: the checks and what each prints. No Spring, no database. */
class LabelLinesTest {

    @Test
    void aTemplatesLinesAreCheckedAndStoredInOneSpelling() {
        assertThat(LabelLines.check(List.of(" name", "code", "FIELD:Serial_Number"), Set.of("serial_number")))
                .containsExactly("NAME", "CODE", "field:serial_number");
        for (List<String> bad : List.of(List.<String>of(), List.of("NAME"), List.of("CODE", "CODE"), List.of("CODE", "PRICE"),
                List.of("CODE", "field:colour"), List.of("CODE", "NAME", "BRANCH", "LOCATION", "SECTOR"), Arrays.asList("CODE", null))) {
            assertThatThrownBy(() -> LabelLines.check(bad, Set.of("serial_number")))
                    .as(String.valueOf(bad)).hasFieldOrPropertyWithValue("details", "LINES_INVALID");
        }
    }

    @Test
    void eachLinePrintsItsPartOfTheAsset() {
        var attributes = JsonNodeFactory.instance.objectNode().put("serial_number", "SN-778").put("insured", true);
        attributes.putArray("colours").add("Red").add("Blue");
        LabelLines.Source a = new LabelLines.Source("DSK-1", "Desk", "Hill School", "Head office", "Furniture", "Room 4", "TAG-9",
                "EDUCATION", attributes, Map.of("serial_number", "Serial number"));
        List<LabelSheet.Line> lines = LabelLines.render(List.of("ORGANISATION", "NAME", "CODE", "BRANCH_CATEGORY"), a);
        assertThat(lines).extracting(LabelSheet.Line::text).containsExactly("Hill School", "Desk", "DSK-1", "Head office - Furniture");
        assertThat(lines).extracting(LabelSheet.Line::style)
                .containsExactly(LabelLines.Style.SMALL, LabelLines.Style.NAME, LabelLines.Style.CODE, LabelLines.Style.SMALL);
        assertThat(LabelLines.text("LOCATION", a)).isEqualTo("Room 4");
        assertThat(LabelLines.text("TAG_CODE", a)).isEqualTo("TAG-9");
        assertThat(LabelLines.text("field:serial_number", a)).isEqualTo("Serial number: SN-778");
        // a field without a known label prints its key; lists and yes/no as people read them; nothing for no value
        assertThat(LabelLines.text("field:insured", a)).isEqualTo("insured: Yes");
        assertThat(LabelLines.text("field:colours", a)).isEqualTo("colours: Red, Blue");
        assertThat(LabelLines.text("field:missing", a)).isEmpty();
        assertThat(LabelLines.text("LOCATION", new LabelLines.Source("D", "x", null, null, null, null, null, null, null, null))).isEmpty();
    }

    @Test
    void aTemplatesNameAndVersionAreChecked() {
        assertThat(LabelTemplateService.name("  Thermal with logo ")).isEqualTo("Thermal with logo");
        assertThatThrownBy(() -> LabelTemplateService.name(" ")).hasFieldOrPropertyWithValue("details", "NAME_REQUIRED");
        assertThatThrownBy(() -> LabelTemplateService.name("x".repeat(61))).hasFieldOrPropertyWithValue("details", "NAME_TOO_LONG");
        LabelTemplate t = new LabelTemplate();
        assertThatThrownBy(() -> LabelTemplateService.requireVersion(t, null)).hasFieldOrPropertyWithValue("details", "VERSION_REQUIRED");
        assertThatThrownBy(() -> LabelTemplateService.requireVersion(t, t.getVersion() + 1))
                .hasFieldOrPropertyWithValue("details", "VERSION_CONFLICT");
    }

    @Test
    void fewerLinesAndALogoStillMakeALabel() throws Exception {
        List<LabelSheet.Label> one = List.of(new LabelSheet.Label("DSK-1", "https://app.example.com/scan/DSK-1",
                List.of(new LabelSheet.Line("DSK-1", LabelLines.Style.CODE), new LabelSheet.Line("Room 4", LabelLines.Style.SMALL))));
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(60, 20, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", png);
        for (LabelSheet.Layout layout : LabelSheet.Layout.values()) {
            for (LabelSheet.Symbol symbol : LabelSheet.Symbol.values()) {
                byte[] pdf = LabelSheet.render(one, layout, symbol, 0, png.toByteArray());
                try (var doc = org.apache.pdfbox.Loader.loadPDF(pdf)) {
                    assertThat(new org.apache.pdfbox.text.PDFTextStripper().getText(doc)).contains("DSK-1", "Room 4");
                }
            }
        }
        // bytes that are no image leave the logo out rather than failing the print
        assertThat(LabelSheet.render(one, LabelSheet.Layout.A4_3X8, LabelSheet.Symbol.QR, 0, new byte[]{1, 2, 3})).isNotEmpty();
    }
}
