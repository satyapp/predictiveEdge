package org.predictiveedge.chart.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import org.predictiveedge.chart.application.NsePriceBandChanges;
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

/** Uploads and reads the NSE price band report for the date its bands take effect. */
@RestController
@RequestMapping("/api/chart-intelligence/v1/nse-price-band-changes")
@ConditionalOnBean(NsePriceBandChanges.class)
public class NsePriceBandChangesController {
    private static final long MAXIMUM_FILE_BYTES = 2L * 1024 * 1024;
    private final NsePriceBandChanges bands;

    public NsePriceBandChangesController(NsePriceBandChanges bands) {
        this.bands = bands;
    }

    @GetMapping
    public ResponseEntity<NsePriceBandChanges.DailyChanges> find(
            @AuthenticationPrincipal AuthenticatedIdentity identity, @RequestParam LocalDate effectiveDate) {
        return bands.find(identity.user().id(), effectiveDate).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public NsePriceBandChanges.DailyChanges upload(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @RequestParam LocalDate effectiveDate, @RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) throw new IllegalArgumentException("NSE price band CSV file is required.");
        if (file.getSize() > MAXIMUM_FILE_BYTES) throw new IllegalArgumentException("NSE price band CSV file must not exceed 2 MB.");
        try {
            return bands.upload(identity.user().id(), effectiveDate, new String(file.getBytes(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IllegalArgumentException("NSE price band CSV file could not be read.", failure);
        }
    }
}
