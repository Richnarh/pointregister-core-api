package com.pointregister.hospitality.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A guest room: a ROOM location with its number, type, beds and how often it is checked. */
@Entity
@Table(name = "htl_room")
public class HotelRoom extends OrganisationRecord {
    public enum RoomType { STANDARD, DELUXE, SUITE, EXECUTIVE, FAMILY }

    public static final String _locationId = "locationId";
    @Column(name = "location_id", nullable = false)
    private UUID locationId;

    public static final String _roomNumber = "roomNumber";
    @Column(name = "room_number", nullable = false)
    private String roomNumber;

    public static final String _roomType = "roomType";
    @Enumerated(EnumType.STRING)
    @Column(name = "room_type", nullable = false)
    private RoomType roomType = RoomType.STANDARD;

    public static final String _beds = "beds";
    @Column(name = "beds", nullable = false)
    private int beds = 1;

    public static final String _checklistDays = "checklistDays";
    @Column(name = "checklist_days", nullable = false)
    private int checklistDays = 7;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getLocationId() {
        return locationId;
    }

    public void setLocationId(UUID locationId) {
        this.locationId = locationId;
    }

    public String getRoomNumber() {
        return roomNumber;
    }

    public void setRoomNumber(String roomNumber) {
        this.roomNumber = roomNumber;
    }

    public RoomType getRoomType() {
        return roomType;
    }

    public void setRoomType(RoomType roomType) {
        this.roomType = roomType;
    }

    public int getBeds() {
        return beds;
    }

    public void setBeds(int beds) {
        this.beds = beds;
    }

    public int getChecklistDays() {
        return checklistDays;
    }

    public void setChecklistDays(int checklistDays) {
        this.checklistDays = checklistDays;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<HotelRoom> query(EntityManager em) {
        return new QueryBuilder<>(em, HotelRoom.class);
    }
}
