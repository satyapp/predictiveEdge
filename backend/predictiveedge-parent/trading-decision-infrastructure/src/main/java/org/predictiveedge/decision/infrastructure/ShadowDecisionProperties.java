package org.predictiveedge.decision.infrastructure;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("predictiveedge.shadow-decision")
public class ShadowDecisionProperties {
    private boolean enabled;
    private UUID userId;
    private String venue = "NSE";
    private String instrumentId;
    private BigDecimal minimumDirectionalProbability = BigDecimal.valueOf(.55);
    private List<StrategyApprovalProperties> strategies = new ArrayList<>();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public String getVenue() { return venue; }
    public void setVenue(String venue) { this.venue = venue; }
    public String getInstrumentId() { return instrumentId; }
    public void setInstrumentId(String instrumentId) { this.instrumentId = instrumentId; }
    public BigDecimal getMinimumDirectionalProbability() { return minimumDirectionalProbability; }
    public void setMinimumDirectionalProbability(BigDecimal value) { this.minimumDirectionalProbability = value; }
    public List<StrategyApprovalProperties> getStrategies() { return strategies; }
    public void setStrategies(List<StrategyApprovalProperties> strategies) { this.strategies = strategies; }

    /** Governed strategy approval; the strategy is usable only until its expiry and only with a validation reference. */
    public static class StrategyApprovalProperties {
        private String strategyId;
        private String version;
        private String validationReference;
        private Instant approvedUntil;

        public String getStrategyId() { return strategyId; }
        public void setStrategyId(String strategyId) { this.strategyId = strategyId; }
        public String getVersion() { return version; }
        public void setVersion(String version) { this.version = version; }
        public String getValidationReference() { return validationReference; }
        public void setValidationReference(String validationReference) { this.validationReference = validationReference; }
        public Instant getApprovedUntil() { return approvedUntil; }
        public void setApprovedUntil(Instant approvedUntil) { this.approvedUntil = approvedUntil; }
    }
}
