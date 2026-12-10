package org.predictiveedge.chart.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import org.predictiveedge.chart.application.FyersIntradayApprovals;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/chart-intelligence/v1/fyers-intraday-approvals")
@ConditionalOnBean(FyersIntradayApprovals.class)
public class FyersIntradayApprovalsController {
    private static final long MAXIMUM_FILE_BYTES = 10L * 1024 * 1024;
    private final FyersIntradayApprovals approvals;

    public FyersIntradayApprovalsController(FyersIntradayApprovals approvals) {
        this.approvals = approvals;
    }

    @GetMapping
    public ResponseEntity<FyersIntradayApprovals.DailyList> find(
            @AuthenticationPrincipal AuthenticatedIdentity identity, @RequestParam LocalDate tradingDate) {
        return approvals.findLatestOnOrBefore(identity.user().id(), tradingDate).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public FyersIntradayApprovals.DailyList upload(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @RequestParam LocalDate tradingDate, @RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) throw new IllegalArgumentException("FYERS intraday CSV file is required.");
        if (file.getSize() > MAXIMUM_FILE_BYTES) throw new IllegalArgumentException("FYERS intraday CSV file must not exceed 10 MB.");
        try {
            return approvals.upload(identity.user().id(), tradingDate, new String(file.getBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalArgumentException("FYERS intraday CSV file could not be read.", failure);
        }
    }
}
