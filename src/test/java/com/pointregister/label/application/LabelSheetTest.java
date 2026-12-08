package com.pointregister.label.application;

import com.pointregister.label.application.LabelSheet.Label;
import com.pointregister.label.application.LabelSheet.Layout;
import com.pointregister.label.application.LabelSheet.Symbol;
import com.google.zxing.common.BitMatrix;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The PDF itself: pages, sizes, what each label says. No Spring. */
class LabelSheetTest {
    private static final float MM = 72f / 25.4f;

    private static List<Label> labels(int n) {
        List<Label> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            String code = "DESK-%05d".formatted(i);
            list.add(new Label(code, "Student desk " + i, "Head office - Furniture", "Hill School",
                    "https://app.example.com/scan/" + code + "?o=ORG-ABC123"));
        }
        return list;
    }

    private static PDDocument load(byte[] pdf) throws IOException {
        return Loader.loadPDF(pdf);
    }

    @Test
    void a4SheetsHoldTwentyFourOrFourteenLabels() throws IOException {
        try (PDDocument pdf = load(LabelSheet.render(labels(30), Layout.A4_3X8, Symbol.QR, 0))) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(2);
            assertThat(pdf.getPage(0).getMediaBox().getWidth()).isCloseTo(210 * MM, org.assertj.core.data.Offset.offset(0.5f));
            assertThat(pdf.getPage(0).getMediaBox().getHeight()).isCloseTo(297 * MM, org.assertj.core.data.Offset.offset(0.5f));
            String text = new PDFTextStripper().getText(pdf);
            assertThat(text).contains("DESK-00001", "DESK-00030", "Student desk 7", "Hill School", "Head office - Furniture");
        }
        try (PDDocument pdf = load(LabelSheet.render(labels(15), Layout.A4_2X7, Symbol.CODE128, 0))) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(2);
        }
    }

    @Test
    void usedPositionsOnTheFirstSheetAreSkipped() throws IOException {
        // 20 used + 30 labels = 50 positions = 3 sheets of 24
        try (PDDocument pdf = load(LabelSheet.render(labels(30), Layout.A4_3X8, Symbol.QR, 20))) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(3);
        }
        // thermal rolls have no sheet to skip into
        try (PDDocument pdf = load(LabelSheet.render(labels(3), Layout.THERMAL_50X25, Symbol.QR, 5))) {
            assertThat(pdf.getNumberOfPages()).isEqualTo(3);
            assertThat(pdf.getPage(0).getMediaBox().getWidth()).isCloseTo(50 * MM, org.assertj.core.data.Offset.offset(0.5f));
            assertThat(pdf.getPage(0).getMediaBox().getHeight()).isCloseTo(25 * MM, org.assertj.core.data.Offset.offset(0.5f));
        }
    }

    @Test
    void everyLayoutAndSymbolRenders() throws IOException {
        for (Layout layout : Layout.values()) {
            for (Symbol symbol : Symbol.values()) {
                try (PDDocument pdf = load(LabelSheet.render(labels(2), layout, symbol, 0))) {
                    assertThat(new PDFTextStripper().getText(pdf)).as(layout + " " + symbol).contains("DESK-00002");
                }
            }
        }
        assertThatThrownBy(() -> LabelSheet.render(List.of(), Layout.A4_3X8, Symbol.QR, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theSymbolsHoldThePayloadAndTheCode() {
        BitMatrix qr = LabelSheet.qr("https://app.example.com/scan/DESK-00001?o=ORG-ABC123");
        assertThat(qr.getWidth()).isEqualTo(qr.getHeight()).isGreaterThanOrEqualTo(21);
        BitMatrix bars = LabelSheet.code128("DESK-00001");
        assertThat(bars.getHeight()).isEqualTo(1);
        // Code 128: quiet zone off, so the first and last modules are bars
        assertThat(bars.get(0, 0)).isTrue();
        assertThat(bars.get(bars.getWidth() - 1, 0)).isTrue();
    }

    @Test
    void barcodeDensityDependsOnTheCodeAndTheLabel() {
        // short codes leave bars wide enough to scan; long ones on small labels do not
        assertThat(LabelSheet.code128ModuleMm("DESK-00042", Layout.THERMAL_50X25)).isGreaterThan(LabelSheet.minModuleMm(Layout.THERMAL_50X25));
        assertThat(LabelSheet.code128ModuleMm("X".repeat(60), Layout.THERMAL_50X25)).isLessThan(LabelSheet.minModuleMm(Layout.THERMAL_50X25));
        assertThat(LabelSheet.code128ModuleMm("X".repeat(30), Layout.A4_2X7))
                .isGreaterThan(LabelSheet.code128ModuleMm("X".repeat(30), Layout.A4_3X8));
        assertThat(LabelSheet.minModuleMm(Layout.THERMAL_62X29)).isGreaterThan(LabelSheet.minModuleMm(Layout.A4_3X8));
    }

    @Test
    void thermalModulesAreWholePrintHeadDots() {
        double dot = 25.4 / 203;
        // 2.6 dots would print as 2 or 3: it becomes 2 on thermal, and stays as it is on A4
        assertThat(LabelSheet.snapMm(2.6 * dot, true)).isCloseTo(2 * dot, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(LabelSheet.snapMm(3 * dot, true)).isCloseTo(3 * dot, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(LabelSheet.snapMm(2.6 * dot, false)).isEqualTo(2.6 * dot);
        // a short code on a 50 mm thermal label: a whole number of dots, at least the two a scanner needs
        double module = LabelSheet.code128ModuleMm("DESK-00042", Layout.THERMAL_50X25);
        assertThat(module / dot).isCloseTo(Math.rint(module / dot), org.assertj.core.data.Offset.offset(1e-6));
        assertThat(module).isGreaterThanOrEqualTo(LabelSheet.MIN_MODULE_THERMAL);
    }

    @Test
    void documentsRenderedAtOnceDoNotShareFonts() throws Exception {
        // PDFBox fonts cache widths in plain maps: each document has its own, so concurrent requests cannot clash
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<byte[]>> runs = new ArrayList<>();
            for (int i = 0; i < 16; i++) runs.add(pool.submit(() -> LabelSheet.render(labels(48), Layout.A4_3X8, Symbol.QR, 0)));
            for (var run : runs) {
                try (PDDocument pdf = load(run.get())) {
                    assertThat(pdf.getNumberOfPages()).isEqualTo(2);
                    assertThat(new PDFTextStripper().getText(pdf)).contains("DESK-00048");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aLongCodeShrinksRatherThanBeingCut() throws IOException {
        String code = "STUDENT_FURNITURE-00042";
        List<Label> one = List.of(new Label(code, "Desk", "", "Hill School", "https://app.example.com/scan/" + code));
        try (PDDocument pdf = load(LabelSheet.render(one, Layout.THERMAL_50X25, Symbol.QR, 0))) {
            assertThat(new PDFTextStripper().getText(pdf)).contains(code).doesNotContain(code.substring(0, 10) + "...");
        }
        PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
        assertThat(LabelSheet.shrinkToFit(bold, 10, 5, "DESK-1", 200)).isEqualTo(10);
        float smaller = LabelSheet.shrinkToFit(bold, 10, 5, code, 80);
        assertThat(smaller).isLessThan(10).isGreaterThanOrEqualTo(5);
        assertThat(bold.getStringWidth(code) / 1000 * smaller).isLessThanOrEqualTo(80.01f);
    }

    @Test
    void textOutsideTheStandardFontsBecomesQuestionMarks() throws IOException {
        PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        assertThat(LabelSheet.printable(font, "Café Ɔdɔ desk")).isEqualTo("Café ?d? desk");
        assertThat(LabelSheet.printable(font, "a‮b\u0007c")).isEqualTo("abc");
        assertThat(LabelSheet.printable(font, null)).isEmpty();
        // and long text is cut to fit
        String cut = LabelSheet.fit(font, 10, "A very long asset name that cannot fit on a small label", 60);
        assertThat(cut).endsWith("...").hasSizeLessThan(30);
        assertThat(font.getStringWidth(cut) / 1000 * 10).isLessThanOrEqualTo(60);
        assertThat(LabelSheet.fit(font, 10, "Desk", 60)).isEqualTo("Desk");
        // a non-Latin name still renders a PDF
        List<Label> one = List.of(new Label("D-1", "Ɔpɛn shelf", "", "Ɛkɔ School", "https://app.example.com/scan/D-1"));
        assertThat(LabelSheet.render(one, Layout.A4_3X8, Symbol.QR, 0)).isNotEmpty();
    }
}
