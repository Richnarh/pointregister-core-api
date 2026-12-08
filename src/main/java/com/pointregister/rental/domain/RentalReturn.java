package com.pointregister.rental.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A return inspection of a checked-out booking: what came back, when, who checked it, how late. */
@Entity
@Table(name = "rnt_return")
public class RentalReturn extends OrganisationRecord {
    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _bookingId = "bookingId";
    @Column(name = "booking_id", nullable = false)
    private UUID bookingId;

    public static final String _returnedAt = "returnedAt";
    @Column(name = "returned_at", nullable = false)
    private OffsetDateTime returnedAt;

    public static final String _inspectorMembershipId = "inspectorMembershipId";
    @Column(name = "inspector_membership_id")
    private UUID inspectorMembershipId;

    public static final String _daysLate = "daysLate";
    @Column(name = "days_late", nullable = false)
    private int daysLate = 0;

    public static final String _piecesOut = "piecesOut";
    @Column(name = "pieces_out", nullable = false)
    private int piecesOut = 0;

    public static final String _piecesBack = "piecesBack";
    @Column(name = "pieces_back", nullable = false)
    private int piecesBack = 0;

    public static final String _piecesDamaged = "piecesDamaged";
    @Column(name = "pieces_damaged", nullable = false)
    private int piecesDamaged = 0;

    public static final String _piecesMissing = "piecesMissing";
    @Column(name = "pieces_missing", nullable = false)
    private int piecesMissing = 0;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getBookingId() {
        return bookingId;
    }

    public void setBookingId(UUID bookingId) {
        this.bookingId = bookingId;
    }

    public OffsetDateTime getReturnedAt() {
        return returnedAt;
    }

    public void setReturnedAt(OffsetDateTime returnedAt) {
        this.returnedAt = returnedAt;
    }

    public UUID getInspectorMembershipId() {
        return inspectorMembershipId;
    }

    public void setInspectorMembershipId(UUID inspectorMembershipId) {
        this.inspectorMembershipId = inspectorMembershipId;
    }

    public int getDaysLate() {
        return daysLate;
    }

    public void setDaysLate(int daysLate) {
        this.daysLate = daysLate;
    }

    public int getPiecesOut() {
        return piecesOut;
    }

    public void setPiecesOut(int piecesOut) {
        this.piecesOut = piecesOut;
    }

    public int getPiecesBack() {
        return piecesBack;
    }

    public void setPiecesBack(int piecesBack) {
        this.piecesBack = piecesBack;
    }

    public int getPiecesDamaged() {
        return piecesDamaged;
    }

    public void setPiecesDamaged(int piecesDamaged) {
        this.piecesDamaged = piecesDamaged;
    }

    public int getPiecesMissing() {
        return piecesMissing;
    }

    public void setPiecesMissing(int piecesMissing) {
        this.piecesMissing = piecesMissing;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<RentalReturn> query(EntityManager em) {
        return new QueryBuilder<>(em, RentalReturn.class);
    }
}
