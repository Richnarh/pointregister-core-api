package com.pointregister.catalogue.application;

import com.pointregister.audit.application.AuditService;
import com.pointregister.catalogue.domain.*;
import com.pointregister.config.Auditor;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The sector catalogue ({@code GET /sectors}, public) and the organisation's sectors. Enabling a sector copies its
 * current template into the organisation: the category tree ({@code asset_category}), the fields
 * ({@code field_definition}) and which category each field belongs to ({@code category_field}). From then on the
 * organisation's copy is its own; a later template version does not change it.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class SectorService {
    /** The org_counter that labels category tree nodes (c1, c2, ...). */
    public static final String CATEGORY_LABEL = "category_label";
    static final int MAX_CATEGORY_DEPTH = 4;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CrudService cs;
    private final OrgCounters counters;
    private final AuditService audit;
    private final org.springframework.beans.factory.ObjectProvider<SectorSetUp> setUps;
    private final org.springframework.beans.factory.ObjectProvider<SectorEnabled> enabledHooks;

    public SectorService(CrudService cs, OrgCounters counters, AuditService audit,
                         org.springframework.beans.factory.ObjectProvider<SectorSetUp> setUps,
                         org.springframework.beans.factory.ObjectProvider<SectorEnabled> enabledHooks) {
        this.cs = cs;
        this.counters = counters;
        this.audit = audit;
        this.setUps = setUps;
        this.enabledHooks = enabledHooks;
    }

    /** A sector as the sign-up screen lists it; {@code monthlyPrice} null when no price is set yet. */
    /** {@code release}: PILOT (its pilot organisations only) or LIVE; {@code features}: what its template switches on. */
    public record SectorView(String code, String name, String description, BigDecimal monthlyPrice, String currency,
                             int trialDays, int templateVersion, int categoryCount, int fieldCount, String release, List<String> features) {
    }

    public record TemplateCategoryView(String code, String name, int sortOrder, List<TemplateCategoryView> children) {
    }

    public record TemplateFieldView(String key, String label, FieldType type, boolean required, JsonNode options,
                                    String unit, JsonNode validation, String helpText, List<String> categoryCodes) {
    }

    /** A sector with what its current template sets up: the category tree and the fields. */
    public record SectorDetail(SectorView sector, List<TemplateCategoryView> categories, List<TemplateFieldView> fields) {
    }

    /** {@code status}: TRIAL (until {@code trialEndsAt}), ACTIVE, SUSPENDED or CANCELLED. */
    public record OrganisationSectorView(UUID id, String sectorCode, String name, OrganisationSector.Status status,
                                         OffsetDateTime trialEndsAt, String plan, int templateVersion,
                                         OffsetDateTime enabledAt, long version) {
    }

    public List<SectorView> sectors() {
        List<Sector> sectors = Sector.query(cs.getEm())
                .where(Sector._active, true)
                .andWhereIsNull(Sector._deletedAt)
                .orderByAsc(Sector._sortOrder)
                .list();
        Map<String, SectorTemplate> templates = currentTemplates();
        List<SectorView> out = new ArrayList<>();
        for (Sector s : sectors) {
            SectorTemplate t = templates.get(s.getCode());
            if (t == null) continue; // a sector without a published template is not offered
            SectorView v = view(s, t);
            // a sector in its pilot is offered to its pilot organisations only (GET /organisation/sectors/available)
            if ("LIVE".equals(v.release())) out.add(v);
        }
        return out;
    }

    /** 404 {@code SECTOR_NOT_FOUND} for an unknown or withdrawn sector. */
    public SectorDetail sector(String code) {
        Sector s = activeSector(code).orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Sector not found", "SECTOR_NOT_FOUND"));
        SectorTemplate t = currentTemplates().get(s.getCode());
        if (t == null) throw new ApiError(HttpStatus.NOT_FOUND, "Sector not found", "SECTOR_NOT_FOUND");
        // a sector in its pilot is shown to its pilot organisations only (none when nobody is signed in)
        String[] release = releases().get(s.getCode());
        if (release != null && "PILOT".equals(release[0]) && !pilotCodes().contains(s.getCode())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Sector not found", "SECTOR_NOT_FOUND");
        }
        List<TemplateCategory> categories = templateCategories(t.getId());
        Map<String, List<TemplateCategory>> byParent = new HashMap<>();
        for (TemplateCategory c : categories) byParent.computeIfAbsent(c.getParentCode(), k -> new ArrayList<>()).add(c);
        List<TemplateFieldView> fields = templateFields(t.getId()).stream()
                .map(f -> new TemplateFieldView(f.getKey(), f.getLabel(), f.getType(), f.isRequired(), json(f.getOptions()),
                        f.getUnit(), json(f.getValidation()), f.getHelpText(), List.copyOf(f.getCategoryCodes())))
                .toList();
        return new SectorDetail(view(s, t), templateTree(byParent, null), fields);
    }

    /** The organisation's sectors, in the catalogue's order. */
    public List<OrganisationSectorView> mine() {
        Map<String, Sector> sectors = new HashMap<>();
        for (Sector s : Sector.query(cs.getEm()).list()) sectors.put(s.getCode(), s);
        Map<UUID, Integer> versions = new HashMap<>();
        for (SectorTemplate t : SectorTemplate.query(cs.getEm()).list()) versions.put(t.getId(), t.getTemplateVersion());
        return OrganisationSector.query(cs.getEm())
                .whereIsNull(OrganisationSector._deletedAt)
                .list().stream()
                .sorted(Comparator.comparingInt(o -> sectors.containsKey(o.getSectorCode()) ? sectors.get(o.getSectorCode()).getSortOrder() : 0))
                .map(o -> new OrganisationSectorView(o.getId(), o.getSectorCode(),
                        sectors.containsKey(o.getSectorCode()) ? sectors.get(o.getSectorCode()).getName() : o.getSectorCode(),
                        o.getStatus(), o.getTrialEndsAt(), o.getPlan(), versions.getOrDefault(o.getTemplateId(), 0),
                        o.getEnabledAt(), o.getVersion()))
                .toList();
    }

    /** The codes of the organisation's sectors. */
    public Set<String> enabledCodes() {
        Set<String> codes = new TreeSet<>();
        for (OrganisationSector o : OrganisationSector.query(cs.getEm()).whereIsNull(OrganisationSector._deletedAt).list()) {
            codes.add(o.getSectorCode());
        }
        return codes;
    }

    /** A sector the organisation enabled, as billing reads it: its status and trial end. */
    public record EnabledSector(String sectorCode, OrganisationSector.Status status, java.time.OffsetDateTime trialEndsAt) {
    }

    /** The organisation's enabled sectors (any status). Works in the system context once the organisation is bound. */
    public List<EnabledSector> enabled(UUID organisationId) {
        return OrganisationSector.query(cs.getEm()).where(OrganisationSector._organisationId, organisationId)
                .andWhereIsNull(OrganisationSector._deletedAt).list().stream()
                .map(o -> new EnabledSector(o.getSectorCode(), o.getStatus(), o.getTrialEndsAt())).toList();
    }

    /**
     * Billing sets a sector's status as its subscription line moves: TRIAL, ACTIVE (paid or in grace), SUSPENDED
     * (read only: unpaid after the grace) or CANCELLED; the audit listener records the change.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void setBillingStatus(UUID organisationId, String sectorCode, OrganisationSector.Status status) {
        OrganisationSector o = OrganisationSector.query(cs.getEm()).where(OrganisationSector._organisationId, organisationId)
                .andWhere(OrganisationSector._sectorCode, sectorCode).andWhereIsNull(OrganisationSector._deletedAt).execute();
        if (o == null || o.getStatus() == status) return;
        o.setStatus(status);
        cs.save(o);
    }

    /** The codes of the organisation's sectors in use: on trial or active (not suspended or cancelled). */
    public Set<String> activeCodes() {
        Set<String> codes = new TreeSet<>();
        for (OrganisationSector o : OrganisationSector.query(cs.getEm()).whereIsNull(OrganisationSector._deletedAt).list()) {
            if (o.getStatus() == OrganisationSector.Status.TRIAL || o.getStatus() == OrganisationSector.Status.ACTIVE) {
                codes.add(o.getSectorCode());
            }
        }
        return codes;
    }

    /**
     * Enables one or more sectors and sets each up from its current template. 400 {@code SECTOR_UNKNOWN} for a code
     * the catalogue does not offer; 409 {@code SECTOR_ALREADY_ENABLED} when one is already enabled (then none is).
     */
    // rolls back on ApiError too: a 409 from the second sector must not leave the first one half set up
    @Transactional
    public List<OrganisationSectorView> enable(List<String> sectorCodes) {
        UUID organisationId = CurrentUser.organisationId();
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (String c : sectorCodes) {
            if (c != null && !c.isBlank()) codes.add(c.trim().toUpperCase(Locale.ROOT));
        }
        if (codes.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one sector.", "SECTOR_UNKNOWN");
        Map<String, SectorTemplate> templates = currentTemplates();
        List<Sector> sectors = new ArrayList<>();
        for (String code : codes) {
            Sector s = activeSector(code).filter(x -> templates.containsKey(x.getCode()))
                    .orElseThrow(() -> new ApiError(HttpStatus.BAD_REQUEST, "Unknown sector: " + code, "SECTOR_UNKNOWN"));
            sectors.add(s);
        }
        Set<String> pilots = pilotCodes();
        Map<String, String[]> releases = releases();
        for (Sector s : sectors) {
            String[] r = releases.get(s.getCode());
            if (r != null && "PILOT".equals(r[0]) && !pilots.contains(s.getCode())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown sector: " + s.getCode(), "SECTOR_UNKNOWN");
            }
        }
        Set<String> enabled = enabledCodes();
        for (String code : codes) {
            if (enabled.contains(code)) {
                throw new ApiError(HttpStatus.CONFLICT, "This sector is already enabled: " + code, "SECTOR_ALREADY_ENABLED");
            }
        }
        for (Sector s : sectors) enableOne(organisationId, s, templates.get(s.getCode()));
        return mine();
    }

    private void enableOne(UUID organisationId, Sector sector, SectorTemplate template) {
        OffsetDateTime now = AppTime.now();
        String by = Auditor.current();
        UUID id = JavaUtils.genId();
        boolean trial = sector.getTrialDays() > 0;
        // ON CONFLICT: a second request enabling the same sector at the same moment gets the 409, not a 500
        int inserted = cs.sql("""
                        INSERT INTO organisation_sector (id, organisation_id, sector_code, template_id, status, trial_ends_at,
                                                         enabled_at, created_at, created_by)
                        VALUES (:id, :org, :sector, :template, :status, :trialEnds, :now, :now, :by)
                        ON CONFLICT (organisation_id, sector_code) DO NOTHING""")
                .param("id", id)
                .param("org", organisationId)
                .param("sector", sector.getCode())
                .param("template", template.getId())
                .param("status", trial ? "TRIAL" : "ACTIVE")
                .param("trialEnds", trial ? now.plusDays(sector.getTrialDays()) : null)
                .param("now", now)
                .param("by", by)
                .update();
        if (inserted == 0) {
            throw new ApiError(HttpStatus.CONFLICT, "This sector is already enabled: " + sector.getCode(), "SECTOR_ALREADY_ENABLED");
        }
        List<TemplateCategory> categories = templateCategories(template.getId());
        List<TemplateField> fields = templateFields(template.getId());
        Copied copied = copy(organisationId, sector.getCode(), template, categories, fields);
        SectorSetUp.Extras extras = extras(template.getId());
        applyExtras(organisationId, sector.getCode(), extras, false);

        // the rows above are native inserts, which the entity listener does not see: one semantic event instead
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("sectorCode", sector.getCode());
        changes.put("templateVersion", template.getTemplateVersion());
        changes.put("status", trial ? "TRIAL" : "ACTIVE");
        changes.put("categories", copied.categories());
        changes.put("fields", copied.fields());
        changes.put("categoryFields", copied.links());
        changes.put("evidenceRules", extras.evidenceRules().size());
        changes.put("maintenancePlans", extras.maintenancePlans().size());
        audit.record(organisationId, CurrentUser.id(), "SECTOR_ENABLED", "organisation_sector", id, changes);
        OffsetDateTime trialEnds = trial ? now.plusDays(sector.getTrialDays()) : null;
        enabledHooks.orderedStream().forEach(h -> h.enabled(organisationId, sector.getCode(), trialEnds));
    }

    /** What a copy added: categories, fields and the links between them. */
    record Copied(int categories, int fields, int links) {
    }

    /**
     * Copies these template categories and fields into the organisation, leaving out any whose code or key it has
     * already (its own, or one it removed: a removed category does not come back). A category whose parent the
     * organisation no longer has goes at the top of the tree.
     */
    private Copied copy(UUID organisationId, String sectorCode, SectorTemplate template, List<TemplateCategory> categories,
                        List<TemplateField> fields) {
        OffsetDateTime now = AppTime.now();
        String by = Auditor.current();
        Map<String, UUID> categoryIds = new HashMap<>();
        Map<String, String> paths = new HashMap<>();
        Set<String> takenCodes = new HashSet<>();
        cs.sql("""
                        SELECT id, code, template_code, CAST(path AS text) AS path, deleted_at IS NULL AS live FROM asset_category
                        WHERE organisation_id = :org AND sector_code = :sector""")
                .param("org", organisationId).param("sector", sectorCode)
                .list(r -> {
                    takenCodes.add(r.getString(1));
                    if (r.getString(2) != null && Boolean.TRUE.equals(r.get(4))) {
                        categoryIds.put(r.getString(2), (UUID) r.get(0));
                        paths.put(r.getString(2), r.getString(3));
                    }
                    return null;
                });
        List<TemplateCategory> ordered = parentsFirst(categories).stream().filter(c -> !takenCodes.contains(c.getCode())).toList();
        if (!ordered.isEmpty()) {
            long label = counters.nextBlock(organisationId, CATEGORY_LABEL, ordered.size());
            for (TemplateCategory c : ordered) {
                UUID categoryId = JavaUtils.genId();
                String own = "c" + label++;
                String parentPath = c.getParentCode() == null ? null : paths.get(c.getParentCode());
                String path = parentPath == null ? own : parentPath + "." + own;
                int depth = path.split("\\.").length;
                if (depth > MAX_CATEGORY_DEPTH) {
                    throw new IllegalStateException("Template " + sectorCode + " v" + template.getTemplateVersion()
                            + " nests categories deeper than " + MAX_CATEGORY_DEPTH);
                }
                cs.sql("""
                                INSERT INTO asset_category (id, organisation_id, sector_code, parent_id, label, path, depth, code,
                                                            name, template_code, sort_order, created_at, created_by)
                                VALUES (:id, :org, :sector, :parent, :label, CAST(:path AS ltree), :depth, :code, :name, :code,
                                        :sort, :now, :by)""")
                        .param("id", categoryId)
                        .param("org", organisationId)
                        .param("sector", sectorCode)
                        .param("parent", parentPath == null ? null : categoryIds.get(c.getParentCode()))
                        .param("label", own)
                        .param("path", path)
                        .param("depth", depth)
                        .param("code", c.getCode())
                        .param("name", c.getName())
                        .param("sort", c.getSortOrder())
                        .param("now", now)
                        .param("by", by)
                        .update();
                categoryIds.put(c.getCode(), categoryId);
                paths.put(c.getCode(), path);
            }
        }

        Set<String> takenKeys = new HashSet<>(cs.sql("SELECT field_key FROM field_definition WHERE organisation_id = :org AND sector_code = :sector")
                .param("org", organisationId).param("sector", sectorCode).list(r -> r.getString(0)));
        int added = 0;
        int links = 0;
        for (TemplateField f : fields) {
            if (takenKeys.contains(f.getKey())) continue;
            UUID fieldId = JavaUtils.genId();
            cs.sql("""
                            INSERT INTO field_definition (id, organisation_id, sector_code, field_key, label, field_type, required,
                                                          options, unit, validation, help_text, template_key, sort_order, tracked,
                                                          created_at, created_by)
                            VALUES (:id, :org, :sector, :key, :label, :type, :required, CAST(:options AS jsonb), :unit,
                                    CAST(:validation AS jsonb), :help, :key, :sort, :tracked, :now, :by)""")
                    .param("id", fieldId)
                    .param("org", organisationId)
                    .param("sector", sectorCode)
                    .param("key", f.getKey())
                    .param("label", f.getLabel())
                    .param("type", f.getType().name())
                    .param("required", f.isRequired())
                    .param("options", f.getOptions())
                    .param("unit", f.getUnit())
                    .param("validation", f.getValidation())
                    .param("help", f.getHelpText())
                    .param("sort", f.getSortOrder())
                    .param("tracked", f.isTracked())
                    .param("now", now)
                    .param("by", by)
                    .update();
            added++;
            int order = 0;
            for (String code : f.getCategoryCodes()) {
                UUID categoryId = categoryIds.get(code);
                // a category the organisation removed: the field stays, without that link
                if (categoryId == null) continue;
                cs.sql("""
                                INSERT INTO category_field (id, organisation_id, category_id, field_id, sort_order, created_at,
                                                            created_by)
                                VALUES (:id, :org, :category, :field, :sort, :now, :by)""")
                        .param("id", JavaUtils.genId())
                        .param("org", organisationId)
                        .param("category", categoryId)
                        .param("field", fieldId)
                        .param("sort", order++)
                        .param("now", now)
                        .param("by", by)
                        .update();
                links++;
            }
        }
        return new Copied(ordered.size(), added, links);
    }

    /** The organisation's categories of the sector that came from a template, by template code. */
    private Map<String, UUID> templateCategoryIds(UUID organisationId, String sectorCode) {
        Map<String, UUID> out = new HashMap<>();
        cs.sql("""
                        SELECT template_code, id FROM asset_category
                        WHERE organisation_id = :org AND sector_code = :sector AND template_code IS NOT NULL AND deleted_at IS NULL""")
                .param("org", organisationId).param("sector", sectorCode)
                .list(r -> out.put(r.getString(0), (UUID) r.get(1)));
        return out;
    }

    private void applyExtras(UUID organisationId, String sectorCode, SectorSetUp.Extras extras, boolean upgrade) {
        if (extras.isEmpty()) return;
        Map<String, UUID> categories = templateCategoryIds(organisationId, sectorCode);
        setUps.orderedStream().forEach(s -> s.apply(organisationId, sectorCode, extras, categories, upgrade));
    }

    /** A template's extras, as the loader stored them. */
    SectorSetUp.Extras extras(UUID templateId) {
        String json = cs.sql("SELECT CAST(extras AS text) AS extras FROM sector_template WHERE id = :id").param("id", templateId)
                .scalar(String.class);
        return SectorUpgrades.extras(json);
    }

    // ---- releases and upgrades

    /** The sectors released to the signed-in organisation: live ones, and those it pilots. */
    public List<SectorView> available() {
        Set<String> pilots = pilotCodes();
        List<SectorView> out = new ArrayList<>();
        Map<String, SectorTemplate> templates = currentTemplates();
        for (Sector s : Sector.query(cs.getEm()).where(Sector._active, true).andWhereIsNull(Sector._deletedAt).orderByAsc(Sector._sortOrder).list()) {
            SectorTemplate t = templates.get(s.getCode());
            if (t == null) continue;
            SectorView v = view(s, t);
            if ("LIVE".equals(v.release()) || pilots.contains(s.getCode())) out.add(v);
        }
        return out;
    }

    /** The newer templates the organisation may take, with what each would add. */
    public List<SectorUpgrades.Offer> upgrades() {
        Map<String, SectorTemplate> current = currentTemplates();
        List<SectorUpgrades.Offer> out = new ArrayList<>();
        for (OrganisationSector o : OrganisationSector.query(cs.getEm()).whereIsNull(OrganisationSector._deletedAt).list()) {
            SectorTemplate next = current.get(o.getSectorCode());
            SectorTemplate mine = cs.getEm().find(SectorTemplate.class, o.getTemplateId());
            if (next == null || mine == null || next.getTemplateVersion() <= mine.getTemplateVersion()) continue;
            if (o.getSkippedVersion() != null && o.getSkippedVersion() >= next.getTemplateVersion()) continue;
            out.add(offer(o, mine, next));
        }
        return out;
    }

    /**
     * {@code POST /organisation/sectors/{code}/upgrade}: takes the offered version (ACCEPT: what it adds is copied,
     * what the organisation changed stays) or skips it (SKIP: offered again with the next version). 404
     * {@code SECTOR_NOT_FOUND}; 409 {@code UPGRADE_NONE} (no newer version), {@code VERSION_CONFLICT} (a newer one came
     * out since: reload); 400 {@code ACTION_INVALID}.
     */
    @Transactional
    public List<SectorUpgrades.Offer> upgrade(String sectorCode, SectorUpgrades.Decision in) {
        String code = sectorCode == null ? "" : sectorCode.trim().toUpperCase(Locale.ROOT);
        OrganisationSector o = OrganisationSector.query(cs.getEm()).where(OrganisationSector._sectorCode, code)
                .andWhereIsNull(OrganisationSector._deletedAt).execute();
        if (o == null) throw new ApiError(HttpStatus.NOT_FOUND, "Sector not found", "SECTOR_NOT_FOUND");
        cs.getEm().refresh(o, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        String action = in == null || in.action() == null ? "" : in.action().trim().toUpperCase(Locale.ROOT);
        if (!Set.of("ACCEPT", "SKIP").contains(action)) throw new ApiError(HttpStatus.BAD_REQUEST, "Accept or skip.", "ACTION_INVALID");
        SectorTemplate next = currentTemplates().get(code);
        SectorTemplate mine = cs.getEm().find(SectorTemplate.class, o.getTemplateId());
        if (next == null || mine == null || next.getTemplateVersion() <= mine.getTemplateVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "There is no newer version of this sector.", "UPGRADE_NONE");
        }
        if (in.version() == null || in.version() != next.getTemplateVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "A newer version came out: reload the offer.", "VERSION_CONFLICT");
        }
        UUID org = o.getOrganisationId();
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("sectorCode", code);
        changes.put("fromVersion", mine.getTemplateVersion());
        changes.put("toVersion", next.getTemplateVersion());
        if ("SKIP".equals(action)) {
            o.setSkippedVersion(next.getTemplateVersion());
            cs.save(o);
            cs.flush();
            audit.record(org, CurrentUser.id(), "SECTOR_UPGRADE_SKIPPED", "organisation_sector", o.getId(), changes);
            return upgrades();
        }
        Set<String> oldCodes = new HashSet<>();
        templateCategories(mine.getId()).forEach(c -> oldCodes.add(c.getCode()));
        Set<String> oldKeys = new HashSet<>();
        templateFields(mine.getId()).forEach(f -> oldKeys.add(f.getKey()));
        List<TemplateCategory> newCategories = templateCategories(next.getId()).stream().filter(c -> !oldCodes.contains(c.getCode())).toList();
        List<TemplateField> newFields = templateFields(next.getId()).stream().filter(f -> !oldKeys.contains(f.getKey())).toList();
        Copied copied = copy(org, code, next, newCategories, newFields);
        SectorSetUp.Extras added = SectorUpgrades.added(extras(mine.getId()), extras(next.getId()));
        applyExtras(org, code, added, true);
        o.setTemplateId(next.getId());
        o.setSkippedVersion(null);
        cs.save(o);
        cs.flush();
        changes.put("categories", copied.categories());
        changes.put("fields", copied.fields());
        changes.put("evidenceRules", added.evidenceRules().size());
        changes.put("maintenancePlans", added.maintenancePlans().size());
        audit.record(org, CurrentUser.id(), "SECTOR_UPGRADED", "organisation_sector", o.getId(), changes);
        return upgrades();
    }

    private SectorUpgrades.Offer offer(OrganisationSector o, SectorTemplate mine, SectorTemplate next) {
        Set<String> oldCodes = new HashSet<>();
        templateCategories(mine.getId()).forEach(c -> oldCodes.add(c.getCode()));
        Set<String> oldKeys = new HashSet<>();
        templateFields(mine.getId()).forEach(f -> oldKeys.add(f.getKey()));
        List<String> categories = templateCategories(next.getId()).stream().filter(c -> !oldCodes.contains(c.getCode()))
                .map(TemplateCategory::getName).toList();
        List<String> fields = templateFields(next.getId()).stream().filter(f -> !oldKeys.contains(f.getKey())).map(TemplateField::getLabel).toList();
        SectorSetUp.Extras added = SectorUpgrades.added(extras(mine.getId()), extras(next.getId()));
        Sector s = Sector.query(cs.getEm()).where(Sector._code, o.getSectorCode()).execute();
        String name = s == null ? o.getSectorCode() : s.getName();
        return new SectorUpgrades.Offer(o.getSectorCode(), name, mine.getTemplateVersion(), next.getTemplateVersion(), next.getNotes(),
                categories, fields, added.maintenancePlans().stream().map(SectorTemplateFile.PlanTemplate::name).toList(),
                added.evidenceRules().size(), SectorUpgrades.summary(name, categories.size(), fields.size(), added));
    }

    /** The sectors the signed-in organisation pilots (row-level security: its own rows only). */
    private Set<String> pilotCodes() {
        return new HashSet<>(cs.sql("SELECT sector_code FROM sector_pilot WHERE deleted_at IS NULL").list(r -> r.getString(0)));
    }

    /** Each sector's release and features (not mapped on the entity: read here). */
    private Map<String, String[]> releases() {
        Map<String, String[]> out = new HashMap<>();
        cs.sql("SELECT code, release, array_to_string(features, ',') AS features FROM sector")
                .list(r -> out.put(r.getString(0), new String[]{r.getString(1), r.getString(2)}));
        return out;
    }

    private Optional<Sector> activeSector(String code) {
        if (code == null || code.isBlank()) return Optional.empty();
        return Optional.ofNullable(Sector.query(cs.getEm())
                .where(Sector._code, code.trim().toUpperCase(Locale.ROOT))
                .andWhere(Sector._active, true)
                .andWhereIsNull(Sector._deletedAt)
                .execute());
    }

    private Map<String, SectorTemplate> currentTemplates() {
        Map<String, SectorTemplate> out = new HashMap<>();
        for (SectorTemplate t : SectorTemplate.query(cs.getEm())
                .where(SectorTemplate._current, true)
                .andWhereIsNull(SectorTemplate._deletedAt)
                .list()) {
            out.put(t.getSectorCode(), t);
        }
        return out;
    }

    private List<TemplateCategory> templateCategories(UUID templateId) {
        return TemplateCategory.query(cs.getEm())
                .where(TemplateCategory._templateId, templateId)
                .andWhereIsNull(TemplateCategory._deletedAt)
                .orderByAsc(TemplateCategory._sortOrder)
                .thenByAsc(TemplateCategory._name)
                .list();
    }

    private List<TemplateField> templateFields(UUID templateId) {
        return TemplateField.query(cs.getEm())
                .where(TemplateField._templateId, templateId)
                .andWhereIsNull(TemplateField._deletedAt)
                .orderByAsc(TemplateField._sortOrder)
                .list();
    }

    /** The categories with each parent before its children (the template stores them in any order). */
    static List<TemplateCategory> parentsFirst(List<TemplateCategory> categories) {
        Map<String, TemplateCategory> byCode = new HashMap<>();
        for (TemplateCategory c : categories) byCode.put(c.getCode(), c);
        List<TemplateCategory> out = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        for (TemplateCategory c : categories) place(c, byCode, placed, out, new HashSet<>());
        return out;
    }

    private static void place(TemplateCategory c, Map<String, TemplateCategory> byCode, Set<String> placed,
                              List<TemplateCategory> out, Set<String> visiting) {
        if (placed.contains(c.getCode())) return;
        if (!visiting.add(c.getCode())) throw new IllegalStateException("Template categories form a cycle at " + c.getCode());
        if (c.getParentCode() != null) {
            TemplateCategory parent = byCode.get(c.getParentCode());
            // a parent outside the list is one the organisation has already (an upgrade copies only the new categories);
            // a template naming a parent it lacks is refused by the validator before it is loaded
            if (parent != null) place(parent, byCode, placed, out, visiting);
        }
        placed.add(c.getCode());
        out.add(c);
    }

    private static List<TemplateCategoryView> templateTree(Map<String, List<TemplateCategory>> byParent, String parent) {
        return byParent.getOrDefault(parent, List.of()).stream()
                .map(c -> new TemplateCategoryView(c.getCode(), c.getName(), c.getSortOrder(), templateTree(byParent, c.getCode())))
                .toList();
    }

    private SectorView view(Sector s, SectorTemplate t) {
        int categories = (int) TemplateCategory.query(cs.getEm()).where(TemplateCategory._templateId, t.getId())
                .andWhereIsNull(TemplateCategory._deletedAt).count();
        int fields = (int) TemplateField.query(cs.getEm()).where(TemplateField._templateId, t.getId())
                .andWhereIsNull(TemplateField._deletedAt).count();
        String[] release = releases().getOrDefault(s.getCode(), new String[]{"LIVE", ""});
        List<String> features = release[1] == null || release[1].isBlank() ? List.of() : List.of(release[1].split(","));
        return new SectorView(s.getCode(), s.getName(), s.getDescription(), s.getMonthlyPrice(), s.getCurrency(),
                s.getTrialDays(), t.getTemplateVersion(), categories, fields, release[0], features);
    }

    static JsonNode json(String value) {
        return JSON.readTree(value == null ? "null" : value);
    }
}
