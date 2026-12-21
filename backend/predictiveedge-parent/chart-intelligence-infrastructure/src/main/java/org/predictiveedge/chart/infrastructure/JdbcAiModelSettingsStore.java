package org.predictiveedge.chart.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.predictiveedge.chart.application.AiModelSettings;
import org.predictiveedge.chart.application.AiModelSettings.LevelOneModel;
import org.springframework.jdbc.core.JdbcTemplate;

final class JdbcAiModelSettingsStore implements AiModelSettings.Store {
    private final JdbcTemplate jdbc;

    JdbcAiModelSettingsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<LevelOneModel> preOpenLevelOne(UUID userId) {
        return jdbc.query("select pre_open_level_one from chart_intelligence.ai_model_settings where user_id = ?",
                (row, index) -> LevelOneModel.valueOf(row.getString(1)), userId).stream().findFirst();
    }

    @Override
    public void savePreOpenLevelOne(UUID userId, LevelOneModel model, Instant updatedAt) {
        jdbc.update("""
                insert into chart_intelligence.ai_model_settings (user_id, pre_open_level_one, updated_at)
                values (?, ?, ?)
                on conflict (user_id) do update
                set pre_open_level_one = excluded.pre_open_level_one, updated_at = excluded.updated_at
                """, userId, model.name(), Timestamp.from(updatedAt));
    }
}
