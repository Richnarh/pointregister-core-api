package com.pointregister.asset.application;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;

/**
 * The import workbook (.xlsx). Its first sheet, "Assets", has two header rows: the column names people read (row 1)
 * and the column keys the import reads (row 2: {@code category}, {@code name}, ..., {@code f.serial_number}); data
 * starts on row 3. Further sheets list the categories, fields and branches to choose from. Pure: no database.
 */
public final class ImportSheet {
    public static final String ASSETS = "Assets";
    /** The spreadsheet row of the first data row (1-based, as Excel shows it). */
    public static final int FIRST_DATA_ROW = 3;

    private ImportSheet() {
    }

    /** One column of the template: its key, the name people read, whether it must be filled, and a short hint. */
    public record Column(String key, String label, boolean required, String hint, List<String> options) {
    }

    /** One data row: its spreadsheet number and its non-empty cells by column key (text, Double, Boolean or LocalDate). */
    public record Row(int number, Map<String, Object> values) {
    }

    /** What was read: the column keys in order, the data rows, and what is wrong with the file as a whole. */
    public record Parsed(List<String> keys, List<Row> rows, List<String> fileErrors) {
    }

    /** A help sheet: a title row and plain rows. */
    public record Help(String name, List<String> header, List<List<String>> rows) {
    }

    /** Builds the template: the Assets sheet with these columns (lists offered where a column has options) and the help sheets. */
    public static byte[] template(List<Column> columns, List<Help> help) {
        return template(columns, help, List.of());
    }

    /**
     * The same with rows already filled in (an update sheet: the assets as they are), each a list of text values in
     * column order; null or empty leaves a cell blank.
     */
    public static byte[] template(List<Column> columns, List<Help> help, List<List<String>> data) {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet(ASSETS);
            CellStyle bold = wb.createCellStyle();
            Font font = wb.createFont();
            font.setBold(true);
            bold.setFont(font);
            bold.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            bold.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            CellStyle grey = wb.createCellStyle();
            Font small = wb.createFont();
            small.setColor(IndexedColors.GREY_50_PERCENT.getIndex());
            small.setFontHeightInPoints((short) 8);
            grey.setFont(small);
            CellStyle text = wb.createCellStyle();
            text.setDataFormat(wb.createDataFormat().getFormat("@"));

            org.apache.poi.ss.usermodel.Row labels = sheet.createRow(0);
            org.apache.poi.ss.usermodel.Row keys = sheet.createRow(1);
            Drawing<?> drawing = sheet.createDrawingPatriarch();
            CreationHelper factory = wb.getCreationHelper();
            for (int i = 0; i < columns.size(); i++) {
                Column c = columns.get(i);
                Cell label = labels.createCell(i);
                label.setCellValue(c.label() + (c.required() ? " *" : ""));
                label.setCellStyle(bold);
                Cell key = keys.createCell(i);
                key.setCellValue(c.key());
                key.setCellStyle(grey);
                if (c.hint() != null && !c.hint().isBlank()) {
                    ClientAnchor anchor = factory.createClientAnchor();
                    anchor.setCol1(i);
                    anchor.setCol2(i + 3);
                    anchor.setRow1(0);
                    anchor.setRow2(4);
                    Comment comment = drawing.createCellComment(anchor);
                    comment.setString(factory.createRichTextString(c.hint()));
                    label.setCellComment(comment);
                }
                sheet.setColumnWidth(i, Math.min(60, Math.max(12, c.label().length() + 4)) * 256);
                if (c.options() != null && !c.options().isEmpty() && String.join(",", c.options()).length() < 250) {
                    DataValidationHelper dv = sheet.getDataValidationHelper();
                    DataValidation v = dv.createValidation(dv.createExplicitListConstraint(c.options().toArray(new String[0])),
                            new CellRangeAddressList(FIRST_DATA_ROW - 1, ImportRules.MAX_ROWS + FIRST_DATA_ROW, i, i));
                    v.setShowErrorBox(false);
                    sheet.addValidationData(v);
                }
                // codes and the like stay text, so 00012 keeps its zeros
                if (c.key().equals("code") || c.key().equals("tag_code")) sheet.setDefaultColumnStyle(i, text);
            }
            for (int r = 0; r < data.size(); r++) {
                org.apache.poi.ss.usermodel.Row row = sheet.createRow(FIRST_DATA_ROW - 1 + r);
                List<String> values = data.get(r);
                for (int i = 0; i < Math.min(values.size(), columns.size()); i++) {
                    String v = values.get(i);
                    if (v == null || v.isEmpty()) continue;
                    Cell cell = row.createCell(i);
                    cell.setCellValue(v);
                    cell.setCellStyle(text);
                }
            }
            sheet.createFreezePane(0, 2);
            for (Help h : help) {
                Sheet s = wb.createSheet(h.name());
                org.apache.poi.ss.usermodel.Row head = s.createRow(0);
                for (int i = 0; i < h.header().size(); i++) {
                    Cell cell = head.createCell(i);
                    cell.setCellValue(h.header().get(i));
                    cell.setCellStyle(bold);
                    s.setColumnWidth(i, 28 * 256);
                }
                for (int r = 0; r < h.rows().size(); r++) {
                    org.apache.poi.ss.usermodel.Row row = s.createRow(r + 1);
                    List<String> values = h.rows().get(r);
                    for (int i = 0; i < values.size(); i++) row.createCell(i).setCellValue(values.get(i) == null ? "" : values.get(i));
                }
            }
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Could not write the import template", e);
        }
    }

    /**
     * Reads the Assets sheet (or the first sheet). Fully empty rows are skipped. File errors: not a workbook, no
     * column keys in row 2, a key twice, more than {@value ImportRules#MAX_ROWS} data rows.
     */
    public static Parsed read(byte[] xlsx) {
        List<String> errors = new ArrayList<>();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(xlsx))) {
            Sheet sheet = wb.getSheet(ASSETS) != null ? wb.getSheet(ASSETS) : wb.getNumberOfSheets() > 0 ? wb.getSheetAt(0) : null;
            if (sheet == null) return new Parsed(List.of(), List.of(), List.of("The workbook has no sheet."));
            org.apache.poi.ss.usermodel.Row keyRow = sheet.getRow(1);
            List<String> keys = new ArrayList<>();
            int width = keyRow == null ? 0 : Math.max(0, keyRow.getLastCellNum());
            for (int i = 0; i < width; i++) {
                Object v = value(keyRow.getCell(i));
                keys.add(v == null ? null : v.toString().trim().toLowerCase(Locale.ROOT));
            }
            Set<String> seen = new HashSet<>();
            for (String k : keys) {
                if (k != null && !seen.add(k)) errors.add("The column " + k + " appears twice.");
            }
            if (seen.isEmpty()) {
                return new Parsed(keys, List.of(), List.of("Row 2 must hold the column keys (category, name, ...): start from the template."));
            }
            List<Row> rows = new ArrayList<>();
            for (int r = FIRST_DATA_ROW - 1; r <= sheet.getLastRowNum(); r++) {
                org.apache.poi.ss.usermodel.Row row = sheet.getRow(r);
                if (row == null) continue;
                Map<String, Object> values = new LinkedHashMap<>();
                for (int i = 0; i < keys.size(); i++) {
                    if (keys.get(i) == null) continue;
                    Object v = value(row.getCell(i));
                    if (v != null) values.put(keys.get(i), v);
                }
                if (values.isEmpty()) continue;
                if (rows.size() == ImportRules.MAX_ROWS) {
                    errors.add("At most " + ImportRules.MAX_ROWS + " assets per import: split the file.");
                    break;
                }
                rows.add(new Row(r + 1, values));
            }
            return new Parsed(keys, rows, errors);
        } catch (IOException | RuntimeException e) {
            return new Parsed(List.of(), List.of(), List.of("The file could not be read as an Excel workbook (.xlsx)."));
        }
    }

    /** A cell as text, a Double, a Boolean or a LocalDate (date-formatted numbers); formulas by their cached result. */
    static Object value(Cell cell) {
        if (cell == null) return null;
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return switch (type) {
            case STRING -> {
                String s = cell.getStringCellValue();
                yield s == null || s.isBlank() ? null : s;
            }
            case NUMERIC -> DateUtil.isCellDateFormatted(cell)
                    ? cell.getLocalDateTimeCellValue().toLocalDate()
                    : (Object) cell.getNumericCellValue();
            case BOOLEAN -> cell.getBooleanCellValue();
            default -> null;
        };
    }
}
