package com.pointregister.retail.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.util.UUID;

/** An outlet's profile on a customer site: its trade, the route and representative serving it, how often it is audited. */
@Entity
@Table(name = "rtl_outlet")
public class RetailOutlet extends OrganisationRecord {
    public enum OutletType { SHOP, SUPERMARKET, KIOSK, BAR, RESTAURANT, HOTEL, WHOLESALER, FUEL_STATION, OTHER }

    public static final String _siteId = "siteId";
    @Column(name = "site_id", nullable = false)
    private UUID siteId;

    public static final String _outletType = "outletType";
    @Enumerated(EnumType.STRING)
    @Column(name = "outlet_type", nullable = false)
    private OutletType outletType = OutletType.SHOP;

    public static final String _route = "route";
    @Column(name = "route")
    private String route;

    public static final String _salesRep = "salesRep";
    @Column(name = "sales_rep")
    private String salesRep;

    public static final String _auditDays = "auditDays";
    @Column(name = "audit_days", nullable = false)
    private int auditDays = 90;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getSiteId() {
        return siteId;
    }

    public void setSiteId(UUID siteId) {
        this.siteId = siteId;
    }

    public OutletType getOutletType() {
        return outletType;
    }

    public void setOutletType(OutletType outletType) {
        this.outletType = outletType;
    }

    public String getRoute() {
        return route;
    }

    public void setRoute(String route) {
        this.route = route;
    }

    public String getSalesRep() {
        return salesRep;
    }

    public void setSalesRep(String salesRep) {
        this.salesRep = salesRep;
    }

    public int getAuditDays() {
        return auditDays;
    }

    public void setAuditDays(int auditDays) {
        this.auditDays = auditDays;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<RetailOutlet> query(EntityManager em) {
        return new QueryBuilder<>(em, RetailOutlet.class);
    }
}
