package com.pointregister.asset.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.MemberService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.location.application.LocationService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

/** Holds and the checks made before anything is written. Mockito only. */
class AssetLedgerTest {
    CrudService cs = mock(CrudService.class);
    EntityManager em = mock(EntityManager.class);
    AssetHold movements = mock(AssetHold.class);
    AssetHold stocktakes = mock(AssetHold.class);
    AssetLedger ledger = new AssetLedger(cs, mock(AccessService.class), mock(LocationService.class), mock(MemberService.class),
            List.of(movements, stocktakes), mock(AssetCodeService.class), mock(org.springframework.beans.factory.ObjectProvider.class));
    UUID a1 = UUID.randomUUID();
    UUID a2 = UUID.randomUUID();
    UUID mv = UUID.randomUUID();

    @Test
    void freeAssetsPass() {
        when(movements.holds(anyCollection(), any())).thenReturn(List.of());
        when(stocktakes.holds(anyCollection(), any())).thenReturn(List.of());
        ledger.requireFree(List.of(a1, a2), AssetHold.Purpose.MOVE, null, null);
        ledger.requireFree(List.of(), AssetHold.Purpose.MOVE, null, null);
        verify(movements).holds(List.of(a1, a2), AssetHold.Purpose.MOVE);
    }

    @Test
    void aHeldAssetIsRefusedWithWhatHoldsIt() {
        when(movements.holds(anyCollection(), any())).thenReturn(List.of(new AssetHold.Held(a1, "MOVEMENT", mv, "MV-2026-00042")));
        when(stocktakes.holds(anyCollection(), any())).thenReturn(List.of());
        assertThatThrownBy(() -> ledger.requireFree(List.of(a1, a2), AssetHold.Purpose.DISPOSE, null, null))
                .isInstanceOfSatisfying(ApiError.class, e -> {
                    assertThat(e.getDetails()).isEqualTo("ASSET_HELD");
                    assertThat(e.getMessage()).contains("movement MV-2026-00042");
                    assertThat((List<?>) e.getData()).hasSize(1);
                    assertThat(((Map<?, ?>) ((List<?>) e.getData()).getFirst()).get("assetId")).isEqualTo(a1);
                });
    }

    @Test
    void theCallersOwnHoldIsIgnored() {
        when(movements.holds(anyCollection(), any())).thenReturn(List.of(new AssetHold.Held(a1, "MOVEMENT", mv, "MV-2026-00042")));
        when(stocktakes.holds(anyCollection(), any())).thenReturn(List.of(new AssetHold.Held(a2, "STOCKTAKE", UUID.randomUUID(), "Q4")));
        // the movement's own receipt is not blocked by itself, but still by the stock-take
        assertThatThrownBy(() -> ledger.requireFree(List.of(a1, a2), AssetHold.Purpose.MOVE, "MOVEMENT", mv))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getMessage()).contains("stocktake Q4"));
        when(stocktakes.holds(anyCollection(), any())).thenReturn(List.of());
        ledger.requireFree(List.of(a1, a2), AssetHold.Purpose.MOVE, "MOVEMENT", mv);
    }

    @Test
    void severalHoldsAreCounted() {
        when(movements.holds(anyCollection(), any())).thenReturn(List.of(new AssetHold.Held(a1, "MOVEMENT", mv, "MV-1"),
                new AssetHold.Held(a2, "MOVEMENT", mv, "MV-1")));
        when(stocktakes.holds(anyCollection(), any())).thenReturn(List.of());
        assertThatThrownBy(() -> ledger.requireFree(List.of(a1, a2), AssetHold.Purpose.MOVE, null, null))
                .hasMessageContaining("2 of these assets");
    }

    @Test
    void aDisposedAssetIsNotChanged() {
        Asset a = asset(Asset.Status.DISPOSED);
        assertThatThrownBy(() -> ledger.apply(a.getId(), AssetEventType.MOVED, AssetLedger.Change.none().withStatus(Asset.Status.IN_USE), null))
                .extracting("details").isEqualTo("ASSET_DISPOSED");
        verify(cs, never()).save(any());
    }

    @Test
    void aStatusMoveMustBeAllowed() {
        Asset a = asset(Asset.Status.MISSING);
        assertThatThrownBy(() -> ledger.apply(a.getId(), AssetEventType.MOVEMENT_DISPATCHED,
                AssetLedger.Change.none().withStatus(Asset.Status.IN_TRANSIT), null))
                .extracting("details").isEqualTo("STATUS_TRANSITION_NOT_ALLOWED");
        verify(cs, never()).save(any());
    }

    @Test
    void anUnknownAssetIsNotFound() {
        when(cs.getEm()).thenReturn(em);
        assertThatThrownBy(() -> ledger.apply(UUID.randomUUID(), AssetEventType.MOVED, null, null))
                .extracting("details").isEqualTo("ASSET_NOT_FOUND");
    }

    @Test
    void changeHelpers() {
        UUID branch = UUID.randomUUID();
        AssetLedger.Change c = AssetLedger.Change.none().withPlace(branch, null).withCustodian(null).withStatus(Asset.Status.IN_STORE);
        assertThat(c.branchId()).isEqualTo(branch);
        assertThat(c.clearLocation()).isTrue();
        assertThat(c.clearCustodian()).isTrue();
        assertThat(c.status()).isEqualTo(Asset.Status.IN_STORE);
        UUID room = UUID.randomUUID();
        assertThat(AssetLedger.Change.none().withPlace(null, room).clearLocation()).isFalse();
    }

    private Asset asset(Asset.Status status) {
        Asset a = new Asset();
        a.setId(UUID.randomUUID());
        a.setStatus(status);
        when(cs.getEm()).thenReturn(em);
        when(em.find(Asset.class, a.getId(), LockModeType.PESSIMISTIC_WRITE)).thenReturn(a);
        return a;
    }
}
