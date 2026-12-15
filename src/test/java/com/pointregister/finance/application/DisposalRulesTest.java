package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.finance.domain.Disposal;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DisposalRulesTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

    @Test
    void aLotsProceedsAreSharedByNetBookValueToTheCent() {
        UUID bus = UUID.randomUUID();
        UUID van = UUID.randomUUID();
        UUID car = UUID.randomUUID();
        LinkedHashMap<UUID, BigDecimal> nbv = new LinkedHashMap<>();
        nbv.put(bus, new BigDecimal("38200.00"));
        nbv.put(van, new BigDecimal("10000.00"));
        nbv.put(car, new BigDecimal("1800.00"));
        Map<UUID, BigDecimal> shares = DisposalRules.allocate(new BigDecimal("50000.01"), nbv);
        assertThat(shares.get(bus)).isEqualByComparingTo("38200.01");
        assertThat(shares.get(van)).isEqualByComparingTo("10000.00");
        assertThat(shares.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("50000.01");
    }

    @Test
    void withNoBookValueTheProceedsAreSharedEqually() {
        LinkedHashMap<UUID, BigDecimal> nbv = new LinkedHashMap<>();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        nbv.put(a, BigDecimal.ZERO);
        nbv.put(b, BigDecimal.ZERO);
        nbv.put(c, BigDecimal.ZERO);
        Map<UUID, BigDecimal> shares = DisposalRules.allocate(new BigDecimal("100.00"), nbv);
        assertThat(shares.get(a)).isEqualByComparingTo("33.34");
        assertThat(shares.get(c)).isEqualByComparingTo("33.33");
        assertThat(DisposalRules.allocate(null, nbv).get(a)).isEqualByComparingTo("0");
    }

    @Test
    void noShareIsNegativeAndNothingGoesToAnAssetWithNoValue() {
        LinkedHashMap<UUID, BigDecimal> equal = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++) equal.put(UUID.randomUUID(), BigDecimal.ONE);
        Map<UUID, BigDecimal> tiny = DisposalRules.allocate(new BigDecimal("0.02"), equal);
        assertThat(tiny.values()).allMatch(v -> v.signum() >= 0);
        assertThat(tiny.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("0.02");
        LinkedHashMap<UUID, BigDecimal> lot = new LinkedHashMap<>();
        UUID used = UUID.randomUUID();
        UUID written = UUID.randomUUID();
        for (int i = 0; i < 50; i++) lot.put(UUID.randomUUID(), new BigDecimal("333.33"));
        lot.put(used, new BigDecimal("0.01"));
        lot.put(written, BigDecimal.ZERO);
        Map<UUID, BigDecimal> shares = DisposalRules.allocate(new BigDecimal("1000.00"), lot);
        assertThat(shares.get(written)).isEqualByComparingTo("0");
        assertThat(shares.values()).allMatch(v -> v.signum() >= 0);
        assertThat(shares.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("1000.00");
    }

    @Test
    void sharesByHandCoverEveryAssetAndAddUp() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        Map<UUID, BigDecimal> ok = DisposalRules.manual(new BigDecimal("45000"), List.of(a, b), Map.of(a, new BigDecimal("40000"), b, new BigDecimal("5000")));
        assertThat(ok.get(b)).isEqualByComparingTo("5000");
        assertCode(() -> DisposalRules.manual(new BigDecimal("45000"), List.of(a, b), Map.of(a, new BigDecimal("45000"))), "SHARES_INVALID");
        assertCode(() -> DisposalRules.manual(new BigDecimal("45000"), List.of(a, b), Map.of(a, new BigDecimal("40000"), b, new BigDecimal("4000"))),
                "SHARES_INVALID");
    }

    @Test
    void carryingOutChecksTheDateTheProceedsAndTheBuyer() {
        assertCode(() -> DisposalRules.requireExecution(Disposal.Method.AUCTION, null, TODAY, BigDecimal.TEN, "Ama"), "DATE_REQUIRED");
        assertCode(() -> DisposalRules.requireExecution(Disposal.Method.AUCTION, TODAY.plusDays(1), TODAY, BigDecimal.TEN, "Ama"), "DATE_IN_FUTURE");
        assertCode(() -> DisposalRules.requireExecution(Disposal.Method.AUCTION, TODAY, TODAY, null, "Ama"), "PROCEEDS_REQUIRED");
        assertCode(() -> DisposalRules.requireExecution(Disposal.Method.AUCTION, TODAY, TODAY, BigDecimal.TEN, " "), "BUYER_REQUIRED");
        assertCode(() -> DisposalRules.requireExecution(Disposal.Method.DONATION, TODAY, TODAY, BigDecimal.TEN, "School"), "PROCEEDS_NOT_ALLOWED");
        DisposalRules.requireExecution(Disposal.Method.SCRAP, TODAY, TODAY, BigDecimal.ONE, null);
        DisposalRules.requireExecution(Disposal.Method.WRITE_OFF, TODAY, TODAY, BigDecimal.ZERO, null);
    }

    @Test
    void sectorsAddTheirExtraStepsToThoseAskedFor() {
        assertThat(DisposalRules.requiredSteps(List.of("PUBLIC_SECTOR", "EDUCATION"), List.of("donor"))).containsExactly("BOARD_OF_SURVEY", "DONOR");
        assertThat(DisposalRules.requiredSteps(List.of("GENERAL_BUSINESS"), null)).isEmpty();
        assertCode(() -> DisposalRules.extraSteps(List.of("MAYOR")), "EXTRA_STEP_INVALID");
    }

    @Test
    void requestsAreChecked() {
        assertCode(() -> DisposalRules.method(Disposal.Method.TRANSFER), "METHOD_INVALID");
        assertCode(() -> DisposalRules.method(null), "METHOD_REQUIRED");
        assertCode(() -> DisposalRules.reason("  "), "REASON_REQUIRED");
        assertCode(() -> DisposalRules.assets(Arrays.asList(null, null)), "ASSETS_REQUIRED");
        assertCode(() -> DisposalRules.amount(new BigDecimal("-1")), "AMOUNT_INVALID");
        assertCode(() -> DisposalRules.amount(new BigDecimal("1.005")), "AMOUNT_INVALID");
        assertThat(DisposalRules.amount(new BigDecimal("45000"))).isEqualByComparingTo("45000.00");
        assertThat(DisposalRules.number(2026, 7)).isEqualTo("DSP-2026-00007");
        UUID a = UUID.randomUUID();
        assertThat(DisposalRules.assets(List.of(a, a))).containsExactly(a);
    }

    @Test
    void exitsMapOntoDisposalMethods() {
        assertThat(DisposalRules.methodOfExit("SOLD")).isEqualTo(Disposal.Method.SALE);
        assertThat(DisposalRules.methodOfExit("STOLEN")).isEqualTo(Disposal.Method.WRITE_OFF);
        assertThat(DisposalRules.methodOfExit("SCRAPPED")).isEqualTo(Disposal.Method.SCRAP);
    }

    @Test
    void outsideAuthorityOfAPublicSectorWriteOff() {
        // worn-out stores: the Minister; a loss (an asset missing): Parliament (PFM Act s.52)
        assertThat(DisposalRules.requiredSteps(List.of("PUBLIC_SECTOR"), null, Disposal.Method.WRITE_OFF, false))
                .containsExactly("BOARD_OF_SURVEY", "MINISTER");
        assertThat(DisposalRules.requiredSteps(List.of("PUBLIC_SECTOR"), null, Disposal.Method.WRITE_OFF, true))
                .containsExactly("BOARD_OF_SURVEY", "PARLIAMENT");
        assertThat(DisposalRules.requiredSteps(List.of("PUBLIC_SECTOR"), null, Disposal.Method.AUCTION, true)).containsExactly("BOARD_OF_SURVEY");
        assertThat(DisposalRules.requiredSteps(List.of("GENERAL_BUSINESS"), null, Disposal.Method.WRITE_OFF, true)).isEmpty();
        assertThat(DisposalRules.extraSteps(List.of("minister"))).containsExactly("MINISTER");
        // a board's missing assets ask for Parliament, which replaces the Minister
        assertThat(DisposalRules.requiredSteps(List.of("PUBLIC_SECTOR"), List.of("PARLIAMENT"), Disposal.Method.WRITE_OFF, false))
                .containsExactly("BOARD_OF_SURVEY", "PARLIAMENT");
    }

    @Test
    void reservePriceTenderAndCertificates() {
        assertCode(() -> DisposalRules.requireReserve(Disposal.Method.TENDER, List.of("PUBLIC_SECTOR"), null), "RESERVE_PRICE_REQUIRED");
        assertCode(() -> DisposalRules.requireReserve(Disposal.Method.AUCTION, List.of("PUBLIC_SECTOR"), BigDecimal.ZERO), "RESERVE_PRICE_REQUIRED");
        DisposalRules.requireReserve(Disposal.Method.TENDER, List.of("GENERAL_BUSINESS"), null);
        DisposalRules.requireReserve(Disposal.Method.SCRAP, List.of("PUBLIC_SECTOR"), null);
        assertCode(() -> DisposalRules.requireAtLeastReserve(Disposal.Method.AUCTION, new BigDecimal("1000"), new BigDecimal("999.99")),
                "BELOW_RESERVE_PRICE");
        DisposalRules.requireAtLeastReserve(Disposal.Method.AUCTION, new BigDecimal("1000"), new BigDecimal("1000"));
        DisposalRules.requireAtLeastReserve(Disposal.Method.SALE, new BigDecimal("1000"), new BigDecimal("10"));
        assertThat(DisposalRules.certificate(Disposal.Method.TENDER)).isEqualTo(DisposalRules.Certificate.SALE);
        assertThat(DisposalRules.certificate(Disposal.Method.DESTROYED)).isEqualTo(DisposalRules.Certificate.DESTRUCTION);
        assertThat(DisposalRules.certificate(Disposal.Method.DONATION)).isEqualTo(DisposalRules.Certificate.GENERAL);
        assertThat(DisposalRules.witnesses(Arrays.asList(" Ama ", null, "Ama", "Kofi"))).containsExactly("Ama", "Kofi");
        assertCode(() -> DisposalRules.witnesses(java.util.stream.IntStream.range(0, 11).mapToObj(i -> "W" + i).toList()), "TOO_MANY_WITNESSES");
    }

    private static void assertCode(Runnable r, String code) {
        assertThatThrownBy(r::run).isInstanceOf(ApiError.class).extracting(e -> ((ApiError) e).getDetails()).isEqualTo(code);
    }
}
