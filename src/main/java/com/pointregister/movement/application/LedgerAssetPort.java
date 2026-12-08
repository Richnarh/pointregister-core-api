package com.pointregister.movement.application;

import com.pointregister.asset.application.AssetCodeService;
import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.catalogue.domain.AssetCategory;
import com.pointregister.factory.CrudService;
import org.springframework.stereotype.Component;

import java.util.*;

/** {@link AssetPort} over the asset ledger and the code registry. */
@Component
class LedgerAssetPort implements AssetPort {
    static final String HOLD_KIND = "MOVEMENT";

    private final AssetLedger ledger;
    private final AssetCodeService codes;
    private final CrudService cs;

    LedgerAssetPort(AssetLedger ledger, AssetCodeService codes, CrudService cs) {
        this.ledger = ledger;
        this.codes = codes;
        this.cs = cs;
    }

    @Override
    public Map<UUID, AssetInfo> requireReachable(Collection<UUID> ids) {
        return infos(ledger.reachable(ids));
    }

    @Override
    public Map<UUID, AssetInfo> read(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        // an asset removed since is left out (the movement still lists it, without its details), without a 404 that
        // would spoil the caller's read transaction; one query for all of them
        return infos(ledger.findExisting(ids));
    }

    @Override
    public void requireFree(Collection<UUID> ids, UUID except) {
        ledger.requireFree(ids, AssetHold.Purpose.MOVE, except == null ? null : HOLD_KIND, except);
    }

    @Override
    public void checkCodeFollows(UUID assetId, UUID toBranchId) {
        codes.checkFollows(assetId, toBranchId);
    }

    @Override
    public UUID apply(UUID assetId, AssetEventType type, Asset.Status status, Asset.Condition condition, Map<String, Object> data) {
        return ledger.apply(assetId, type, AssetLedger.Change.none().withStatus(status).withCondition(condition), data);
    }

    @Override
    public UUID place(UUID assetId, UUID branchId, UUID locationId, Asset.Status status, Asset.Condition condition,
                      AssetEventType type, Map<String, Object> data) {
        AssetLedger.AssetRef before = ledger.find(assetId);
        if (!before.branchId().equals(branchId)) codes.followBranch(assetId, branchId);
        return ledger.apply(assetId, type, AssetLedger.Change.none().withPlace(branchId, locationId).withStatus(status)
                .withCondition(condition), data);
    }

    @Override
    public UUID record(UUID assetId, AssetEventType type, Map<String, Object> data) {
        return ledger.record(assetId, type, data);
    }

    private Map<UUID, AssetInfo> infos(List<AssetLedger.AssetRef> refs) {
        Map<UUID, String> categories = new HashMap<>();
        List<UUID> categoryIds = refs.stream().map(AssetLedger.AssetRef::categoryId).filter(Objects::nonNull).distinct().toList();
        if (!categoryIds.isEmpty()) {
            AssetCategory.query(cs.getEm()).whereIn(AssetCategory._id, categoryIds).list()
                    .forEach(c -> categories.put(c.getId(), c.getName()));
        }
        Map<UUID, AssetInfo> out = new LinkedHashMap<>();
        for (AssetLedger.AssetRef r : refs) {
            out.put(r.id(), new AssetInfo(r.id(), r.code(), r.name(), r.sectorCode(), r.categoryId(), categories.get(r.categoryId()),
                    r.branchId(), r.locationId(), r.custodianMembershipId(), r.status(), r.currentCondition(), r.acquisitionCost(), r.currency()));
        }
        return out;
    }
}
