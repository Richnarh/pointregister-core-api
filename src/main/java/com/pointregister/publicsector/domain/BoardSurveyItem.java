package com.pointregister.publicsector.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** An asset before a board of survey: the finding, the recommendation, the condition seen and the disposal raised. */
@Entity
@Table(name = "ps_board_survey_item")
public class BoardSurveyItem extends OrganisationRecord {
    public enum Finding { SERVICEABLE, REPAIRABLE, UNSERVICEABLE, OBSOLETE, MISSING }

    public enum Cause { FAIR_WEAR_AND_TEAR, ACCIDENT, THEFT_OR_LOSS, NEGLIGENCE, OBSOLESCENCE, OTHER }

    public enum Recommendation { KEEP, REPAIR, DISPOSE_AUCTION, DISPOSE_SCRAP, TRANSFER, WRITE_OFF }

    public static final String _surveyId = "surveyId";
    @Column(name = "survey_id", nullable = false)
    private UUID surveyId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _finding = "finding";
    @Enumerated(EnumType.STRING)
    @Column(name = "finding")
    private Finding finding;

    public static final String _recommendation = "recommendation";
    @Enumerated(EnumType.STRING)
    @Column(name = "recommendation")
    private Recommendation recommendation;

    public static final String _conditionSeen = "conditionSeen";
    @Column(name = "condition_seen")
    private String conditionSeen;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public static final String _disposalId = "disposalId";
    @Column(name = "disposal_id")
    private UUID disposalId;

    public UUID getSurveyId() {
        return surveyId;
    }

    public void setSurveyId(UUID surveyId) {
        this.surveyId = surveyId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public Finding getFinding() {
        return finding;
    }

    public void setFinding(Finding finding) {
        this.finding = finding;
    }

    public Recommendation getRecommendation() {
        return recommendation;
    }

    public void setRecommendation(Recommendation recommendation) {
        this.recommendation = recommendation;
    }

    public String getConditionSeen() {
        return conditionSeen;
    }

    public void setConditionSeen(String conditionSeen) {
        this.conditionSeen = conditionSeen;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public UUID getDisposalId() {
        return disposalId;
    }

    public void setDisposalId(UUID disposalId) {
        this.disposalId = disposalId;
    }

    public static QueryBuilder<BoardSurveyItem> query(EntityManager em) {
        return new QueryBuilder<>(em, BoardSurveyItem.class);
    }

    public static final String _cause = "cause";
    @Enumerated(EnumType.STRING)
    @Column(name = "cause")
    private Cause cause;

    public static final String _estimatedValue = "estimatedValue";
    @Column(name = "estimated_value")
    private java.math.BigDecimal estimatedValue;

    public Cause getCause() {
        return cause;
    }

    public void setCause(Cause cause) {
        this.cause = cause;
    }

    public java.math.BigDecimal getEstimatedValue() {
        return estimatedValue;
    }

    public void setEstimatedValue(java.math.BigDecimal estimatedValue) {
        this.estimatedValue = estimatedValue;
    }
}
