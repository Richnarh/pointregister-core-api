package com.pointregister.label.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.ArrayList;
import java.util.List;

/**
 * An organisation's label design: the layout and symbol, whether its logo is printed, and the text lines top to bottom
 * ({@code LabelLines}). The default one is used when a print names none.
 */
@Entity
@Table(name = "label_template")
public class LabelTemplate extends OrganisationRecord {

    public static final String _name = "name";
    @Column(name = "name", nullable = false)
    private String name;

    /** A {@code LabelSheet.Layout} name. */
    @Column(name = "layout", nullable = false)
    private String layout;

    /** A {@code LabelSheet.Symbol} name. */
    @Column(name = "symbol", nullable = false)
    private String symbol;

    @Column(name = "show_logo", nullable = false)
    private boolean showLogo;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "lines", nullable = false, columnDefinition = "text[]")
    private List<String> lines = new ArrayList<>();

    public static final String _isDefault = "isDefault";
    @Column(name = "is_default", nullable = false)
    private boolean isDefault;

    public static QueryBuilder<LabelTemplate> query(EntityManager em) {
        return new QueryBuilder<>(em, LabelTemplate.class);
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getLayout() {
        return layout;
    }

    public void setLayout(String layout) {
        this.layout = layout;
    }

    public String getSymbol() {
        return symbol;
    }

    public void setSymbol(String symbol) {
        this.symbol = symbol;
    }

    public boolean isShowLogo() {
        return showLogo;
    }

    public void setShowLogo(boolean showLogo) {
        this.showLogo = showLogo;
    }

    public List<String> getLines() {
        return lines;
    }

    public void setLines(List<String> lines) {
        this.lines = lines == null ? new ArrayList<>() : new ArrayList<>(lines);
    }

    public boolean isDefault() {
        return isDefault;
    }

    public void setDefault(boolean isDefault) {
        this.isDefault = isDefault;
    }
}
