package com.pointregister.label.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.AssetService.AssetView;
import com.pointregister.asset.application.AssetService.LabelInfo;
import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.organisation.api.OrganisationDTO;
import com.pointregister.organisation.application.OrganisationService;
import com.pointregister.utils.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Label sheets and scan lookup. A label's QR code opens {@code <web app>/scan/<code>?o=<organisation code>} on a
 * phone; its barcode holds the code itself. The {@code o} parameter only lets the web app offer to switch to the
 * right organisation: lookups are always within the signed-in organisation and the person's branch reach.
 */
@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class LabelService {
    private final AssetService assets;
    private final OrganisationService organisations;
    private final AuditService audit;
    private final TransactionTemplate writes;
    private final String webUrl;
    private final LabelTemplateService templates;
    private final com.pointregister.organisation.application.OrganisationFilesService files;

    public LabelService(AssetService assets, OrganisationService organisations, AuditService audit,
                        PlatformTransactionManager transactions, @Value("${app.web-url}") String webUrl,
                        LabelTemplateService templates, com.pointregister.organisation.application.OrganisationFilesService files) {
        this.templates = templates;
        this.files = files;
        this.assets = assets;
        this.organisations = organisations;
        this.audit = audit;
        this.writes = new TransactionTemplate(transactions);
        this.webUrl = webUrl.replaceAll("/+$", "");
    }

    public record Pdf(byte[] content, int labels, int pages) {
    }

    /**
     * The labels of these assets, in the order asked (an asset asked twice gets one label), as a PDF. 400 when:
     * <ul>
     *   <li>{@code ASSET_CODE_MISSING}: an asset has neither a code nor a tag code (their ids in {@code data});</li>
     *   <li>{@code SKIP_OUT_OF_RANGE}: {@code skip} is not a position of the layout's sheet;</li>
     *   <li>{@code CODE_NOT_BARCODABLE}: a Code 128 label of a code with characters outside printable ASCII;</li>
     *   <li>{@code BARCODE_TOO_DENSE}: a Code 128 code too long for the label to scan (use QR or a wider label);</li>
     *   <li>{@code TOO_MANY_ASSETS} past {@value AssetService#LABEL_MAX}.</li>
     * </ul>
     * 404 {@code ASSET_NOT_FOUND} when any asset is out of reach. The PDF is drawn outside any transaction; the
     * printing is then audited as {@code LABELS_PRINTED}.
     */
    public Pdf print(List<UUID> assetIds, LabelSheet.Layout layout, LabelSheet.Symbol symbol, int skip) {
        return print(assetIds, null, layout, symbol, skip);
    }

    /**
     * As above, with a label template ({@code templateId}; else the organisation's default; else the standard label): its
     * layout, symbol, logo and lines. A layout or symbol sent wins over the template's. 404 {@code TEMPLATE_NOT_FOUND}.
     */
    public Pdf print(List<UUID> assetIds, UUID templateId, LabelSheet.Layout requestedLayout, LabelSheet.Symbol requestedSymbol, int skip) {
        if (assetIds == null || assetIds.isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the assets to print labels for.", "ASSETS_REQUIRED");
        }
        LabelTemplateService.Resolved template = templates.resolve(templateId, requestedLayout, requestedSymbol);
        LabelSheet.Layout layout = template.layout();
        LabelSheet.Symbol symbol = template.symbol();
        if (!layout.thermal() && (skip < 0 || skip >= layout.perPage())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A sheet of this layout has " + layout.perPage()
                    + " labels: skip 0 to " + (layout.perPage() - 1) + ".", "SKIP_OUT_OF_RANGE");
        }
        List<LabelInfo> infos = assets.labelInfo(assetIds);
        refuse(infos.stream().filter(i -> LabelRules.printedCode(i.code(), i.tagCode()) == null).map(LabelInfo::id).toList(),
                "has no code yet: give it a code first", "have no codes yet: give them codes first", "ASSET_CODE_MISSING");
        if (symbol == LabelSheet.Symbol.CODE128) {
            refuse(infos.stream().filter(i -> !LabelRules.barcodable(LabelRules.printedCode(i.code(), i.tagCode()))).map(LabelInfo::id).toList(),
                    "has a code a barcode cannot hold (only plain letters, digits and signs): print a QR label instead",
                    "have codes a barcode cannot hold (only plain letters, digits and signs): print QR labels instead",
                    "CODE_NOT_BARCODABLE");
            LabelSheet.Layout l = layout;
            refuse(infos.stream().filter(i -> LabelSheet.code128ModuleMm(LabelRules.printedCode(i.code(), i.tagCode()), l)
                            < LabelSheet.minModuleMm(l)).map(LabelInfo::id).toList(),
                    "has a code too long for a barcode on this label: print a QR label or a wider label",
                    "have codes too long for a barcode on this label: print QR labels or a wider label",
                    "BARCODE_TOO_DENSE");
        }
        OrganisationDTO organisation = organisations.current();
        // a field line needs the field's label; a field removed since prints nothing
        boolean fieldLines = template.lines().stream().anyMatch(l -> l.startsWith(LabelLines.FIELD));
        Map<String, String> fieldLabels = fieldLines ? templates.fieldLabels() : Map.of();
        List<String> lines = template.lines().stream()
                .filter(l -> !l.startsWith(LabelLines.FIELD) || fieldLabels.containsKey(l.substring(LabelLines.FIELD.length()))).toList();
        List<LabelSheet.Label> labels = new ArrayList<>();
        for (LabelInfo i : infos) {
            String code = LabelRules.printedCode(i.code(), i.tagCode());
            LabelLines.Source source = new LabelLines.Source(code, i.name(), organisation.getName(), i.branchName(), i.categoryName(),
                    i.locationName(), i.tagCode(), i.sectorCode(), i.attributes(), fieldLabels);
            labels.add(new LabelSheet.Label(code, scanUrl(code, organisation.getCode()), LabelLines.render(lines, source)));
        }
        byte[] pdf = LabelSheet.render(labels, layout, symbol, skip, template.showLogo() ? files.logoBytes() : null);
        int perPage = layout.perPage();
        int offset = perPage == 1 ? 0 : Math.floorMod(skip, perPage);
        int pages = (labels.size() + offset + perPage - 1) / perPage;

        LabelSheet.Layout usedLayout = layout;
        LabelSheet.Symbol usedSymbol = symbol;
        writes.executeWithoutResult(status -> {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("count", labels.size());
            details.put("layout", usedLayout.name());
            details.put("symbol", usedSymbol.name());
            if (template.templateId() != null) details.put("templateId", template.templateId().toString());
            details.put("assetIds", infos.stream().map(i -> i.id().toString()).toList());
            audit.record(CurrentUser.organisationId(), CurrentUser.id(), "LABELS_PRINTED", "organisation",
                    CurrentUser.organisationId(), details);
        });
        return new Pdf(pdf, labels.size(), pages);
    }

    /**
     * The assets a scanned value stands for: a code, or the URL a label's QR code holds. More than one when the
     * organisation keeps codes unique per sector or branch. 404 {@code SCAN_NOT_FOUND} when none is within reach.
     */
    public List<AssetView> scan(String scanned) {
        String code = LabelRules.codeFromScan(scanned);
        if (code == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Scan a label or type its code.", "CODE_REQUIRED");
        List<AssetView> found = assets.scan(code);
        if (found.isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "No asset with the code " + code + " in this organisation.", "SCAN_NOT_FOUND");
        }
        return found;
    }

    /** 400 {@code code} naming {@code ids} in {@code data}, unless there are none. */
    private static void refuse(List<UUID> ids, String one, String many, String code) {
        if (ids.isEmpty()) return;
        String message = ids.size() == 1 ? "One asset " + one + "." : ids.size() + " assets " + many + ".";
        throw new ApiError(HttpStatus.BAD_REQUEST, message, code, ids);
    }

    /** What a label's QR code holds. */
    String scanUrl(String code, String organisationCode) {
        String url = webUrl + "/scan/" + URLEncoder.encode(code, StandardCharsets.UTF_8).replace("+", "%20");
        return organisationCode == null ? url : url + "?o=" + URLEncoder.encode(organisationCode, StandardCharsets.UTF_8);
    }
}
