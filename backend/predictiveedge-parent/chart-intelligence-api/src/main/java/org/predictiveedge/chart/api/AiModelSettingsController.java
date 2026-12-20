package org.predictiveedge.chart.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.predictiveedge.chart.application.AiModelSettings;
import org.predictiveedge.chart.application.AiModelSettings.LevelOneModel;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Reads and saves the AI models the user chose in Settings. */
@RestController
@RequestMapping("/api/chart-intelligence/v1/ai-model-settings")
@ConditionalOnBean(AiModelSettings.class)
public class AiModelSettingsController {
    private final AiModelSettings settings;

    public AiModelSettingsController(AiModelSettings settings) {
        this.settings = settings;
    }

    @GetMapping
    public Settings find(@AuthenticationPrincipal AuthenticatedIdentity identity) {
        return new Settings(settings.preOpenLevelOne(identity.user().id()));
    }

    @PutMapping
    public Settings save(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @Valid @RequestBody Settings request) {
        return new Settings(settings.choosePreOpenLevelOne(identity.user().id(), request.preOpenLevelOne()));
    }

    /** @param preOpenLevelOne the model that runs Level 1 of the Intraday Screener */
    public record Settings(@NotNull LevelOneModel preOpenLevelOne) { }
}
