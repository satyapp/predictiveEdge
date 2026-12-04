package org.predictiveedge.chart.api;

import java.util.List;
import java.util.UUID;
import org.predictiveedge.chart.application.StockAnalysisViews;
import org.predictiveedge.identity.application.IdentityService.AuthenticatedIdentity;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chart-intelligence/v1/stock-analysis-views")
@ConditionalOnBean(StockAnalysisViews.class)
public class StockAnalysisViewController {
    private final StockAnalysisViews views;

    public StockAnalysisViewController(StockAnalysisViews views) {
        this.views = views;
    }

    @GetMapping("/suggested-horizon")
    public StockAnalysisViews.Horizon suggestedHorizon() {
        return views.suggestedHorizon();
    }

    @GetMapping("/{searchId}/{symbol}")
    public List<StockAnalysisViews.View> find(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable UUID searchId, @PathVariable String symbol) {
        return views.find(identity.user().id(), searchId, symbol);
    }

    @PostMapping("/{searchId}/{symbol}/{horizon}")
    public StockAnalysisViews.View generate(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable UUID searchId, @PathVariable String symbol, @PathVariable StockAnalysisViews.Horizon horizon) {
        return views.generate(identity.user().id(), searchId, symbol, horizon);
    }
}
