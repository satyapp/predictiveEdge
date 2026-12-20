package org.predictiveedge.chart.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** The AI models each user chose in Settings. */
public final class AiModelSettings {
    /** The model that ranks the Intraday Screener's pre-open movers (Level 1). */
    public enum LevelOneModel {
        /** The local Ollama model. Free and private, but slow on a laptop GPU. */
        OLLAMA,
        /** Claude Haiku 5.5 through OpenRouter. Much faster, and billed per request. */
        HAIKU
    }

    /** Ollama stays the default, so nothing is sent to a paid service until the user chooses it. */
    public static final LevelOneModel DEFAULT_LEVEL_ONE = LevelOneModel.OLLAMA;

    public interface Store {
        Optional<LevelOneModel> preOpenLevelOne(UUID userId);

        void savePreOpenLevelOne(UUID userId, LevelOneModel model, Instant updatedAt);
    }

    private final Store store;
    private final Clock clock;

    public AiModelSettings(Store store, Clock clock) {
        this.store = Objects.requireNonNull(store);
        this.clock = Objects.requireNonNull(clock);
    }

    public LevelOneModel preOpenLevelOne(UUID userId) {
        Objects.requireNonNull(userId, "User id is required");
        return store.preOpenLevelOne(userId).orElse(DEFAULT_LEVEL_ONE);
    }

    public LevelOneModel choosePreOpenLevelOne(UUID userId, LevelOneModel model) {
        Objects.requireNonNull(userId, "User id is required");
        Objects.requireNonNull(model, "Level 1 model is required");
        store.savePreOpenLevelOne(userId, model, clock.instant());
        return model;
    }
}
