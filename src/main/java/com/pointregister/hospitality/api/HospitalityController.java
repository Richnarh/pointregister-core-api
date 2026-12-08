package com.pointregister.hospitality.api;

import com.pointregister.hospitality.application.HospitalityRules;
import com.pointregister.hospitality.application.HospitalityService;
import com.pointregister.hospitality.domain.GuestDamage;
import com.pointregister.hospitality.domain.HotelRoom;
import com.pointregister.inspection.application.InspectionService;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Hospitality pack's own features: guest rooms and their checklists (ROOM_CHECKLISTS), guests' damage charges
 * (GUEST_DAMAGE) and linen par stock (PAR_STOCK). A room checklist is answered and completed under {@code /inspections}.
 * Each answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Hospitality")
public class HospitalityController {
    private final HospitalityService hotel;

    public HospitalityController(HospitalityService hotel) {
        this.hotel = hotel;
    }

    @GetMapping("/hospitality/rooms")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Guest rooms (?branchId=&roomType=&flag=CHECKLIST_DUE|CHECKLIST_FAILED|DAMAGE_OPEN|ITEM_BROKEN): items, the last checklist, "
            + "when the next is due, open damage; counts by type and flag")
    public ResponseEntity<ApiResponse<HospitalityService.Rooms>> rooms(@RequestParam(required = false) @Nullable UUID branchId,
                                                                      @RequestParam(required = false) HotelRoom.@Nullable RoomType roomType,
                                                                      @RequestParam(required = false) HospitalityRules.@Nullable RoomFlag flag) {
        HospitalityService.Rooms rooms = hotel.rooms(branchId, roomType, flag);
        return listed(rooms.truncated()).body(ApiResponse.success("Rooms retrieved successfully", HttpStatus.OK, rooms));
    }

    @GetMapping("/hospitality/rooms/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A guest room with its items, its checklists and its guests' damage")
    public ResponseEntity<ApiResponse<HospitalityService.RoomDetail>> room(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Room retrieved successfully", HttpStatus.OK, hotel.room(id)));
    }

    @PostMapping("/hospitality/rooms")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Make a ROOM location a guest room {locationId, roomNumber, roomType? STANDARD|DELUXE|SUITE|EXECUTIVE|FAMILY, beds?, "
            + "checklistDays? (default 7), note?}")
    public ResponseEntity<ApiResponse<HospitalityService.RoomView>> createRoom(@RequestBody HospitalityService.RoomIn request) {
        return new ResponseEntity<>(ApiResponse.success("Room added", HttpStatus.CREATED, hotel.createRoom(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/hospitality/rooms/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change a guest room {version, roomNumber?, roomType?, beds?, checklistDays?, note?}")
    public ResponseEntity<ApiResponse<HospitalityService.RoomView>> updateRoom(@PathVariable UUID id, @RequestBody HospitalityService.RoomChange request) {
        return ResponseEntity.ok(ApiResponse.success("Room saved", HttpStatus.OK, hotel.updateRoom(id, request)));
    }

    @PostMapping("/hospitality/rooms/{id}/checklists")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Begin the room's checklist {templateId? (default the newest active ROOM checklist)}; answer and complete it under /inspections")
    public ResponseEntity<ApiResponse<InspectionService.InspectionView>> startChecklist(@PathVariable UUID id,
                                                                                       @RequestBody(required = false) HospitalityService.@Nullable ChecklistIn request) {
        return new ResponseEntity<>(ApiResponse.success("Checklist begun", HttpStatus.CREATED, hotel.startChecklist(id, request)), HttpStatus.CREATED);
    }

    @GetMapping("/hospitality/damage")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Guests' damage charges (?status=OPEN|CHARGED|PAID|WAIVED&branchId=&roomId=&from=&to=&number=), newest first, with counts and "
            + "amounts of every status (and by currency)")
    public ResponseEntity<ApiResponse<HospitalityService.Damages>> damage(
            @RequestParam(required = false) GuestDamage.@Nullable Status status, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable UUID roomId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
            @RequestParam(required = false) @Nullable String number) {
        HospitalityService.Damages damages = hotel.damage(status, branchId, roomId, from, to, number);
        return listed(damages.truncated()).body(ApiResponse.success("Damage charges retrieved successfully", HttpStatus.OK, damages));
    }

    @GetMapping("/hospitality/damage/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "One guest damage charge")
    public ResponseEntity<ApiResponse<HospitalityService.DamageView>> damageCharge(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Damage charge retrieved successfully", HttpStatus.OK, hotel.damageCharge(id)));
    }

    @PostMapping("/hospitality/damage")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Damage a guest did {roomId, guestName, description, stayReference?, foundOn?, assetId? (linen: quantity, off its count; "
            + "another item of the room: its damage report, needs CONDITION_REPORT and mediaIds), amount? (default the guest charge), currency?, severity?}")
    public ResponseEntity<ApiResponse<HospitalityService.DamageView>> reportDamage(@RequestBody HospitalityService.DamageIn request) {
        return new ResponseEntity<>(ApiResponse.success("Damage recorded", HttpStatus.CREATED, hotel.reportDamage(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/hospitality/damage/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A damage charge {version, status? CHARGED (chargedOn?) | PAID (paidOn?, receiptReference?) | WAIVED (reason), amount? (while open), note?}")
    public ResponseEntity<ApiResponse<HospitalityService.DamageView>> updateDamage(@PathVariable UUID id,
                                                                                  @RequestBody HospitalityService.DamageChange request) {
        return ResponseEntity.ok(ApiResponse.success("Damage charge saved", HttpStatus.OK, hotel.updateDamage(id, request)));
    }

    @GetMapping("/hospitality/par-stock")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Linen against its par levels (?branchId=&locationId=&below=true): each lot's quantity, par, shortfall, last count, "
            + "discards, damage and purchases in 90 days; totals by location")
    public ResponseEntity<ApiResponse<HospitalityService.ParStock>> parStock(@RequestParam(required = false) @Nullable UUID branchId,
                                                                            @RequestParam(required = false) @Nullable UUID locationId,
                                                                            @RequestParam(required = false) @Nullable Boolean below) {
        HospitalityService.ParStock par = hotel.parStock(branchId, locationId, below);
        return listed(par.truncated()).body(ApiResponse.success("Par stock retrieved successfully", HttpStatus.OK, par));
    }

    @GetMapping("/hospitality/par-stock/entries")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The linen's counts, discards, purchases and guest damage (?assetId=&branchId=&from= (default 90 days ago)&to=), newest first")
    public ResponseEntity<ApiResponse<List<HospitalityService.EntryView>>> entries(
            @RequestParam(required = false) @Nullable UUID assetId, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        return ResponseEntity.ok(ApiResponse.success("Entries retrieved successfully", HttpStatus.OK, hotel.entries(assetId, branchId, from, to)));
    }

    @PostMapping("/hospitality/par-stock/entries")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Count, discard or buy linen {entryOn?, lines: [{assetId, kind COUNT|DISCARD|PURCHASE, quantity, note?}]}: each sets the lot's quantity")
    public ResponseEntity<ApiResponse<List<HospitalityService.ParLine>>> recordStock(@RequestBody HospitalityService.StockIn request) {
        return new ResponseEntity<>(ApiResponse.success("Linen recorded", HttpStatus.CREATED, hotel.recordStock(request)), HttpStatus.CREATED);
    }

    /** {@code X-Result-Truncated: true} when a list stopped at its 5,000 rows. */
    private static ResponseEntity.BodyBuilder listed(boolean truncated) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (truncated) ok.header("X-Result-Truncated", "true");
        return ok;
    }
}
