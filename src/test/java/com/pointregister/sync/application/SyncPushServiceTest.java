package com.pointregister.sync.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.ConditionService;
import com.pointregister.asset.application.EvidenceService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.factory.Row;
import com.pointregister.movement.application.MovementService;
import com.pointregister.stocktake.application.StocktakeService;
import com.pointregister.sync.domain.Device;
import com.pointregister.utils.RequestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The push loop: one result per action, in order, whatever happens to the others. Mockito only. */
class SyncPushServiceTest {
    static final JsonMapper JSON = JsonMapper.builder().build();

    CrudService cs = mock(CrudService.class);
    @SuppressWarnings("unchecked")
    QueryBuilder<Row> sql = mock(QueryBuilder.class, RETURNS_SELF);
    AccessService access = mock(AccessService.class);
    DeviceService devices = mock(DeviceService.class);
    AssetService assets = mock(AssetService.class);
    com.pointregister.transfer.application.TransferService transfers = mock(com.pointregister.transfer.application.TransferService.class);
    com.pointregister.transfer.application.TransferHandoverService handover =
            mock(com.pointregister.transfer.application.TransferHandoverService.class);
    com.pointregister.transfer.application.TransferReceiving receiving = mock(com.pointregister.transfer.application.TransferReceiving.class);
    StocktakeService stocktakes = mock(StocktakeService.class);
    com.pointregister.geo.application.GeoService geo = mock(com.pointregister.geo.application.GeoService.class);
    com.pointregister.inspection.application.InspectionService inspections = mock(com.pointregister.inspection.application.InspectionService.class);
    com.pointregister.site.application.SiteService sites = mock(com.pointregister.site.application.SiteService.class);
    com.pointregister.biological.application.BiologicalService biological = mock(com.pointregister.biological.application.BiologicalService.class);
    SyncPushService service = new SyncPushService(cs, access, devices, assets, mock(EvidenceService.class),
            mock(ConditionService.class), stocktakes, mock(MovementService.class), transfers, handover, receiving,
            mock(com.pointregister.maintenance.application.FaultRequestService.class),
            mock(com.pointregister.maintenance.application.MeterReadingService.class),
            mock(com.pointregister.maintenance.application.WorkOrderService.class),
            mock(com.pointregister.maintenance.application.WorkOrderCostService.class),
            geo, inspections, sites, biological,
            mock(PlatformTransactionManager.class));
    UUID deviceId = UUID.randomUUID();
    Device device = new Device();

    @BeforeEach
    void signIn() {
        var auth = new UsernamePasswordAuthenticationToken("u", null, List.of());
        auth.setDetails(new RequestContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "FIELD_OFFICER", List.of("pwd"),
                Instant.now(), false, Instant.now(), null));
        SecurityContextHolder.getContext().setAuthentication(auth);
        device.setId(deviceId);
        when(devices.own(deviceId)).thenReturn(device);
        when(cs.sql(anyString())).thenReturn(sql);
        // every key is new: the claim inserts its row
        when(sql.update()).thenReturn(1);
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    SyncPushService.Action action(String type, String key, UUID entity, String data) {
        return new SyncPushService.Action(type, key, entity, null, data == null ? null : JSON.readTree(data), OffsetDateTime.now(), null);
    }

    @Test
    void anEmptyOrOversizedPushIsRefused() {
        assertThatThrownBy(() -> service.push(deviceId, new SyncPushService.Push(List.of()), "1.0.0"))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("ACTIONS_REQUIRED"));
        List<SyncPushService.Action> many = Collections.nCopies(201, action("ASSET_CREATE", "key-00000001", UUID.randomUUID(), "{}"));
        assertThatThrownBy(() -> service.push(deviceId, new SyncPushService.Push(many), "1.0.0"))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("TOO_MANY_ACTIONS"));
    }

    @Test
    void eachActionGetsItsOwnResultInOrder() {
        when(access.can(anyString())).thenReturn(false);
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                action("ASSET_CREATE", "short", UUID.randomUUID(), "{}"),
                action("TELEPORT", "key-00000002", UUID.randomUUID(), "{}"),
                action("TRANSFER_DISPATCH_SCAN", "key-00000003", UUID.randomUUID(), "{}"),
                action("ASSET_CREATE", "key-00000004", UUID.randomUUID(), "{}"))), "1.0.0");
        assertThat(result.results()).extracting(SyncPushService.ActionResult::errorCode)
                .containsExactly("IDEMPOTENCY_KEY_INVALID", "ACTION_TYPE_INVALID", "FORBIDDEN", "FORBIDDEN");
        assertThat(result.results()).extracting(SyncPushService.ActionResult::result).containsOnly("rejected");
        assertThat(result.counts()).containsEntry("rejected", 4L);
        verify(devices, atLeastOnce()).seen(device, "1.0.0");
    }

    // ---- transfers between organisations

    com.pointregister.transfer.application.TransferService.TransferView transferAt(long version, String status) {
        var v = mock(com.pointregister.transfer.application.TransferService.TransferView.class);
        when(v.version()).thenReturn(version);
        when(v.status()).thenReturn(com.pointregister.transfer.domain.OrgTransfer.Status.valueOf(status));
        return v;
    }

    @Test
    void aTransferIsScannedOutAtItsCurrentVersion() {
        when(access.can("TRANSFER_DISPATCH")).thenReturn(true);
        UUID id = UUID.randomUUID();
        var current = transferAt(3, "ACCEPTED");
        when(transfers.get(id)).thenReturn(current);
        var after = transferAt(4, "IN_TRANSIT");
        when(handover.dispatch(eq(id), any())).thenReturn(after);
        var a = new SyncPushService.Action("TRANSFER_DISPATCH_SCAN", "key-00000020", id, null,
                JSON.readTree("{\"items\": [{\"code\": \"DESK-00001\", \"condition\": \"GOOD\"}]}"), OffsetDateTime.now(),
                new SyncPushService.Gps(5.6, -0.2, 8.0));
        var r = service.push(deviceId, new SyncPushService.Push(List.of(a)), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("applied");
        assertThat(r.version()).isEqualTo(4L);
        verify(handover).dispatch(eq(id), argThat(d -> d.version() == 3L && d.items().size() == 1
                && "DESK-00001".equals(d.items().getFirst().code()) && d.latitude() == 5.6 && d.longitude() == -0.2));
    }

    @Test
    void aTransferIsScannedInOutsideThePushsTransaction() {
        when(access.can("TRANSFER_RECEIVE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        var current = transferAt(7, "IN_TRANSIT");
        when(transfers.get(id)).thenReturn(current);
        var after = transferAt(8, "COMPLETED");
        when(handover.receive(eq(id), any())).thenReturn(after);
        var a = action("TRANSFER_RECEIVE_SCAN", "key-00000021", id, "{\"items\": [{\"code\": \"DESK-00001\", \"outcome\": \"RECEIVED\"}]}");
        var r = service.push(deviceId, new SyncPushService.Push(List.of(a)), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("applied");
        assertThat(r.version()).isEqualTo(8L);
        verify(handover).receive(eq(id), argThat(rc -> rc.version() == 7L && rc.items().getFirst().outcome()
                == com.pointregister.transfer.application.TransferHandoverService.Outcome.RECEIVED));
        // the key is claimed as pending first, in its own transaction
        verify(sql).param("error", SyncPushService.PENDING);
    }

    /** The receiver's preview of a transfer whose one item (sender's code DESK-00001) is now {@code status}. */
    void itemNow(UUID id, String transferStatus, String status) {
        var item = new com.pointregister.transfer.application.TransferReceiving.PreviewItem(UUID.randomUUID(),
                JSON.readTree("{\"externalCode\": \"DESK-00001\"}"), null,
                com.pointregister.transfer.domain.OrgTransferItem.Status.valueOf(status), null, null, null, null, null, null, false,
                null, null, List.of());
        var preview = new com.pointregister.transfer.application.TransferReceiving.Preview(transferAt(9, transferStatus), List.of(item));
        when(receiving.preview(id)).thenReturn(preview);
    }

    void pendingSince(OffsetDateTime since) {
        when(sql.update()).thenReturn(0, 1);
        when(sql.first(any())).thenReturn(Optional.of(new Object[]{"REJECTED", null, SyncPushService.PENDING, since}));
    }

    @Test
    void aReceiptWhoseAnswerWasLostIsADuplicate() {
        when(access.can("TRANSFER_RECEIVE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        var view = transferAt(9, "IN_TRANSIT");
        when(transfers.get(id)).thenReturn(view);
        // claimed long ago and never answered: the earlier try was cut short, but its receipt is on the transfer
        pendingSince(OffsetDateTime.now().minusMinutes(30));
        itemNow(id, "IN_TRANSIT", "RECEIVED");
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("TRANSFER_RECEIVE_SCAN", "key-00000022", id,
                "{\"items\": [{\"code\": \"desk-00001\"}]}"))), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("duplicate");
        verify(handover, never()).receive(any(), any());
    }

    @Test
    void aReceiptCutShortBeforeItGotThroughRunsAgain() {
        when(access.can("TRANSFER_RECEIVE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        var view = transferAt(9, "IN_TRANSIT");
        when(transfers.get(id)).thenReturn(view);
        pendingSince(OffsetDateTime.now().minusMinutes(30));
        // the item was reported short elsewhere, not received as this line says: the receipt did not get through
        itemNow(id, "IN_TRANSIT", "SHORT");
        when(handover.receive(eq(id), any())).thenThrow(new ApiError(org.springframework.http.HttpStatus.CONFLICT, "Already.",
                "ITEM_ALREADY_RECEIVED"));
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("TRANSFER_RECEIVE_SCAN", "key-00000024", id,
                "{\"items\": [{\"code\": \"DESK-00001\"}]}"))), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("rejected");
        assertThat(r.errorCode()).isEqualTo("ITEM_ALREADY_RECEIVED");
    }

    @Test
    void aCompletedTransferMeansTheLastBatchGotThrough() {
        when(access.can("TRANSFER_RECEIVE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        var view = transferAt(10, "COMPLETED");
        when(transfers.get(id)).thenReturn(view);
        pendingSince(OffsetDateTime.now().minusMinutes(30));
        itemNow(id, "COMPLETED", "RECEIVED");
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("TRANSFER_RECEIVE_SCAN", "key-00000025", id,
                "{\"items\": [{\"code\": \"DESK-00001\"}]}"))), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("duplicate");
    }

    @Test
    void theSameReceiptSentWhileItRunsIsToldToWait() {
        when(access.can("TRANSFER_RECEIVE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        pendingSince(OffsetDateTime.now().minusSeconds(20));
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("TRANSFER_RECEIVE_SCAN", "key-00000026", id,
                "{\"items\": [{\"code\": \"DESK-00001\"}]}"))), "1.0.0").results().getFirst();
        assertThat(r.errorCode()).isEqualTo("ACTION_IN_PROGRESS");
        verify(handover, never()).receive(any(), any());
    }

    @Test
    void theDeviceIsRecordedOnlyByItsOwnOrganisation() {
        UUID mine = UUID.randomUUID();
        var c = new com.pointregister.utils.DeviceContext(mine, UUID.randomUUID(), "key-1", OffsetDateTime.now(), 5.6, -0.2, null);
        assertThat(c.recordedBy(mine)).isTrue();
        assertThat(c.recordedBy(UUID.randomUUID())).isFalse();
    }

    @Test
    void aReceiptAlreadyMadeUnderAnotherKeyIsStillRejected() {
        when(access.can("TRANSFER_RECEIVE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        var current = transferAt(8, "IN_TRANSIT");
        when(transfers.get(id)).thenReturn(current);
        when(handover.receive(eq(id), any())).thenThrow(new ApiError(org.springframework.http.HttpStatus.CONFLICT, "Already.",
                "ITEM_ALREADY_RECEIVED"));
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("TRANSFER_RECEIVE_SCAN", "key-00000023", id,
                "{\"items\": [{\"code\": \"DESK-00001\"}]}"))), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("rejected");
        assertThat(r.errorCode()).isEqualTo("ITEM_ALREADY_RECEIVED");
    }

    @Test
    void anActionAlreadyAppliedIsADuplicate() {
        when(sql.update()).thenReturn(0);
        when(sql.first(any())).thenReturn(Optional.of(new Object[]{"APPLIED", 3L}));
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                action("ASSET_CREATE", "key-00000005", UUID.randomUUID(), "{}"))), "1.0.0");
        SyncPushService.ActionResult r = result.results().getFirst();
        assertThat(r.result()).isEqualTo("duplicate");
        assertThat(r.version()).isEqualTo(3L);
        verifyNoInteractions(assets);
    }

    @Test
    void aDeviceTimeTooFarAheadIsRejected() {
        var a = new SyncPushService.Action("ASSET_CREATE", "key-00000006", UUID.randomUUID(), null, JSON.readTree("{}"),
                OffsetDateTime.now().plusDays(2), null);
        var r = service.push(deviceId, new SyncPushService.Push(List.of(a)), "1.0.0").results().getFirst();
        assertThat(r.errorCode()).isEqualTo("OCCURRED_AT_IN_FUTURE");
    }

    @Test
    void anAssetAlreadyRegisteredUnderAnotherKeyIsADuplicate() {
        when(access.can("ASSET_CREATE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        when(assets.values(id)).thenReturn(new AssetService.Values(Map.of(), 2));
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("ASSET_CREATE", "key-00000007", id, "{}"))), "1.0.0")
                .results().getFirst();
        assertThat(r.result()).isEqualTo("duplicate");
        verify(assets, never()).create(any(UUID.class), any());
    }

    @Test
    void aTypedCodeInUseIsHeldForReview() {
        when(access.can("ASSET_CREATE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        when(assets.values(id)).thenThrow(new ApiError(org.springframework.http.HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND"));
        when(assets.create(eq(id), any())).thenThrow(new ApiError(org.springframework.http.HttpStatus.CONFLICT, "Taken.", "ASSET_CODE_TAKEN"));
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("ASSET_CREATE", "key-00000008", id,
                "{\"name\": \"Desk\", \"code\": \"DESK-1\"}"))), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("rejected");
        assertThat(r.errorCode()).isEqualTo("CODE_IN_USE");
        // the rejection is recorded with held = true
        verify(sql).param("held", true);
    }

    @Test
    void unknownFieldsInTheDataAreRefused() {
        when(access.can("ASSET_CREATE")).thenReturn(true);
        UUID id = UUID.randomUUID();
        when(assets.values(id)).thenThrow(new ApiError(org.springframework.http.HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND"));
        var r = service.push(deviceId, new SyncPushService.Push(List.of(action("ASSET_CREATE", "key-00000009", id,
                "{\"nme\": \"Desk\"}"))), "1.0.0").results().getFirst();
        assertThat(r.errorCode()).isEqualTo("DATA_INVALID");
    }

    @Test
    void anEditOfAFieldChangedOnTheServerKeepsTheServersValueAndFlagsTheAsset() {
        when(access.can("ASSET_EDIT")).thenReturn(true);
        UUID id = UUID.randomUUID();
        when(assets.values(id)).thenReturn(new AssetService.Values(Map.of("name", "Desk (server)", "description", "old"), 6));
        when(assets.changedSince(id, 4, deviceId)).thenReturn(Set.of("name"));
        when(assets.update(eq(id), any())).thenReturn(mock(AssetService.AssetView.class));
        var a = new SyncPushService.Action("ASSET_UPDATE", "key-00000010", id, 4L,
                JSON.readTree("{\"name\": \"Desk (device)\", \"description\": \"new\"}"), OffsetDateTime.now(), null);
        var r = service.push(deviceId, new SyncPushService.Push(List.of(a)), "1.0.0").results().getFirst();
        assertThat(r.result()).isEqualTo("conflict");
        assertThat(r.conflictIds()).hasSize(1);
        // the field not changed on the server is applied; the clashing one is kept for review
        verify(assets).update(eq(id), argThat(c -> "new".equals(c.description()) && c.name() == null));
        verify(cs).save(argThat((Object o) -> o instanceof com.pointregister.sync.domain.SyncConflict sc && sc.getField().equals("name")));
        verify(assets).flagForSyncReview(eq(id), any());
    }

    @Test
    void theReceiverNeverSeesTheSendersAsset() {
        String receiverPart = SyncFeed.TRANSFER_ITEM_DATA.substring(SyncFeed.TRANSFER_ITEM_DATA.indexOf("ELSE"));
        assertThat(receiverPart).doesNotContain("source_asset_id");
        assertThat(SyncFeed.TRANSFER_DATA.substring(SyncFeed.TRANSFER_DATA.indexOf("ELSE"))).doesNotContain("sender_branch_id")
                .doesNotContain("movement_id");
        assertThat(SyncFeed.TABLES).extracting(SyncFeed.Table::entity).contains("org_transfer", "org_transfer_item");
    }

    @Test
    void numbersAreTheSameByValue() {
        assertThat(SyncPushService.same(JSON.readTree("12.50"), JSON.readTree("12.5"))).isTrue();
        assertThat(SyncPushService.same(JSON.readTree("\"a\""), JSON.readTree("\"a\""))).isTrue();
        assertThat(SyncPushService.same(JSON.readTree("null"), null)).isTrue();
        assertThat(SyncPushService.same(JSON.readTree("\"a\""), JSON.readTree("null"))).isFalse();
    }

    @Test
    void rowColumnsAreNamedAsTheApiNamesThem() {
        assertThat(SyncChangesService.camel("acquisition_cost")).isEqualTo("acquisitionCost");
        assertThat(SyncChangesService.camel("id")).isEqualTo("id");
        assertThat(SyncChangesService.data("{\"branch_id\": 1, \"name\": \"x\"}").propertyNames()).containsExactly("branchId", "name");
    }

    // ---- offline counts and the Phase 9 blocks

    SyncPushService.Action at(String type, String key, UUID entity, String data, SyncPushService.Gps gps) {
        return new SyncPushService.Action(type, key, entity, null, data == null ? null : JSON.readTree(data),
                OffsetDateTime.parse("2026-12-01T09:30:00Z"), gps);
    }

    @Test
    void aScanGivesTheAssetThePhonesPositionWhenItIsUsable() {
        when(access.can("STOCKTAKE_COUNT")).thenReturn(true);
        UUID stocktake = UUID.randomUUID(), asset = UUID.randomUUID();
        when(stocktakes.scan(eq(stocktake), any())).thenReturn(new StocktakeService.ScanResult(List.of(new StocktakeService.ScanOut(
                "k", com.pointregister.stocktake.domain.StocktakeScan.Outcome.FOUND, asset, "DSK-1", "Desk",
                com.pointregister.stocktake.domain.StocktakeLine.Result.FOUND)), java.util.Map.of()));
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                at("STOCKTAKE_SCAN", "scan-00000001", stocktake, "{\"code\": \"DSK-1\"}", new SyncPushService.Gps(6.6873, -1.6241, 5.0)),
                at("STOCKTAKE_SCAN", "scan-00000002", stocktake, "{\"code\": \"DSK-1\"}", new SyncPushService.Gps(6.6873, -1.6241, 4000.0)),
                at("STOCKTAKE_SCAN", "scan-00000003", stocktake, "{\"code\": \"DSK-1\"}", new SyncPushService.Gps(95.0, 0.0, null)),
                at("STOCKTAKE_SCAN", "scan-00000004", stocktake, "{\"code\": \"DSK-1\"}", null))), "2.4.1");
        assertThat(result.results()).extracting(SyncPushService.ActionResult::result).containsOnly("applied");
        // only the first: a fix worse than a kilometre, a latitude out of range and no fix at all leave the position alone
        verify(geo, times(1)).seen(asset, java.math.BigDecimal.valueOf(6.6873), java.math.BigDecimal.valueOf(-1.6241),
                java.math.BigDecimal.valueOf(5.0), com.pointregister.geo.domain.AssetPosition.Source.SCAN,
                OffsetDateTime.parse("2026-12-01T09:30:00Z"));
        verifyNoMoreInteractions(geo);
    }

    @Test
    void aScanCarriesTheConditionSeenAndAnUnknownOneIsRefused() {
        when(access.can("STOCKTAKE_COUNT")).thenReturn(true);
        UUID stocktake = UUID.randomUUID();
        when(stocktakes.scan(eq(stocktake), any())).thenReturn(new StocktakeService.ScanResult(List.of(), java.util.Map.of()));
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                at("STOCKTAKE_SCAN", "scan-00000011", stocktake, "{\"code\": \"DSK-1\", \"condition\": \"fair\"}", null),
                at("STOCKTAKE_SCAN", "scan-00000012", stocktake, "{\"code\": \"DSK-2\"}", null),
                at("STOCKTAKE_SCAN", "scan-00000013", stocktake, "{\"code\": \"DSK-3\", \"condition\": \"SHINY\"}", null))), "2.4.1");
        assertThat(result.results()).extracting(SyncPushService.ActionResult::result).containsExactly("applied", "applied", "rejected");
        assertThat(result.results().get(2).errorCode()).isEqualTo("CONDITION_INVALID");
        verify(stocktakes).scan(eq(stocktake), argThat(b -> "DSK-1".equals(b.scans().getFirst().code())
                && b.scans().getFirst().condition() == com.pointregister.asset.domain.Asset.Condition.FAIR));
        verify(stocktakes).scan(eq(stocktake), argThat(b -> "DSK-2".equals(b.scans().getFirst().code()) && b.scans().getFirst().condition() == null));
        verify(stocktakes, times(2)).scan(any(), any());
    }

    @Test
    void anInspectionBegunOfflineKeepsTheDevicesIdAndIsNotBegunTwice() {
        when(access.can("INSPECTION_PERFORM")).thenReturn(true);
        UUID id = UUID.randomUUID(), template = UUID.randomUUID(), asset = UUID.randomUUID();
        var started = mock(com.pointregister.inspection.application.InspectionService.InspectionView.class);
        when(started.version()).thenReturn(0L);
        when(started.number()).thenReturn("INS-2026-00007");
        when(inspections.get(id)).thenThrow(new ApiError(org.springframework.http.HttpStatus.NOT_FOUND, "Inspection not found",
                "INSPECTION_NOT_FOUND")).thenReturn(started);
        when(inspections.start(any(), eq(id))).thenReturn(started);
        String data = "{\"templateId\": \"" + template + "\", \"assetId\": \"" + asset + "\"}";
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                at("INSPECTION_START", "insp-00000001", id, data, null),
                at("INSPECTION_START", "insp-00000002", id, data, null))), "2.4.1");
        assertThat(result.results()).extracting(SyncPushService.ActionResult::result).containsExactly("applied", "duplicate");
        verify(inspections, times(1)).start(argThat(in -> template.equals(in.templateId()) && asset.equals(in.assetId())), eq(id));
    }

    @Test
    void anInspectionIsCompletedAtItsCurrentVersionWhereThePhoneWas() {
        when(access.can("INSPECTION_PERFORM")).thenReturn(true);
        UUID id = UUID.randomUUID(), asset = UUID.randomUUID();
        var open = mock(com.pointregister.inspection.application.InspectionService.InspectionView.class);
        when(open.version()).thenReturn(5L);
        when(inspections.get(id)).thenReturn(open);
        var done = mock(com.pointregister.inspection.application.InspectionService.InspectionView.class);
        when(done.version()).thenReturn(6L);
        when(done.assetId()).thenReturn(asset);
        when(done.result()).thenReturn(com.pointregister.inspection.domain.Inspection.Result.PASS);
        when(inspections.complete(eq(id), any())).thenReturn(done);
        var values = mock(AssetService.Values.class);
        when(values.version()).thenReturn(9L);
        when(assets.values(asset)).thenReturn(values);
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                at("INSPECTION_COMPLETE", "insp-00000010", id, "{\"note\": \"All good\"}", new SyncPushService.Gps(5.6, -0.2, 8.0)))), "2.4.1");
        assertThat(result.results().getFirst().result()).isEqualTo("applied");
        assertThat(result.results().getFirst().version()).isEqualTo(6L);
        verify(inspections).complete(eq(id), argThat(c -> c.version() == 5L && "All good".equals(c.note())
                && c.lat().doubleValue() == 5.6 && c.lng().doubleValue() == -0.2));
        verify(geo).seen(eq(asset), any(), any(), any(), eq(com.pointregister.geo.domain.AssetPosition.Source.SCAN),
                eq(OffsetDateTime.parse("2026-12-01T09:30:00Z")));
    }

    @Test
    void aSiteAuditDoneOfflineJudgesOnlyWhatWasPlacedByThen() {
        when(access.can("SITE_AUDIT")).thenReturn(true);
        UUID site = UUID.randomUUID();
        when(sites.audit(eq(site), any(), any())).thenReturn(new com.pointregister.site.application.SiteService.AuditView(UUID.randomUUID(),
                site, OffsetDateTime.parse("2026-12-01T09:30:00Z"), null, null, null, 2, 1, null, List.of()));
        var result = service.push(deviceId, new SyncPushService.Push(List.of(at("SITE_AUDIT", "audit-0000001", site,
                "{\"lines\": [], \"lat\": 5.1}", new SyncPushService.Gps(5.6, -0.2, 8.0)))), "2.4.1");
        assertThat(result.results().getFirst().result()).isEqualTo("applied");
        // done at the time on the phone; a position the device sent in part is not mixed with the gps
        verify(sites).audit(eq(site), argThat(in -> in.lat().doubleValue() == 5.1 && in.lng() == null),
                eq(OffsetDateTime.parse("2026-12-01T09:30:00Z")));
    }

    @Test
    void aGroupCountedOfflineIsDatedTheDayItWasCounted() {
        when(access.can("BIOLOGICAL_MANAGE")).thenReturn(true);
        UUID group = UUID.randomUUID();
        when(biological.count(eq(group), any())).thenReturn(new com.pointregister.biological.application.BiologicalService.CountView(
                UUID.randomUUID(), group, java.time.LocalDate.of(2026, 12, 1), java.math.BigDecimal.TEN, java.math.BigDecimal.TEN, null,
                null, null, null));
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                at("BIOLOGICAL_COUNT", "bio-000000001", group, "{\"counted\": 10}", null))), "2.4.1");
        assertThat(result.results().getFirst().result()).isEqualTo("applied");
        verify(biological).count(eq(group), argThat(c -> java.time.LocalDate.of(2026, 12, 1).equals(c.countedOn())
                && c.counted().intValue() == 10));
    }

    @Test
    void theBlocksActionsNeedTheWebsPermissions() {
        when(access.can(anyString())).thenReturn(false);
        var result = service.push(deviceId, new SyncPushService.Push(List.of(
                at("INSPECTION_START", "deny-00000001", UUID.randomUUID(), "{}", null),
                at("INSPECTION_ANSWERS", "deny-00000002", UUID.randomUUID(), "{}", null),
                at("INSPECTION_COMPLETE", "deny-00000003", UUID.randomUUID(), "{}", null),
                at("SITE_AUDIT", "deny-00000004", UUID.randomUUID(), "{}", null),
                at("BIOLOGICAL_COUNT", "deny-00000005", UUID.randomUUID(), "{}", null))), "2.4.1");
        assertThat(result.results()).extracting(SyncPushService.ActionResult::errorCode).containsOnly("FORBIDDEN");
        verifyNoInteractions(inspections, sites, biological);
    }
}
