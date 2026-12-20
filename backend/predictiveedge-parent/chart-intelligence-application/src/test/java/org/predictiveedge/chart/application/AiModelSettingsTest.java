package org.predictiveedge.chart.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.AiModelSettings.LevelOneModel;

class AiModelSettingsTest {
    private final Map<UUID, LevelOneModel> saved = new HashMap<>();
    private Instant savedAt;
    private final AiModelSettings settings = new AiModelSettings(new AiModelSettings.Store() {
        @Override public Optional<LevelOneModel> preOpenLevelOne(UUID userId) { return Optional.ofNullable(saved.get(userId)); }
        @Override public void savePreOpenLevelOne(UUID userId, LevelOneModel model, Instant updatedAt) {
            saved.put(userId, model);
            savedAt = updatedAt;
        }
    }, Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC));

    @Test
    void usesOllamaUntilTheUserChoosesAnotherModel() {
        UUID user = UUID.randomUUID();
        assertThat(settings.preOpenLevelOne(user)).isEqualTo(LevelOneModel.OLLAMA);

        settings.choosePreOpenLevelOne(user, LevelOneModel.HAIKU);

        assertThat(settings.preOpenLevelOne(user)).isEqualTo(LevelOneModel.HAIKU);
        assertThat(settings.preOpenLevelOne(UUID.randomUUID())).isEqualTo(LevelOneModel.OLLAMA);
        assertThat(savedAt).isEqualTo(Instant.parse("2026-12-20T10:00:00Z"));
    }
}
