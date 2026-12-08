package com.pointregister.label.application;

import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.label.domain.LabelTemplate;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;

/**
 * The organisation's label templates (LABEL_TEMPLATE_MANAGE to change them; anyone who prints labels reads them): a
 * name, layout, symbol, the logo or not, and the lines. At most one is the default, used when a print names none.
 * Changes are logged by the audit listener.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class LabelTemplateService {
    /** Most templates an organisation keeps. */
    static final int MAX_TEMPLATES = 30;
    static final int NAME_MAX = 60;

    private final CrudService cs;
    private final CategoryService categories;

    public LabelTemplateService(CrudService cs, CategoryService categories) {
        this.cs = cs;
        this.categories = categories;
    }

    public record TemplateView(UUID id, String name, LabelSheet.Layout layout, LabelSheet.Symbol symbol, boolean showLogo,
                               List<String> lines, boolean isDefault, long version, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    /** What a template is made of; on a change, null keeps the value. {@code version} is required for a change. */
    public record TemplateInput(String name, LabelSheet.Layout layout, LabelSheet.Symbol symbol, Boolean showLogo, List<String> lines,
                                Boolean isDefault, Long version) {
    }

    /** A line a template may print: its key and what it shows. */
    public record LineOption(String key, String description) {
    }

    /** The template to print with: its layout, symbol, logo and lines. */
    /** {@code templateId}: the template used, null for the standard label. */
    public record Resolved(UUID templateId, LabelSheet.Layout layout, LabelSheet.Symbol symbol, boolean showLogo, List<String> lines) {
    }

    public List<TemplateView> list() {
        return LabelTemplate.query(cs.getEm()).whereIsNull(LabelTemplate._deletedAt).list().stream()
                .sorted(Comparator.comparing((LabelTemplate t) -> !t.isDefault()).thenComparing(t -> t.getName().toLowerCase(Locale.ROOT)))
                .map(LabelTemplateService::view).toList();
    }

    public TemplateView get(UUID id) {
        return view(template(id));
    }

    /** The fixed lines, then a {@code field:<key>} line per field of the organisation's sectors. */
    public List<LineOption> lineOptions() {
        List<LineOption> out = new ArrayList<>();
        LabelLines.FIXED.forEach((k, d) -> out.add(new LineOption(k, d)));
        fieldLabels().forEach((k, label) -> out.add(new LineOption(LabelLines.FIELD + k, label)));
        return out;
    }

    /** 400 NAME_REQUIRED, NAME_TOO_LONG, LINES_INVALID, TOO_MANY_TEMPLATES; 409 TEMPLATE_NAME_TAKEN. */
    @Transactional
    public TemplateView create(TemplateInput in) {
        long count = LabelTemplate.query(cs.getEm()).whereIsNull(LabelTemplate._deletedAt).count();
        if (count >= MAX_TEMPLATES) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "An organisation keeps at most " + MAX_TEMPLATES + " label templates.", "TOO_MANY_TEMPLATES");
        }
        LabelTemplate t = new LabelTemplate();
        t.setOrganisationId(CurrentUser.organisationId());
        t.setName(name(in.name()));
        t.setLayout((in.layout() == null ? LabelSheet.Layout.A4_3X8 : in.layout()).name());
        t.setSymbol((in.symbol() == null ? LabelSheet.Symbol.QR : in.symbol()).name());
        t.setShowLogo(Boolean.TRUE.equals(in.showLogo()));
        t.setLines(in.lines() == null ? LabelLines.STANDARD : LabelLines.check(in.lines(), fieldLabels().keySet()));
        requireNameFree(t.getName(), null);
        // the first template is the default; another becomes it when asked
        boolean makeDefault = Boolean.TRUE.equals(in.isDefault()) || count == 0;
        if (makeDefault) clearDefault(null);
        t.setDefault(makeDefault);
        save(t);
        return view(t);
    }

    /** Changes what is sent, with the version read. 404 TEMPLATE_NOT_FOUND; 409 VERSION_CONFLICT. */
    @Transactional
    public TemplateView update(UUID id, TemplateInput in) {
        LabelTemplate t = template(id);
        requireVersion(t, in.version());
        String name = in.name() == null ? t.getName() : name(in.name());
        if (!name.equalsIgnoreCase(t.getName())) requireNameFree(name, t.getId());
        List<String> lines = in.lines() == null ? null : LabelLines.check(in.lines(), fieldLabels().keySet());
        t.setName(name);
        if (in.layout() != null) t.setLayout(in.layout().name());
        if (in.symbol() != null) t.setSymbol(in.symbol().name());
        if (in.showLogo() != null) t.setShowLogo(in.showLogo());
        if (lines != null) t.setLines(lines);
        if (Boolean.TRUE.equals(in.isDefault()) && !t.isDefault()) {
            clearDefault(t.getId());
            t.setDefault(true);
        } else if (Boolean.FALSE.equals(in.isDefault())) {
            t.setDefault(false);
        }
        save(t);
        return view(t);
    }

    /** Makes it the one used when a print names none. */
    @Transactional
    public TemplateView makeDefault(UUID id, Long version) {
        LabelTemplate t = template(id);
        requireVersion(t, version);
        if (!t.isDefault()) {
            clearDefault(t.getId());
            t.setDefault(true);
            save(t);
        }
        return view(t);
    }

    /** Removes a template (?version=). The default removed, the oldest template left becomes the default. */
    @Transactional
    public void delete(UUID id, Long version) {
        LabelTemplate t = template(id);
        requireVersion(t, version);
        boolean wasDefault = t.isDefault();
        t.setDefault(false);
        t.setDeletedAt(AppTime.now());
        cs.save(t);
        cs.flush();
        if (!wasDefault) return;
        LabelTemplate.query(cs.getEm()).whereIsNull(LabelTemplate._deletedAt).list().stream()
                .min(Comparator.comparing(LabelTemplate::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .ifPresent(next -> {
                    next.setDefault(true);
                    save(next);
                });
    }

    /**
     * The template a print uses: the one named (404 TEMPLATE_NOT_FOUND), else the default, else the standard label;
     * a layout or symbol sent with the print wins over the template's. Lines naming a field removed since are left out.
     */
    public Resolved resolve(UUID templateId, LabelSheet.Layout layout, LabelSheet.Symbol symbol) {
        LabelTemplate t = templateId != null ? template(templateId)
                : LabelTemplate.query(cs.getEm()).where(LabelTemplate._isDefault, true).andWhereIsNull(LabelTemplate._deletedAt).execute();
        if (t == null) {
            return new Resolved(null, layout == null ? LabelSheet.Layout.A4_3X8 : layout, symbol == null ? LabelSheet.Symbol.QR : symbol, false,
                    LabelLines.STANDARD);
        }
        return new Resolved(t.getId(), layout != null ? layout : LabelSheet.Layout.valueOf(t.getLayout()),
                symbol != null ? symbol : LabelSheet.Symbol.valueOf(t.getSymbol()), t.isShowLogo(), List.copyOf(t.getLines()));
    }

    /** The visible fields of the organisation's sectors: key to label. */
    public Map<String, String> fieldLabels() {
        Map<String, String> out = new TreeMap<>();
        categories.fields(null, null).stream().filter(f -> !f.hidden()).forEach(f -> out.putIfAbsent(f.key(), f.label()));
        return out;
    }

    // ---- helpers

    private LabelTemplate template(UUID id) {
        LabelTemplate t = id == null ? null : LabelTemplate.query(cs.getEm()).where(LabelTemplate._id, id)
                .andWhereIsNull(LabelTemplate._deletedAt).execute();
        if (t == null) throw new ApiError(HttpStatus.NOT_FOUND, "Label template not found with id: " + id, "TEMPLATE_NOT_FOUND");
        return t;
    }

    static String name(String raw) {
        String name = raw == null ? "" : raw.strip();
        if (name.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the template a name.", "NAME_REQUIRED");
        if (name.length() > NAME_MAX) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A template's name is at most " + NAME_MAX + " characters.", "NAME_TOO_LONG");
        }
        return name;
    }

    static void requireVersion(LabelTemplate t, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != t.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This template was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    private void requireNameFree(String name, UUID self) {
        boolean taken = LabelTemplate.query(cs.getEm()).whereIsNull(LabelTemplate._deletedAt).list().stream()
                .anyMatch(t -> !t.getId().equals(self) && t.getName().strip().equalsIgnoreCase(name));
        if (taken) throw taken(name);
    }

    private static ApiError taken(String name) {
        return new ApiError(HttpStatus.CONFLICT, "There is already a label template called " + name + ".", "TEMPLATE_NAME_TAKEN");
    }

    /** The current default (other than {@code except}) stops being it, written first so the unique index holds. */
    private void clearDefault(UUID except) {
        for (LabelTemplate other : LabelTemplate.query(cs.getEm()).where(LabelTemplate._isDefault, true)
                .andWhereIsNull(LabelTemplate._deletedAt).list()) {
            if (other.getId().equals(except)) continue;
            other.setDefault(false);
            cs.save(other);
        }
        cs.flush();
    }

    /**
     * Saves and flushes. Two saves at once: the one that loses to the name index is a taken name; the one that loses to
     * the default index (two defaults at once) a version conflict, to read again.
     */
    private void save(LabelTemplate t) {
        try {
            cs.save(t);
            cs.flush();
        } catch (org.springframework.dao.DataIntegrityViolationException | jakarta.persistence.PersistenceException e) {
            if (constraint(e).contains("default")) {
                throw new ApiError(HttpStatus.CONFLICT, "The default label template changed meanwhile. Read the templates again.",
                        "VERSION_CONFLICT");
            }
            throw taken(t.getName());
        }
    }

    private static String constraint(Throwable e) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof org.hibernate.exception.ConstraintViolationException cve && cve.getConstraintName() != null) {
                return cve.getConstraintName();
            }
        }
        return "";
    }

    static TemplateView view(LabelTemplate t) {
        return new TemplateView(t.getId(), t.getName(), LabelSheet.Layout.valueOf(t.getLayout()), LabelSheet.Symbol.valueOf(t.getSymbol()),
                t.isShowLogo(), List.copyOf(t.getLines()), t.isDefault(), t.getVersion(), t.getCreatedAt(), t.getUpdatedAt());
    }
}
