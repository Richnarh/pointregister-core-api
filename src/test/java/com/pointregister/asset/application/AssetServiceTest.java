package com.pointregister.asset.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.MemberService;
import com.pointregister.catalogue.application.CategoryService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.location.application.LocationService;
import com.pointregister.media.application.MediaService;
import com.pointregister.organisation.application.BranchService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** The label module's entry points, before any database work. Mockito only. */
class AssetServiceTest {
    CrudService cs = mock(CrudService.class);
    AccessService access = mock(AccessService.class);
    AssetService service = new AssetService(cs, access, mock(BranchService.class), mock(LocationService.class),
            mock(MemberService.class), mock(CategoryService.class), mock(AssetCodeService.class), mock(MediaService.class),
            mock(AssetLedger.class), mock(com.pointregister.billing.application.BillingGuard.class));

    @Test
    void labelsForNothingAreNothing() {
        assertThat(service.labelInfo(List.of())).isEmpty();
        assertThat(service.labelInfo(null)).isEmpty();
        assertThat(service.scan(" ")).isEmpty();
        assertThat(service.scan(null)).isEmpty();
        assertThat(service.views(List.of())).isEmpty();
        assertThat(service.views(null)).isEmpty();
        verifyNoInteractions(cs, access);
    }

    @Test
    void tooManyLabelsAreRefusedBeforeAnyLookup() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i <= AssetService.LABEL_MAX; i++) ids.add(UUID.randomUUID());
        assertThatThrownBy(() -> service.labelInfo(ids)).isInstanceOf(ApiError.class)
                .satisfies(e -> assertThat(((ApiError) e).getDetails()).isEqualTo("TOO_MANY_ASSETS"));
        verifyNoInteractions(cs, access);
    }
}
