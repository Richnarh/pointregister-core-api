package com.pointregister.finance.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.ColumnTransformer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A disposal request: one asset or a lot, approved, carried out and posted in both books. */
@Entity
@Table(name = "disposal")
public class Disposal extends OrganisationRecord {
    public enum Status { DRAFT, PENDING_APPROVAL, APPROVED, REJECTED, EXECUTED, CANCELLED }

    public enum SourceType { ASSET, WORK_ORDER, EXIT, TRANSFER }

    public enum Method { SALE, AUCTION, TENDER, SCRAP, DONATION, TRADE_IN, WRITE_OFF, DESTROYED, TRANSFER }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.DRAFT;

    public static final String _sourceType = "sourceType";
    @Enumerated(EnumType.STRING)
    @Column(name = "source_type")
    private SourceType sourceType;

    public static final String _sourceId = "sourceId";
    @Column(name = "source_id")
    private UUID sourceId;

    public static final String _reason = "reason";
    @Column(name = "reason", nullable = false)
    private String reason;

    public static final String _method = "method";
    @Enumerated(EnumType.STRING)
    @Column(name = "method", nullable = false)
    private Method method;

    public static final String _estimatedProceeds = "estimatedProceeds";
    @Column(name = "estimated_proceeds")
    private BigDecimal estimatedProceeds;

    public static final String _actualProceeds = "actualProceeds";
    @Column(name = "actual_proceeds")
    private BigDecimal actualProceeds;

    public static final String _costs = "costs";
    @Column(name = "costs")
    private BigDecimal costs;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency = "GHS";

    public static final String _buyer = "buyer";
    @Column(name = "buyer")
    private String buyer;

    public static final String _disposalDate = "disposalDate";
    @Column(name = "disposal_date")
    private LocalDate disposalDate;

    public static final String _movementId = "movementId";
    @Column(name = "movement_id")
    private UUID movementId;

    public static final String _approvalExtra = "approvalExtra";
    @ColumnTransformer(write = "?::jsonb")
    @Column(name = "approval_extra", columnDefinition = "jsonb", nullable = false)
    private String approvalExtra = "{}";

    public static final String _certificateKey = "certificateKey";
    @Column(name = "certificate_key")
    private String certificateKey;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id")
    private UUID branchId;

    public static final String _requestedByMembershipId = "requestedByMembershipId";
    @Column(name = "requested_by_membership_id")
    private UUID requestedByMembershipId;

    public static final String _executedAt = "executedAt";
    @Column(name = "executed_at")
    private OffsetDateTime executedAt;

    public static final String _cancelReason = "cancelReason";
    @Column(name = "cancel_reason")
    private String cancelReason;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public SourceType getSourceType() {
        return sourceType;
    }

    public void setSourceType(SourceType sourceType) {
        this.sourceType = sourceType;
    }

    public UUID getSourceId() {
        return sourceId;
    }

    public void setSourceId(UUID sourceId) {
        this.sourceId = sourceId;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public Method getMethod() {
        return method;
    }

    public void setMethod(Method method) {
        this.method = method;
    }

    public BigDecimal getEstimatedProceeds() {
        return estimatedProceeds;
    }

    public void setEstimatedProceeds(BigDecimal estimatedProceeds) {
        this.estimatedProceeds = estimatedProceeds;
    }

    public BigDecimal getActualProceeds() {
        return actualProceeds;
    }

    public void setActualProceeds(BigDecimal actualProceeds) {
        this.actualProceeds = actualProceeds;
    }

    public BigDecimal getCosts() {
        return costs;
    }

    public void setCosts(BigDecimal costs) {
        this.costs = costs;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getBuyer() {
        return buyer;
    }

    public void setBuyer(String buyer) {
        this.buyer = buyer;
    }

    public LocalDate getDisposalDate() {
        return disposalDate;
    }

    public void setDisposalDate(LocalDate disposalDate) {
        this.disposalDate = disposalDate;
    }

    public UUID getMovementId() {
        return movementId;
    }

    public void setMovementId(UUID movementId) {
        this.movementId = movementId;
    }

    public String getApprovalExtra() {
        return approvalExtra;
    }

    public void setApprovalExtra(String approvalExtra) {
        this.approvalExtra = approvalExtra;
    }

    public String getCertificateKey() {
        return certificateKey;
    }

    public void setCertificateKey(String certificateKey) {
        this.certificateKey = certificateKey;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public UUID getRequestedByMembershipId() {
        return requestedByMembershipId;
    }

    public void setRequestedByMembershipId(UUID requestedByMembershipId) {
        this.requestedByMembershipId = requestedByMembershipId;
    }

    public OffsetDateTime getExecutedAt() {
        return executedAt;
    }

    public void setExecutedAt(OffsetDateTime executedAt) {
        this.executedAt = executedAt;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    public static QueryBuilder<Disposal> query(EntityManager em) {
        return new QueryBuilder<>(em, Disposal.class);
    }

    public static final String _reservePrice = "reservePrice";
    @Column(name = "reserve_price")
    private java.math.BigDecimal reservePrice;

    public static final String _auctioneer = "auctioneer";
    @Column(name = "auctioneer")
    private String auctioneer;

    public static final String _witnesses = "witnesses";
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.ARRAY)
    @Column(name = "witnesses", nullable = false, columnDefinition = "text[]")
    private java.util.List<String> witnesses = new java.util.ArrayList<>();

    public java.math.BigDecimal getReservePrice() {
        return reservePrice;
    }

    public void setReservePrice(java.math.BigDecimal reservePrice) {
        this.reservePrice = reservePrice;
    }

    public String getAuctioneer() {
        return auctioneer;
    }

    public void setAuctioneer(String auctioneer) {
        this.auctioneer = auctioneer;
    }

    public java.util.List<String> getWitnesses() {
        return witnesses;
    }

    public void setWitnesses(java.util.List<String> witnesses) {
        this.witnesses = witnesses;
    }
}
