package com.pointregister.demo.application;

import com.pointregister.access.application.MemberService;
import com.pointregister.access.application.PermissionCatalog;
import com.pointregister.access.domain.Membership;
import com.pointregister.asset.application.AssetService;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.application.AuthService;
import com.pointregister.identity.domain.AppUser;
import com.pointregister.media.application.MediaService;
import com.pointregister.storage.ObjectStorage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.function.Supplier;

/**
 * Demo organisations and their people, made as sign-up and the members screen would make them; and an organisation
 * built on an earlier start read back, so a later part of the demo can be added to it.
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoOrganisations {
    private final CrudService cs;
    private final TransactionTemplate tx;
    private final AuthService auth;
    private final MemberService members;
    private final PermissionCatalog permissions;
    private final MediaService media;
    private final ObjectStorage storage;
    private final AssetService assets;
    private final CategoryService categories;

    DemoOrganisations(CrudService cs, PlatformTransactionManager transactions, AuthService auth, MemberService members,
                      PermissionCatalog permissions, MediaService media, ObjectStorage storage, AssetService assets,
                      CategoryService categories) {
        this.cs = cs;
        this.tx = new TransactionTemplate(transactions);
        this.auth = auth;
        this.members = members;
        this.permissions = permissions;
        this.media = media;
        this.storage = storage;
        this.assets = assets;
        this.categories = categories;
    }

    DemoContext context(String name, String domain, long seed) {
        return new DemoContext(name, domain, seed, permissions, media, storage, assets, categories);
    }

    /** Whether someone signs in with this email already. */
    boolean exists(String email) {
        return Boolean.TRUE.equals(system(() -> cs.sql("SELECT count(*) > 0 FROM app_user WHERE email = :e").param("e", email)
                .scalar(Boolean.class)));
    }

    /** Signs the owner up and starts the organisation; its head office is the branch "head". */
    void start(DemoContext d, String ownerName, String region) {
        system(() -> {
            AppUser user = auth.createPasswordUser(d.email("owner"), ownerName, DemoSeeder.PASSWORD, true);
            Membership owner = auth.startOrganisation(user, d.name, region);
            d.org = owner.getOrganisationId();
            d.branch.put("head", owner.getHomeBranchId());
            d.people.put("owner", new DemoContext.Person("owner", user.getId(), owner.getId(), owner.getRoleCode()));
            return null;
        });
    }

    /** A member with a confirmed email and no second factor, so they sign in at once with the demo password. */
    void person(DemoContext d, String key, String fullName, String role, String home, Membership.BranchScope scope,
                List<String> extraBranches, List<String> sectorCodes) {
        system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            AppUser user = auth.createPasswordUser(d.email(key), fullName, DemoSeeder.PASSWORD, true);
            Membership m = members.addForDemo(d.org, user.getId(), role, d.branch.get(home), scope,
                    extraBranches.stream().map(d.branch::get).toList(), sectorCodes);
            d.people.put(key, new DemoContext.Person(key, user.getId(), m.getId(), role));
            return null;
        });
    }

    /**
     * A tester's own sign-in as a second owner of the organisation (all branches, all sectors), with the demo password and
     * no second factor; added once. Someone who already signs in with this email keeps their password and is only made
     * an owner here.
     */
    boolean tester(DemoContext d, String email, String fullName) {
        return Boolean.TRUE.equals(system(() -> {
            UUID userId = cs.sql("SELECT id FROM app_user WHERE email = :e").param("e", email).scalar(UUID.class);
            TenantSession.bind(cs.getEm(), d.org, null);
            if (userId != null && Boolean.TRUE.equals(cs.sql("""
                            SELECT count(*) > 0 FROM membership
                            WHERE organisation_id = :org AND user_id = :u AND deleted_at IS NULL""")
                    .param("org", d.org).param("u", userId).scalar(Boolean.class))) return false;
            if (userId == null) userId = auth.createPasswordUser(email, fullName, DemoSeeder.PASSWORD, true).getId();
            members.addForDemo(d.org, userId, "OWNER", d.branch.get("head"), Membership.BranchScope.ALL, List.of(), List.of());
            return true;
        }));
    }

    /**
     * Verified, as the platform's review would leave it (transfers between organisations need it), and listed in the
     * directory.
     */
    void verify(DemoContext d) {
        system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            // demo only: the platform's review (PlatformService) needs a platform admin and the documents
            cs.sql("""
                            UPDATE organisation SET verification_status = 'VERIFIED', updated_at = now(), updated_by = 'demo-data',
                                   version = version + 1
                            WHERE id = :id AND verification_status <> 'VERIFIED'""").param("id", d.org).update();
            return null;
        });
    }

    /** The organisation's code, which another organisation types to send it a transfer. */
    String code(DemoContext d) {
        return system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return cs.sql("SELECT code FROM organisation WHERE id = :id").param("id", d.org).scalar(String.class);
        });
    }

    /**
     * Reads back an organisation built on an earlier start: its people (by their demo emails), branches (by code; the
     * head office as "head"), rooms (by code) and assets, so the parts added since can be built on it.
     */
    void load(DemoContext d, Map<String, String> branchCodes, Map<String, String> roomCodes) {
        system(() -> {
            // the owner first (app_user has no row security), then their membership as they would see it signed in
            UUID owner = cs.sql("SELECT id FROM app_user WHERE email = :e").param("e", d.email("owner")).scalar(UUID.class);
            if (owner == null) throw new IllegalStateException("No user " + d.email("owner"));
            TenantSession.bind(cs.getEm(), null, owner);
            UUID org = cs.sql("""
                            SELECT organisation_id FROM membership
                            WHERE user_id = :u AND role_code = 'OWNER' AND deleted_at IS NULL LIMIT 1""")
                    .param("u", owner).scalar(UUID.class);
            if (org == null) throw new IllegalStateException("No organisation owned by " + d.email("owner"));
            d.org = org;
            TenantSession.bind(cs.getEm(), org, null);
            for (Object[] r : rows(cs.sql("""
                            SELECT u.email AS email, u.id AS user_id, m.id AS membership_id, m.role_code AS role_code, m.home_branch_id AS home_branch_id FROM membership m JOIN app_user u ON u.id = m.user_id
                            WHERE m.organisation_id = :org AND m.deleted_at IS NULL AND u.email LIKE :domain""")
                    .param("org", org).param("domain", "%" + d.domain).list(x -> new Object[]{x.getString(0), x.get(1), x.get(2), x.getString(3), x.get(4)}))) {
                String key = ((String) r[0]).substring(0, ((String) r[0]).length() - d.domain.length());
                d.people.put(key, new DemoContext.Person(key, (UUID) r[1], (UUID) r[2], (String) r[3]));
                if ("owner".equals(key)) d.branch.put("head", (UUID) r[4]);
            }
            Map<String, UUID> byCode = new HashMap<>();
            cs.sql("SELECT code, id FROM branch WHERE organisation_id = :org AND code IS NOT NULL AND deleted_at IS NULL").param("org", org)
                    .list(x -> byCode.put(x.getString(0), (UUID) x.get(1)));
            branchCodes.forEach((key, code) -> {
                if (byCode.containsKey(code)) d.branch.put(key, byCode.get(code));
            });
            Map<String, UUID> rooms = new HashMap<>();
            cs.sql("SELECT code, id FROM location WHERE organisation_id = :org AND code IS NOT NULL AND deleted_at IS NULL").param("org", org)
                    .list(x -> rooms.put(x.getString(0), (UUID) x.get(1)));
            roomCodes.forEach((key, code) -> {
                if (rooms.containsKey(code)) d.room.put(key, rooms.get(code));
            });
            return null;
        });
        List<UUID> ids = system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return cs.sql("SELECT id FROM asset WHERE organisation_id = :org AND deleted_at IS NULL ORDER BY created_at, id")
                    .param("org", d.org).list(x -> (UUID) x.get(0));
        });
        d.as("owner", () -> ids.forEach(id -> d.created.add(assets.get(id))));
    }

    /** Whether the organisation has a row in this table already (each part of the demo is added once). */
    boolean has(DemoContext d, String table) {
        if (!table.matches("[a-z_]+")) throw new IllegalArgumentException(table);
        return Boolean.TRUE.equals(system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return cs.sql("SELECT count(*) > 0 FROM " + table + " WHERE organisation_id = :org").param("org", d.org).scalar(Boolean.class);
        }));
    }

    /** Whether the organisation has a branch with this code. */
    boolean hasBranchCode(DemoContext d, String code) {
        return Boolean.TRUE.equals(system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return cs.sql("SELECT count(*) > 0 FROM branch WHERE organisation_id = :org AND code = :c").param("org", d.org).param("c", code)
                    .scalar(Boolean.class);
        }));
    }

    /** Whether an asset of this name is on the organisation's register. */
    boolean hasAsset(DemoContext d, String name) {
        return Boolean.TRUE.equals(system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return cs.sql("SELECT count(*) > 0 FROM asset WHERE organisation_id = :org AND name = :n").param("org", d.org).param("n", name)
                    .scalar(Boolean.class);
        }));
    }

    /**
     * Demo only: gives a work order a history on the day the demo is built (the services always stamp now). Its opening
     * (created, assigned, started, the SLA due times) and its downtime's start move {@code openedHoursAgo} into the past;
     * its completion and the downtime's end {@code finishedHoursAgo} (null: still running). The resolution result is
     * worked out again from the new times.
     */
    void backdateWork(DemoContext d, UUID workOrder, int openedHoursAgo, Integer finishedHoursAgo) {
        system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            int done = finishedHoursAgo == null ? 0 : finishedHoursAgo;
            cs.sql("""
                            UPDATE work_order SET created_at = created_at - make_interval(hours => :o), assigned_at = assigned_at - make_interval(hours => :o),
                                response_due_at = response_due_at - make_interval(hours => :o), completion_due_at = completion_due_at - make_interval(hours => :o),
                                started_at = started_at - make_interval(hours => :o), completed_at = completed_at - make_interval(hours => :f),
                                closed_at = closed_at - make_interval(hours => :f),
                                sla_resolution_met = CASE WHEN completed_at IS NULL THEN sla_resolution_met
                                    ELSE completed_at - make_interval(hours => :f) <= completion_due_at - make_interval(hours => :o) END
                            WHERE organisation_id = :org AND id = :id""")
                    .param("o", openedHoursAgo).param("f", done).param("org", d.org).param("id", workOrder).update();
            return cs.sql("""
                            UPDATE downtime SET started_at = started_at - make_interval(hours => :o), ended_at = ended_at - make_interval(hours => :f),
                                hours = CASE WHEN ended_at IS NULL THEN NULL
                                    ELSE round(CAST(EXTRACT(EPOCH FROM ((ended_at - make_interval(hours => :f)) - (started_at - make_interval(hours => :o)))) / 3600 AS numeric), 2) END
                            WHERE organisation_id = :org AND work_order_id = :id""")
                    .param("o", openedHoursAgo).param("f", done).param("org", d.org).param("id", workOrder).update();
        });
    }

    /** Demo only: moves an inspection's start and completion {@code hoursAgo} into the past (the services always stamp now). */
    void backdateInspection(DemoContext d, UUID inspection, int hoursAgo) {
        system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return cs.sql("""
                            UPDATE inspection SET started_at = started_at - make_interval(hours => :h), completed_at = completed_at - make_interval(hours => :h),
                                created_at = created_at - make_interval(hours => :h)
                            WHERE organisation_id = :org AND id = :id""")
                    .param("h", hoursAgo).param("org", d.org).param("id", inspection).update();
        });
    }

    /** Demo only: sets rows' own times back (the services always stamp now); {@code params}: name, value, ... */
    void stamp(DemoContext d, String sql, Object... params) {
        system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            var q = cs.sql(sql);
            for (int i = 0; i < params.length; i += 2) q = q.param((String) params[i], params[i + 1]);
            return q.update();
        });
    }

    /** Demo only: runs {@code work} in a transaction bound to the organisation, as a job does (no member signed in). */
    <T> T inOrganisation(DemoContext d, Supplier<T> work) {
        return system(() -> {
            TenantSession.bind(cs.getEm(), d.org, null);
            return work.get();
        });
    }

    private static <T> List<T> rows(List<T> list) {
        return list;
    }

    private <T> T system(Supplier<T> work) {
        return SystemContext.run(() -> tx.execute(s -> work.get()));
    }
}
