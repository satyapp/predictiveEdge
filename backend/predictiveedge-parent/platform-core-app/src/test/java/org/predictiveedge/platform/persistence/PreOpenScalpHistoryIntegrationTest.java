package org.predictiveedge.platform.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.predictiveedge.chart.application.AnalysisRunHistoryStore.StoredAnalysisRun;
import org.predictiveedge.chart.infrastructure.JdbcAnalysisRunHistoryStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Runs the queries that restore the day's pre-open scan against PostgreSQL. */
class PreOpenScalpHistoryIntegrationTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);
    private static final String LEVEL_ONE = "PRE_OPEN_SCALP_LEVEL_ONE";
    private static final String LEVEL_TWO = "PRE_OPEN_SCALP_LEVEL_TWO";
    private static final UUID USER = UUID.randomUUID();

    private static TemporaryPostgresDatabase database;
    private static JdbcAnalysisRunHistoryStore store;

    @BeforeAll
    static void startDatabase() throws Exception {
        database = TemporaryPostgresDatabase.create();
        Flyway.configure().dataSource(database.url(), database.user(), database.password())
                .locations("classpath:db/migration").load().migrate();
        store = new JdbcAnalysisRunHistoryStore(new JdbcTemplate(
                new DriverManagerDataSource(database.url(), database.user(), database.password())));
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (database != null) database.close();
    }

    @Test
    void restoresTheNewestRunOfTheDayAndTheNewestPlanPerStock() {
        save(USER, TODAY.minusDays(1), LEVEL_ONE, 9, "{}");
        UUID earlier = save(USER, TODAY, LEVEL_ONE, 1, "{}");
        UUID latest = save(USER, TODAY, LEVEL_ONE, 2, "{}");
        save(UUID.randomUUID(), TODAY, LEVEL_ONE, 8, "{}");
        save(USER, TODAY, LEVEL_TWO, 3, plan(earlier, "INFY"));
        save(USER, TODAY, LEVEL_TWO, 4, plan(latest, "INFY"));
        UUID newestInfy = save(USER, TODAY, LEVEL_TWO, 5, plan(latest, "INFY"));
        UUID tcs = save(USER, TODAY, LEVEL_TWO, 6, plan(latest, "TCS"));
        save(USER, TODAY, LEVEL_TWO, 7, "{\"levelOneRunId\":\"" + latest + "\",\"run\":{\"plans\":[]}}");

        assertThat(store.findLatest(USER, TODAY, LEVEL_ONE)).get()
                .extracting(StoredAnalysisRun::runId).isEqualTo(latest);
        assertThat(store.findPreOpenPlans(USER, TODAY, latest)).extracting(StoredAnalysisRun::runId)
                .containsExactly(newestInfy, tcs);
        assertThat(store.findLatest(USER, TODAY.plusDays(1), LEVEL_ONE)).isEmpty();
    }

    private static String plan(UUID levelOneRunId, String symbol) {
        return "{\"levelOneRunId\":\"" + levelOneRunId + "\",\"run\":{\"plan\":{\"symbol\":\"" + symbol + "\"}}}";
    }

    private static UUID save(UUID user, LocalDate date, String kind, int second, String result) {
        UUID runId = UUID.randomUUID();
        store.append(new StoredAnalysisRun(runId, user, "Pre-open Scalp", kind, "file", "0".repeat(64), date, 1,
                "model", Instant.parse("2026-12-10T03:40:00Z").plusSeconds(second), result));
        return runId;
    }
}
