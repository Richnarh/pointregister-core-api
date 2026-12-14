package com.pointregister.privacy.application;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class LegalPdfTest {
    static final String MD = """
            # Terms of Service {#top}

            > **Draft for legal review.** Blanks: ___

            ## 1. Who we are

            Point Register is run by **___**. See the [Privacy Policy](/legal/privacy).
            Text continues on the next line.

            - Hosting: ___
            - Email: Resend — “quoted” ₵ cedi
            """;

    @Test
    void theMarkdownBecomesBlocks() {
        var blocks = LegalPdf.parse(MD);
        assertThat(blocks.getFirst()).isEqualTo(new LegalPdf.Block(LegalPdf.Kind.H1, "Terms of Service"));
        assertThat(blocks).contains(new LegalPdf.Block(LegalPdf.Kind.NOTE, "Draft for legal review. Blanks: ___"),
                new LegalPdf.Block(LegalPdf.Kind.PARAGRAPH, "Point Register is run by ___. See the Privacy Policy. Text continues on the next line."),
                new LegalPdf.Block(LegalPdf.Kind.BULLET, "Hosting: ___"));
        assertThat(LegalPdf.inline("an _emphasis_ and a ___ blank")).isEqualTo("an emphasis and a ___ blank");
    }

    @Test
    void itRendersAReadablePdfEvenWithCharactersTheFontLacks() throws Exception {
        byte[] pdf = LegalPdf.render("Terms of Service", "0.1-draft", LocalDate.of(2026, 12, 14), MD + "\n" + "Long paragraph. ".repeat(800));
        assertThat(new String(pdf, 0, 5)).isEqualTo("%PDF-");
        try (var doc = Loader.loadPDF(pdf)) {
            assertThat(doc.getNumberOfPages()).isGreaterThan(1);
            String text = new PDFTextStripper().getText(doc);
            assertThat(text).contains("Version 0.1-draft, effective from 2026-12-14", "1. Who we are", "Resend - \"quoted\" ? cedi");
        }
    }

    @Test
    void unencodableCharactersAreReplaced() {
        var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        assertThat(LegalPdf.encodable(font, "a’b ₵ 中")).isEqualTo("a'b ? ?");
    }
}
