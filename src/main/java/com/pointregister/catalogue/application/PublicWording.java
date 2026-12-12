package com.pointregister.catalogue.application;

import com.pointregister.factory.CrudService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The public wording the landing page shows: each sector feature's title and sentence, and the page's own texts
 * (global tables, read by the API, changed only by the platform console: {@link PlatformWordingService}).
 */
@Service
@Transactional(readOnly = true)
public class PublicWording {
    private final CrudService cs;

    public PublicWording(CrudService cs) {
        this.cs = cs;
    }

    public record FeatureText(String code, String title, String description, int sortOrder) {
    }

    /** {@code GET /sector-features}: the active features, in order. */
    public List<FeatureText> features() {
        return cs.sql("SELECT code, title, description, sort_order FROM sector_feature WHERE is_active ORDER BY sort_order, code")
                .list(r -> new FeatureText(r.getString("code"), r.getString("title"), r.getString("description"), r.intValue("sort_order")));
    }

    /** {@code GET /landing-texts}: every text by its key. */
    public Map<String, String> texts() {
        Map<String, String> texts = new LinkedHashMap<>();
        cs.sql("SELECT key, value FROM landing_text ORDER BY key").list(r -> texts.put(r.getString("key"), r.getString("value")));
        return texts;
    }
}
