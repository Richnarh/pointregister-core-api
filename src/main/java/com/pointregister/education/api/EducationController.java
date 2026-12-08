package com.pointregister.education.api;

import com.pointregister.education.application.*;
import com.pointregister.education.domain.Pupil;
import com.pointregister.education.domain.PupilCharge;
import com.pointregister.education.domain.PupilLoan;
import com.pointregister.factory.Pagination;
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
 * The Education pack: pupils and what they borrow (PUPIL_LOANS), the terms with their return desk and what pupils owe
 * (TERM_RETURNS), and what each funding source paid for (FUNDING_REPORT). Each answers 404 FEATURE_NOT_ENABLED to an
 * organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Education")
public class EducationController {
    /** Set when a list stopped at its cap, as the other packs do. */
    static final String TRUNCATED = "X-Result-Truncated";
    private final PupilService pupils;
    private final LoanService loans;
    private final TermService terms;
    private final FundingReportService funding;

    public EducationController(PupilService pupils, LoanService loans, TermService terms, FundingReportService funding) {
        this.pupils = pupils;
        this.loans = loans;
        this.terms = terms;
        this.funding = funding;
    }

    // ---- pupils

    @GetMapping("/education/pupils")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Pupils by name (?branchId=&sector=&className=&status=ACTIVE|LEFT&q=&withLoans=&page=&size=), with how many are in each "
            + "status, what each has out, overdue and owes")
    public ResponseEntity<ApiResponse<PupilService.PupilList>> pupils(@RequestParam(required = false) @Nullable UUID branchId,
                                                                     @RequestParam(required = false) @Nullable String sector,
                                                                     @RequestParam(required = false) @Nullable String className,
                                                                     @RequestParam(required = false) Pupil.@Nullable Status status,
                                                                     @RequestParam(required = false) @Nullable String q,
                                                                     @RequestParam(defaultValue = "false") boolean withLoans,
                                                                     @RequestParam(defaultValue = "0") int page,
                                                                     @RequestParam(defaultValue = "25") int size) {
        PupilService.PupilList list = pupils.list(branchId, sector, className, status, q, withLoans, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Pupils retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/education/pupils/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A pupil")
    public ResponseEntity<ApiResponse<PupilService.PupilView>> pupil(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Pupil retrieved successfully", HttpStatus.OK, pupils.get(id)));
    }

    @PostMapping("/education/pupils")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Add a pupil {branchId, admissionNumber, fullName, className, guardianName?, guardianPhone?, note?}")
    public ResponseEntity<ApiResponse<PupilService.PupilView>> createPupil(@RequestBody PupilService.PupilIn request) {
        return new ResponseEntity<>(ApiResponse.success("Pupil added", HttpStatus.CREATED, pupils.create(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/education/pupils/{id}")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Change a pupil {version, branchId?, admissionNumber?, fullName?, className?, guardianName?, guardianPhone?, note?, "
            + "clear? [guardianName, guardianPhone, note]}; another school only with nothing out")
    public ResponseEntity<ApiResponse<PupilService.PupilView>> changePupil(@PathVariable UUID id, @RequestBody PupilService.PupilChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Pupil updated", HttpStatus.OK, pupils.change(id, request)));
    }

    @PostMapping("/education/pupils/{id}/leave")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "A pupil left the school {version, leftOn?}; only with nothing out")
    public ResponseEntity<ApiResponse<PupilService.PupilView>> leave(@PathVariable UUID id, @RequestBody PupilService.LeaveIn request) {
        return ResponseEntity.ok(ApiResponse.success("Pupil marked as left", HttpStatus.OK, pupils.leave(id, request)));
    }

    @PostMapping("/education/pupils/{id}/rejoin")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "A pupil who left is back {version}")
    public ResponseEntity<ApiResponse<PupilService.PupilView>> rejoin(@PathVariable UUID id, @RequestBody PupilService.VersionIn request) {
        return ResponseEntity.ok(ApiResponse.success("Pupil back at school", HttpStatus.OK, pupils.rejoin(id, request)));
    }

    @GetMapping("/education/classes")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Each school's classes (?branchId=&sector=) with their pupils, what they have out and overdue")
    public ResponseEntity<ApiResponse<List<PupilService.ClassLine>>> classes(@RequestParam(required = false) @Nullable UUID branchId,
                                                                            @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Classes retrieved successfully", HttpStatus.OK, pupils.classes(branchId, sector)));
    }

    // ---- loans

    @GetMapping("/education/loans")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Pupil loans, newest first (?status=OUT|RETURNED|LOST&pupilId=&assetId=&termId=&className=&overdue=&q=&branchId=&sector=&page=&size=), "
            + "with how many are in each status and overdue")
    public ResponseEntity<ApiResponse<LoanService.LoanList>> loans(@RequestParam(required = false) PupilLoan.@Nullable Status status,
                                                                  @RequestParam(required = false) @Nullable UUID pupilId,
                                                                  @RequestParam(required = false) @Nullable UUID assetId,
                                                                  @RequestParam(required = false) @Nullable UUID termId,
                                                                  @RequestParam(required = false) @Nullable String className,
                                                                  @RequestParam(defaultValue = "false") boolean overdue,
                                                                  @RequestParam(required = false) @Nullable String q,
                                                                  @RequestParam(required = false) @Nullable UUID branchId,
                                                                  @RequestParam(required = false) @Nullable String sector,
                                                                  @RequestParam(defaultValue = "0") int page,
                                                                  @RequestParam(defaultValue = "25") int size) {
        LoanService.LoanList list = loans.list(status, pupilId, assetId, termId, className, overdue, q, branchId, sector,
                Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Loans retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/education/loans/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A pupil loan")
    public ResponseEntity<ApiResponse<LoanService.LoanView>> loan(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Loan retrieved successfully", HttpStatus.OK, loans.get(id)));
    }

    @GetMapping("/education/loanable")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "What can be lent at a school (?branchId=&sector=&q=): single assets not out and sets with copies left, at most 50")
    public ResponseEntity<ApiResponse<List<LoanService.Loanable>>> loanable(@RequestParam(required = false) @Nullable UUID branchId,
                                                                           @RequestParam(required = false) @Nullable String sector,
                                                                           @RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Assets retrieved successfully", HttpStatus.OK, loans.loanable(branchId, sector, q)));
    }

    @PostMapping("/education/loans")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Lend to a pupil {pupilId, termId?, dueOn?, lentOn?, note?, items [{assetId, quantity?}]}; due on the term's return day by default")
    public ResponseEntity<ApiResponse<List<LoanService.LoanView>>> lend(@RequestBody LoanService.LendIn request) {
        return new ResponseEntity<>(ApiResponse.success("Lent", HttpStatus.CREATED, loans.lend(request)), HttpStatus.CREATED);
    }

    @PostMapping("/education/loans/class")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "One copy of a set to every pupil of a class {branchId, className, assetId, termId?, dueOn?, lentOn?, note?}; "
            + "pupils who have a copy out already are skipped")
    public ResponseEntity<ApiResponse<LoanService.ClassLendResult>> lendToClass(@RequestBody LoanService.ClassLendIn request) {
        return new ResponseEntity<>(ApiResponse.success("Lent to the class", HttpStatus.CREATED, loans.lendToClass(request)), HttpStatus.CREATED);
    }

    @PostMapping("/education/loans/{id}/return")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Record a return {version, returnedOn?, returnedQuantity? (0: lost), condition?, note?, "
            + "charge? {kind LOST|DAMAGED|LATE|OTHER, amount, currency?, description}}")
    public ResponseEntity<ApiResponse<LoanService.LoanView>> giveBack(@PathVariable UUID id, @RequestBody LoanService.ReturnIn request) {
        return ResponseEntity.ok(ApiResponse.success("Return recorded", HttpStatus.OK, loans.giveBack(id, request)));
    }

    @PostMapping("/education/loans/returns")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Several returns at once {returnedOn?, items [{loanId, version, returnedQuantity?, condition?}]}")
    public ResponseEntity<ApiResponse<List<LoanService.LoanView>>> giveBackMany(@RequestBody LoanService.BulkReturnIn request) {
        return ResponseEntity.ok(ApiResponse.success("Returns recorded", HttpStatus.OK, loans.giveBackMany(request)));
    }

    // ---- terms

    @GetMapping("/education/terms")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Terms, newest first (?branchId=&sector=), with their loans lent, out, overdue, returned and lost")
    public ResponseEntity<ApiResponse<List<TermService.TermView>>> terms(@RequestParam(required = false) @Nullable UUID branchId,
                                                                        @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Terms retrieved successfully", HttpStatus.OK, terms.terms(branchId, sector)));
    }

    @GetMapping("/education/terms/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A term")
    public ResponseEntity<ApiResponse<TermService.TermView>> term(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Term retrieved successfully", HttpStatus.OK, terms.term(id)));
    }

    @PostMapping("/education/terms")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Add a term {name, startsOn, endsOn, returnsDueOn? (the last day by default), note?}")
    public ResponseEntity<ApiResponse<TermService.TermView>> createTerm(@RequestBody TermService.TermIn request) {
        return new ResponseEntity<>(ApiResponse.success("Term added", HttpStatus.CREATED, terms.create(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/education/terms/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change a term {version, name?, startsOn?, endsOn?, returnsDueOn?, note?, clear? [note]}; a new return day moves "
            + "the loans still out that kept the old one")
    public ResponseEntity<ApiResponse<TermService.TermView>> changeTerm(@PathVariable UUID id, @RequestBody TermService.TermChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Term updated", HttpStatus.OK, terms.change(id, request)));
    }

    @GetMapping("/education/terms/{id}/returns")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The term's return desk (?branchId=&sector=&className=): by class, what is still out (most days late first, then class and pupil; at most 500) and "
            + "the charges of its loans by status and currency")
    public ResponseEntity<ApiResponse<TermService.ReturnDesk>> returns(@PathVariable UUID id,
                                                                      @RequestParam(required = false) @Nullable UUID branchId,
                                                                      @RequestParam(required = false) @Nullable String sector,
                                                                      @RequestParam(required = false) @Nullable String className) {
        TermService.ReturnDesk desk = terms.returns(id, branchId, sector, className);
        return truncated(desk.truncated()).body(ApiResponse.success("Returns retrieved successfully", HttpStatus.OK, desk));
    }

    // ---- charges

    @GetMapping("/education/charges")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "What pupils owe, newest first (?status=OPEN|PAID|WAIVED&pupilId=&termId=&q=&branchId=&sector=&page=&size=), "
            + "with how many are in each status and what is open by currency")
    public ResponseEntity<ApiResponse<TermService.ChargeList>> charges(@RequestParam(required = false) PupilCharge.@Nullable Status status,
                                                                      @RequestParam(required = false) @Nullable UUID pupilId,
                                                                      @RequestParam(required = false) @Nullable UUID termId,
                                                                      @RequestParam(required = false) @Nullable String q,
                                                                      @RequestParam(required = false) @Nullable UUID branchId,
                                                                      @RequestParam(required = false) @Nullable String sector,
                                                                      @RequestParam(defaultValue = "0") int page,
                                                                      @RequestParam(defaultValue = "25") int size) {
        TermService.ChargeList list = terms.charges(status, pupilId, termId, q, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Charges retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/education/charges/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A charge")
    public ResponseEntity<ApiResponse<TermService.ChargeView>> charge(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Charge retrieved successfully", HttpStatus.OK, terms.charge(id)));
    }

    @PostMapping("/education/charges")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Charge a pupil {pupilId, loanId?, kind LOST|DAMAGED|LATE|OTHER, amount, currency? (the asset's on a loan), description}")
    public ResponseEntity<ApiResponse<TermService.ChargeView>> createCharge(@RequestBody TermService.NewChargeIn request) {
        return new ResponseEntity<>(ApiResponse.success("Charge recorded", HttpStatus.CREATED, terms.create(request)), HttpStatus.CREATED);
    }

    @PostMapping("/education/charges/{id}/pay")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "A charge paid {version, paidOn?, receiptReference?}")
    public ResponseEntity<ApiResponse<TermService.ChargeView>> pay(@PathVariable UUID id, @RequestBody TermService.PayIn request) {
        return ResponseEntity.ok(ApiResponse.success("Charge paid", HttpStatus.OK, terms.pay(id, request)));
    }

    @PostMapping("/education/charges/{id}/waive")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "A charge waived {version, reason}")
    public ResponseEntity<ApiResponse<TermService.ChargeView>> waive(@PathVariable UUID id, @RequestBody TermService.WaiveIn request) {
        return ResponseEntity.ok(ApiResponse.success("Charge waived", HttpStatus.OK, terms.waive(id, request)));
    }

    // ---- funding

    @GetMapping("/education/funding")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "What each funding source paid for (?branchId=&sector=&from=&to= acquired in that period): Education assets on the "
            + "register by funding source and donor, by school and by category, with their cost by currency")
    public ResponseEntity<ApiResponse<FundingReportService.FundingReport>> funding(@RequestParam(required = false) @Nullable UUID branchId,
                                                                                  @RequestParam(required = false) @Nullable String sector,
                                                                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        return ResponseEntity.ok(ApiResponse.success("Report retrieved successfully", HttpStatus.OK, funding.report(branchId, sector, from, to)));
    }

    private static ResponseEntity.BodyBuilder truncated(boolean cut) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (cut) ok.header(TRUNCATED, "true");
        return ok;
    }
}
