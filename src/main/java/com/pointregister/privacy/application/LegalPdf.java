package com.pointregister.privacy.application;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * A legal document as an A4 PDF, from the same markdown the pages show: headings, paragraphs, bullet lists and quoted
 * notes. Inline marks (bold, links, anchors) are dropped to plain text. Pure: no database.
 */
public final class LegalPdf {
    private LegalPdf() {
    }

    private static final float MARGIN = 56;
    private static final float WIDTH = PDRectangle.A4.getWidth() - 2 * MARGIN;

    enum Kind { H1, H2, H3, PARAGRAPH, BULLET, NOTE, GAP }

    record Block(Kind kind, String text) {
    }

    /** The blocks of the markdown, in order (the subset the legal documents use). */
    static List<Block> parse(String markdown) {
        List<Block> blocks = new ArrayList<>();
        StringBuilder para = new StringBuilder();
        for (String raw : (markdown == null ? "" : markdown).replace("\r", "").split("\n")) {
            String line = raw.strip();
            Kind kind = null;
            String text = line;
            if (line.startsWith("### ")) { kind = Kind.H3; text = line.substring(4); }
            else if (line.startsWith("## ")) { kind = Kind.H2; text = line.substring(3); }
            else if (line.startsWith("# ")) { kind = Kind.H1; text = line.substring(2); }
            else if (line.startsWith("- ") || line.startsWith("* ")) { kind = Kind.BULLET; text = line.substring(2); }
            else if (line.startsWith(">")) { kind = Kind.NOTE; text = line.substring(1).strip(); }
            if (kind != null || line.isEmpty()) {
                if (!para.isEmpty()) {
                    blocks.add(new Block(Kind.PARAGRAPH, inline(para.toString())));
                    para.setLength(0);
                }
                if (kind != null) blocks.add(new Block(kind, inline(text)));
                else if (!blocks.isEmpty() && blocks.getLast().kind() != Kind.GAP) blocks.add(new Block(Kind.GAP, ""));
            } else {
                if (!para.isEmpty()) para.append(' ');
                para.append(line);
            }
        }
        if (!para.isEmpty()) blocks.add(new Block(Kind.PARAGRAPH, inline(para.toString())));
        return blocks;
    }

    /** Plain text of a line: **bold** and _em_ unmarked (blanks ___ kept), [text](url) as text, {#anchor} dropped. */
    static String inline(String s) {
        return s.replaceAll("\\s*\\{#[A-Za-z0-9_-]+}", "")
                .replaceAll("\\[([^\\]]+)]\\([^)]*\\)", "$1")
                .replace("**", "")
                // _emphasis_ only: the ___ blanks of a draft stay as they are
                .replaceAll("(?<![A-Za-z0-9_])_([^_\\s][^_]*?)_(?![A-Za-z0-9_])", "$1")
                .strip();
    }

    public static byte[] render(String title, String version, LocalDate effectiveAt, String markdown) {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDType1Font regular = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
            PDType1Font italic = new PDType1Font(Standard14Fonts.FontName.HELVETICA_OBLIQUE);
            PDDocumentInformation info = new PDDocumentInformation();
            info.setTitle("Point Register: " + title + " (" + version + ")");
            info.setAuthor("Point Register");
            doc.setDocumentInformation(info);

            Writer w = new Writer(doc);
            w.line(bold, 9, "Point Register", 0, 14);
            w.line(regular, 9, "Version " + version + ", effective from " + effectiveAt, 0, 22);
            for (Block b : parse(markdown)) {
                switch (b.kind()) {
                    case H1 -> w.wrap(bold, 18, b.text(), 0, 24, 8);
                    case H2 -> w.wrap(bold, 13, b.text(), 0, 18, 10);
                    case H3 -> w.wrap(bold, 11, b.text(), 0, 15, 8);
                    case PARAGRAPH -> w.wrap(regular, 10, b.text(), 0, 14, 0);
                    case BULLET -> w.bullet(regular, 10, b.text());
                    case NOTE -> w.wrap(italic, 10, b.text(), 10, 14, 0);
                    case GAP -> w.gap(6);
                }
            }
            w.close();
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Lays text down the pages, starting a new page when one is full. */
    private static final class Writer {
        private final PDDocument doc;
        private PDPageContentStream cs;
        private float y;

        Writer(PDDocument doc) throws IOException {
            this.doc = doc;
            newPage();
        }

        private void newPage() throws IOException {
            if (cs != null) cs.close();
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            cs = new PDPageContentStream(doc, page);
            y = PDRectangle.A4.getHeight() - MARGIN;
        }

        void gap(float h) {
            y -= h;
        }

        void line(PDType1Font font, float size, String text, float indent, float leading) throws IOException {
            if (y - leading < MARGIN) newPage();
            y -= leading;
            cs.beginText();
            cs.setFont(font, size);
            cs.newLineAtOffset(MARGIN + indent, y);
            cs.showText(encodable(font, text));
            cs.endText();
        }

        void wrap(PDType1Font font, float size, String text, float indent, float leading, float before) throws IOException {
            y -= before;
            for (String l : lines(font, size, encodable(font, text), WIDTH - indent)) line(font, size, l, indent, leading);
        }

        void bullet(PDType1Font font, float size, String text) throws IOException {
            List<String> ls = lines(font, size, encodable(font, text), WIDTH - 14);
            for (int i = 0; i < ls.size(); i++) {
                if (i == 0) {
                    if (y - 14 < MARGIN) newPage();
                    cs.beginText();
                    cs.setFont(font, size);
                    cs.newLineAtOffset(MARGIN + 2, y - 14);
                    cs.showText("-");
                    cs.endText();
                }
                line(font, size, ls.get(i), 14, 14);
            }
        }

        void close() throws IOException {
            cs.close();
        }
    }

    static List<String> lines(PDType1Font font, float size, String text, float width) throws IOException {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String word : text.split(" +")) {
            String trial = current.isEmpty() ? word : current + " " + word;
            if (font.getStringWidth(trial) / 1000 * size <= width || current.isEmpty()) {
                current.setLength(0);
                current.append(trial);
            } else {
                out.add(current.toString());
                current.setLength(0);
                current.append(word);
            }
        }
        if (!current.isEmpty()) out.add(current.toString());
        return out;
    }

    /** The text with any character the standard font cannot draw replaced (curly quotes and dashes become plain ones). */
    static String encodable(PDType1Font font, String text) {
        String s = text.replace('‘', '\'').replace('’', '\'').replace('“', '"').replace('”', '"')
                .replace('–', '-').replace('—', '-').replace(' ', ' ');
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            String ch = new String(Character.toChars(cp));
            try {
                font.encode(ch);
                sb.append(ch);
            } catch (IOException | IllegalArgumentException e) {
                sb.append('?');
            }
        });
        return sb.toString();
    }
}
