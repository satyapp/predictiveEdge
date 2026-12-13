package org.predictiveedge.chart.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import org.predictiveedge.chart.application.NsePriceBandList;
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

/** Uploads NSE's complete price band list and reports what is saved for a date. */
@RestController
@RequestMapping("/api/chart-intelligence/v1/nse-price-band-lists")
@ConditionalOnBean(NsePriceBandList.class)
public class NsePriceBandListController {
    private static final long MAXIMUM_FILE_BYTES = 5L * 1024 * 1024;
    private final NsePriceBandList bands;

    public NsePriceBandListController(NsePriceBandList bands) {
        this.bands = bands;
    }

    @GetMapping
    public ResponseEntity<NsePriceBandList.Summary> find(
            @AuthenticationPrincipal AuthenticatedIdentity identity, @RequestParam LocalDate effectiveDate) {
        return bands.find(identity.user().id(), effectiveDate).map(list -> ResponseEntity.ok(list.summary()))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public NsePriceBandList.Summary upload(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @RequestParam LocalDate effectiveDate, @RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) throw new IllegalArgumentException("NSE price band list CSV file is required.");
        if (file.getSize() > MAXIMUM_FILE_BYTES) throw new IllegalArgumentException("NSE price band list CSV file must not exceed 5 MB.");
        try {
            return bands.upload(identity.user().id(), effectiveDate,
                    new String(file.getBytes(), StandardCharsets.UTF_8)).summary();
        } catch (IOException failure) {
            throw new IllegalArgumentException("NSE price band list CSV file could not be read.", failure);
        }
    }
}
