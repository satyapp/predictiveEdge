package org.predictiveedge.chart.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.regex.Pattern;
import org.predictiveedge.broker.spi.HistoricalMarketDataProvider;
import org.predictiveedge.broker.spi.LiveMarketDataInstrumentResolver;
import org.predictiveedge.chart.application.NsePreOpenCsvParser;
import org.predictiveedge.chart.application.NseTopMoversCsvParser;
import org.predictiveedge.chart.application.MarketScreenCsvAnalysisService;
import org.predictiveedge.chart.application.MarketScreenHistoricalAnalysisService;
import org.predictiveedge.chart.application.LiveMarketScreenAnalysisService;
import org.predictiveedge.chart.application.LiveMarketScreenSource;
import org.predictiveedge.chart.application.AiModelSettings;
import org.predictiveedge.chart.application.FyersIntradayApprovals;
import org.predictiveedge.chart.application.NsePriceBandChanges;
import org.predictiveedge.chart.application.NsePriceBandList;
import org.predictiveedge.chart.application.MarketScreenCsvParser;
import org.predictiveedge.chart.application.MarketScreenCsvParserRegistry;
import org.predictiveedge.chart.application.PreOpenCsvAnalysisService;
import org.predictiveedge.chart.application.PreOpenCandidateConfirmationService;
import org.predictiveedge.chart.application.IntradayListRecorder;
import org.predictiveedge.chart.application.ScreenerRunRecorder;
import org.predictiveedge.chart.application.IntradayQuoteSource;
import org.predictiveedge.chart.application.StageOneActivityStore;
import org.predictiveedge.chart.application.PreOpenIntradayAnalysisService;
import org.predictiveedge.chart.application.PreOpenLevelOnePort;
import org.predictiveedge.chart.application.PreOpenLevelTwoPort;
import org.predictiveedge.chart.application.PreOpenScalpService;
import org.predictiveedge.chart.domain.MarketScreenCandidateRanker;
import org.predictiveedge.chart.domain.MarketScreenTechnicalAnalyzer;
import org.predictiveedge.chart.domain.PreOpenIntradayAnalyzer;
import org.predictiveedge.marketintelligence.application.MarketBarQueryPort;
import org.predictiveedge.marketintelligence.application.PreOpenAuctionQueryPort;
import org.predictiveedge.marketintelligence.application.PreOpenAuctionPublicationPort;
import org.predictiveedge.intelligence.connector.IntelligenceDataConnector;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
public class ChartIntelligenceInfrastructureConfiguration {
    private static final Pattern LEVEL_ONE_PROMPT_NAME = Pattern.compile("level1-system-prompt-v(\\d+\\.\\d+)\\.txt");

    @Bean
    StageOneIntelligenceEvidenceCollector stageOneIntelligenceEvidenceCollector(
            IntelligenceDataConnector connector, ObjectMapper json,
            ObjectProvider<LiveMarketDataInstrumentResolver> instruments) {
        // The @Primary resolver is FYERS, the source of the daily historical request.
        return new StageOneIntelligenceEvidenceCollector(connector, json, instruments.getIfAvailable());
    }

    @Bean
    ScreenerRunRecorder screenerRunRecorder(StageOneActivityStore store) {
        return new ScreenerRunRecorder(store);
    }

    @Bean
    IntradayListRecorder intradayListRecorder(StageOneActivityStore store, JdbcStockAnalysisViewStore views) {
        return new IntradayListRecorder(store, views::allowsIntradayList);
    }

    @Bean
    JdbcStockAnalysisViewStore stockAnalysisViewStore(JdbcTemplate jdbc, ObjectMapper json) {
        return new JdbcStockAnalysisViewStore(jdbc, json);
    }

    @Bean
    org.predictiveedge.chart.application.StockAnalysisViews stockAnalysisViews(JdbcStockAnalysisViewStore views,
            LevelOneModel model, ObjectMapper json, IntelligenceDataConnector connector,
            HistoricalMarketDataProvider history, LiveMarketDataInstrumentResolver instruments,
            org.predictiveedge.marketintelligence.application.MarketSessionPort sessions) {
        return new PositionalStockAnalysisViews(views, model, json, connector, history, instruments, sessions,
                Clock.systemUTC());
    }

    @Bean
    org.predictiveedge.chart.application.MarketScreenOllamaAnalysisPort marketScreenAnalysisPort(
            ObjectMapper json, LevelOneModel model, StageOneIntelligenceEvidenceCollector intelligence,
            StageOneGoldenCopyFactory goldenCopies, StageOneActivityStore store, LevelOneCommand command,
            JdbcStockAnalysisViewStore views) {
        return new OllamaMarketScreenAnalysisAdapter(json, model.transport(), model.model(), model.outputTokens(),
                model.contextTokens(), Clock.systemUTC(), intelligence, goldenCopies, store, command, views);
    }

    @Bean
    StageOneGoldenCopyFactory stageOneGoldenCopyFactory(ObjectMapper json) {
        return new StageOneGoldenCopyFactory(json, Clock.systemUTC());
    }

    @Bean
    LevelOneCommand levelOneCommand(ObjectMapper json,
            @Value("${predictiveedge.ai.level-one.system-prompt:}") String systemPrompt,
            @Value("${predictiveedge.ai.level-one.system-prompt-file:}") String promptFile,
            @Value("${predictiveedge.ai.level-one.enabled-strategies:}") String enabledStrategies) {
        if (promptFile.isBlank()) return new LevelOneCommand(json, systemPrompt, enabledStrategies);
        try {
            Path path = Path.of(promptFile);
            var name = LEVEL_ONE_PROMPT_NAME.matcher(path.getFileName().toString());
            if (!name.matches()) {
                throw new IllegalStateException("Level 1 prompt file must be named level1-system-prompt-v<major>.<minor>.txt");
            }
            String prompt = Files.readString(path);
            return new LevelOneCommand(json, prompt, enabledStrategies, name.group(1) + ".0");
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Cannot read configured Level 1 prompt file: " + promptFile, failure);
        }
    }

    @Bean
    org.predictiveedge.chart.application.AnalysisRunHistoryStore analysisRunHistoryStore(JdbcTemplate jdbc) {
        return new JdbcAnalysisRunHistoryStore(jdbc);
    }

    @Bean
    JdbcChartSnapshotStore jdbcChartSnapshotStore(JdbcTemplate jdbc, ObjectMapper json) {
        return new JdbcChartSnapshotStore(jdbc, json);
    }

    @Bean
    PreOpenIntradayAnalyzer preOpenIntradayAnalyzer() {
        return new PreOpenIntradayAnalyzer(PreOpenIntradayAnalyzer.Policy.conservativeDefaults());
    }

    @Bean
    PreOpenIntradayAnalysisService preOpenIntradayAnalysisService(
            MarketBarQueryPort bars, PreOpenAuctionQueryPort preOpenSnapshots, PreOpenIntradayAnalyzer analyzer) {
        return new PreOpenIntradayAnalysisService(bars, preOpenSnapshots, analyzer);
    }

    @Bean
    NsePreOpenCsvParser nsePreOpenCsvParser() {
        return new NsePreOpenCsvParser();
    }

    @Bean
    NseTopMoversCsvParser nseTopMoversCsvParser() {
        return new NseTopMoversCsvParser();
    }

    @Bean
    MarketScreenCandidateRanker marketScreenCandidateRanker() {
        return new MarketScreenCandidateRanker();
    }

    @Bean
    MarketScreenCsvParserRegistry marketScreenCsvParserRegistry(java.util.List<MarketScreenCsvParser> adapters) {
        return new MarketScreenCsvParserRegistry(adapters);
    }

    @Bean
    MarketScreenCsvAnalysisService marketScreenCsvAnalysisService(
            MarketScreenCsvParserRegistry parsers, MarketScreenCandidateRanker ranker) {
        return new MarketScreenCsvAnalysisService(parsers, ranker, Clock.systemUTC());
    }

    @Bean
    MarketScreenTechnicalAnalyzer marketScreenTechnicalAnalyzer() {
        return new MarketScreenTechnicalAnalyzer(MarketScreenTechnicalAnalyzer.Policy.conservativeDefaults());
    }

    @Bean
    MarketScreenHistoricalAnalysisService marketScreenHistoricalAnalysisService(
            MarketScreenCsvParserRegistry parsers, MarketScreenCandidateRanker ranker,
            LiveMarketDataInstrumentResolver instruments, HistoricalMarketDataProvider history,
            MarketScreenTechnicalAnalyzer analyzer) {
        return new MarketScreenHistoricalAnalysisService(parsers, ranker, instruments, history, analyzer,
                Clock.systemUTC());
    }

    @Bean
    FyersIntradayApprovals fyersIntradayApprovals(JdbcTemplate jdbc) {
        return new FyersIntradayApprovals(new JdbcFyersIntradayApprovalStore(jdbc), Clock.systemUTC());
    }

    @Bean
    NsePriceBandChanges nsePriceBandChanges(JdbcTemplate jdbc, ObjectMapper json) {
        return new NsePriceBandChanges(new JdbcNsePriceBandChangeStore(jdbc, json), Clock.systemUTC());
    }

    @Bean
    NsePriceBandList nsePriceBandList(JdbcTemplate jdbc, ObjectMapper json) {
        return new NsePriceBandList(new JdbcNsePriceBandListStore(jdbc, json), Clock.systemUTC());
    }

    @Bean
    @ConditionalOnBean(LiveMarketScreenSource.class)
    LiveMarketScreenAnalysisService liveMarketScreenAnalysisService(
            LiveMarketScreenSource source, MarketScreenHistoricalAnalysisService downstream, FyersIntradayApprovals approvals) {
        return new LiveMarketScreenAnalysisService(source, downstream, approvals);
    }

    @Bean
    PreOpenCsvAnalysisService preOpenCsvAnalysisService(
            NsePreOpenCsvParser parser, PreOpenAuctionPublicationPort publications) {
        return new PreOpenCsvAnalysisService(parser, publications, Clock.systemUTC());
    }

    @Bean
    PreOpenCandidateConfirmationService preOpenCandidateConfirmationService(
            PreOpenIntradayAnalysisService preOpen,
            MarketBarQueryPort bars,
            org.predictiveedge.chart.application.ChartSnapshotPublicationPort publications) {
        return new PreOpenCandidateConfirmationService(preOpen, bars, publications, Clock.systemUTC());
    }

    @Bean
    @ConditionalOnProperty(prefix = "predictiveedge.ai.level-one", name = "provider",
            havingValue = "ollama", matchIfMissing = true)
    LevelOneModel ollamaLevelOneModel(
            ObjectMapper json,
            @Value("${predictiveedge.ai.ollama.model:qwen3:8b}") String model,
            @Value("${predictiveedge.ai.ollama.endpoint:http://localhost:11434/api/chat}") URI endpoint,
            @Value("${predictiveedge.ai.ollama.timeout-seconds:360}") long timeoutSeconds,
            @Value("${predictiveedge.ai.ollama.context-window-tokens:8192}") int contextTokens,
            @Value("${predictiveedge.ai.ollama.maximum-output-tokens:1024}") int outputTokens) {
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        var transport = new OllamaStructuredChatCompletionTransport(json,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), endpoint, timeout, contextTokens);
        return new LevelOneModel(transport, model, outputTokens, contextTokens);
    }

    @Bean
    @ConditionalOnProperty(prefix = "predictiveedge.ai.level-one", name = "provider", havingValue = "openrouter")
    LevelOneModel openRouterLevelOneModel(
            ObjectMapper json,
            @Value("${predictiveedge.ai.openrouter.api-key:}") String apiKey,
            @Value("${predictiveedge.ai.openrouter.level-one-model:anthropic/claude-haiku-5.5}") String model,
            @Value("${predictiveedge.ai.openrouter.endpoint:https://openrouter.ai/api/v1/chat/completions}") URI endpoint,
            @Value("${predictiveedge.ai.openrouter.timeout-seconds:180}") long timeoutSeconds,
            @Value("${predictiveedge.ai.openrouter.level-one-maximum-output-tokens:4096}") int outputTokens,
            @Value("${predictiveedge.ai.openrouter.level-one-context-window-tokens:65536}") int contextTokens,
            @Value("${predictiveedge.ai.openrouter.application-url:}") String applicationUrl,
            @Value("${predictiveedge.ai.openrouter.application-name:PredictiveEdge}") String applicationName) {
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        var transport = new OpenRouterStructuredChatCompletionTransport(json, http, endpoint, timeout,
                apiKey, applicationUrl, applicationName, true);
        return new LevelOneModel(transport, model, outputTokens, contextTokens);
    }

    @Bean
    AiModelSettings aiModelSettings(JdbcTemplate jdbc) {
        return new AiModelSettings(new JdbcAiModelSettingsStore(jdbc), Clock.systemUTC());
    }

    @Bean
    @Qualifier("ollamaPreOpenLevelOne")
    PreOpenLevelOnePort ollamaPreOpenLevelOne(ObjectMapper json,
            @Value("${predictiveedge.ai.ollama.model:qwen3:8b}") String model,
            @Value("${predictiveedge.ai.ollama.endpoint:http://localhost:11434/api/chat}") URI endpoint,
            @Value("${predictiveedge.ai.ollama.timeout-seconds:360}") long timeoutSeconds,
            @Value("${predictiveedge.ai.ollama.context-window-tokens:8192}") int contextTokens,
            @Value("${predictiveedge.ai.ollama.pre-open-parallel-requests:2}") int parallelRequests) {
        return new PreOpenLevelOneAgent(json, new OllamaStructuredChatCompletionTransport(json,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), endpoint,
                Duration.ofSeconds(timeoutSeconds), Math.min(contextTokens, PreOpenLevelOneAgent.MAXIMUM_CONTEXT_TOKENS)), model,
                parallelRequests);
    }

    /**
     * Level 1 on Haiku through OpenRouter, for users who chose it in Settings. The OpenRouter connection is made per
     * request, so a missing API key fails only this choice and not startup.
     */
    @Bean
    @Qualifier("haikuPreOpenLevelOne")
    PreOpenLevelOnePort haikuPreOpenLevelOne(ObjectMapper json,
            @Value("${predictiveedge.ai.openrouter.api-key:}") String apiKey,
            @Value("${predictiveedge.ai.openrouter.pre-open-level-one-model:anthropic/claude-haiku-5.5}") String model,
            @Value("${predictiveedge.ai.openrouter.endpoint:https://openrouter.ai/api/v1/chat/completions}") URI endpoint,
            @Value("${predictiveedge.ai.openrouter.timeout-seconds:180}") long timeoutSeconds,
            @Value("${predictiveedge.ai.openrouter.application-url:}") String applicationUrl,
            @Value("${predictiveedge.ai.openrouter.application-name:PredictiveEdge}") String applicationName) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        StructuredChatCompletionTransport openRouter = new StructuredChatCompletionTransport() {
            @Override public String provider() { return "openrouter"; }
            @Override public String complete(String requestModel, String systemPrompt, String userPrompt,
                    com.fasterxml.jackson.databind.node.ObjectNode schema, int maximumOutputTokens) {
                if (apiKey.isBlank())
                    throw new IllegalStateException("Set OPENROUTER_API_KEY to run Level 1 on Haiku, or choose Ollama in Settings.");
                return new OpenRouterStructuredChatCompletionTransport(json, http, endpoint,
                        Duration.ofSeconds(timeoutSeconds), apiKey, applicationUrl, applicationName, true)
                        .complete(requestModel, systemPrompt, userPrompt, schema, maximumOutputTokens);
            }
        };
        // Both sides are always sent at the same time: OpenRouter serves them in parallel.
        return new PreOpenLevelOneAgent(json, openRouter, model, 2);
    }

    @Bean
    PreOpenLevelTwoPort preOpenLevelTwo(ObjectMapper json,
            @Value("${predictiveedge.ai.openrouter.api-key:}") String apiKey,
            @Value("${predictiveedge.ai.openrouter.pre-open-level-two-model:anthropic/claude-haiku-5.5}") String model,
            @Value("${predictiveedge.ai.openrouter.endpoint:https://openrouter.ai/api/v1/chat/completions}") URI endpoint,
            @Value("${predictiveedge.ai.openrouter.timeout-seconds:180}") long timeoutSeconds,
            @Value("${predictiveedge.ai.openrouter.application-url:}") String applicationUrl,
            @Value("${predictiveedge.ai.openrouter.application-name:PredictiveEdge}") String applicationName) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return new OpenRouterPreOpenLevelTwo(json, () -> {
            if (apiKey.isBlank()) throw new IllegalStateException("Set OPENROUTER_API_KEY to run Level 2.");
            return new OpenRouterStructuredChatCompletionTransport(json, http, endpoint,
                    Duration.ofSeconds(timeoutSeconds), apiKey, applicationUrl, applicationName, true);
        }, model);
    }

    @Bean
    PreOpenScalpService preOpenScalpService(StageOneActivityStore store, ObjectProvider<IntradayQuoteSource> quotes,
            FyersIntradayApprovals approvals, NsePriceBandChanges bands, NsePriceBandList bandList,
            AiModelSettings models, @Qualifier("ollamaPreOpenLevelOne") PreOpenLevelOnePort ollama,
            @Qualifier("haikuPreOpenLevelOne") PreOpenLevelOnePort haiku, PreOpenLevelTwoPort levelTwo,
            LiveMarketDataInstrumentResolver instruments, HistoricalMarketDataProvider history) {
        return new PreOpenScalpService(store::latestPreOpenRows, approvals, bands, bandList,
                user -> models.preOpenLevelOne(user) == AiModelSettings.LevelOneModel.HAIKU ? haiku : ollama, levelTwo,
                instruments, history, quotes::getIfAvailable, Clock.systemUTC());
    }

    @Bean
    @ConditionalOnProperty(prefix = "predictiveedge.ai.level-two", name = "provider", havingValue = "openrouter")
    org.predictiveedge.chart.application.AdvancedAnalysisPort openRouterAdvancedAnalysisPort(
            ObjectMapper json,
            @Value("${predictiveedge.ai.openrouter.api-key:}") String apiKey,
            @Value("${predictiveedge.ai.openrouter.level-two-model:openai/gpt-6.2-sol}") String model,
            @Value("${predictiveedge.ai.openrouter.endpoint:https://openrouter.ai/api/v1/chat/completions}") URI endpoint,
            @Value("${predictiveedge.ai.openrouter.timeout-seconds:180}") long timeoutSeconds,
            @Value("${predictiveedge.ai.openrouter.level-two-maximum-output-tokens:4096}") int outputTokens,
            @Value("${predictiveedge.ai.openrouter.application-url:}") String applicationUrl,
            @Value("${predictiveedge.ai.openrouter.application-name:PredictiveEdge}") String applicationName) {
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        var transport = new OpenRouterStructuredChatCompletionTransport(json, http, endpoint, timeout,
                apiKey, applicationUrl, applicationName, false);
        return new OpenRouterAdvancedAnalysisAdapter(json, transport, model, outputTokens, Clock.systemUTC());
    }
}
