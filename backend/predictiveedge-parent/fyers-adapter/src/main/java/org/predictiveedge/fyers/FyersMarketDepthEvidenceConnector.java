package org.predictiveedge.fyers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.predictiveedge.intelligence.connector.EvidenceDomain;
import org.predictiveedge.intelligence.connector.EvidenceQuery;
import org.predictiveedge.intelligence.connector.EvidenceSource;
import org.predictiveedge.intelligence.connector.EvidenceSourceConnector;
import org.predictiveedge.intelligence.connector.EvidenceUnavailableException;

/**
 * Serves FYERS market depth (top five bid and ask levels with totals and OHLC) for one stock per call, using the
 * connected FYERS session. Other FYERS domains stay with the historical connector.
 */
final class FyersMarketDepthEvidenceConnector implements EvidenceSourceConnector {
    private final Function<UUID, String> authorization;
    private final FyersHttpClient client;
    private final Clock clock;

    FyersMarketDepthEvidenceConnector(FyersConnectionService connections, FyersHttpClient client) {
        this(connections::authorization, client, Clock.systemUTC());
    }

    FyersMarketDepthEvidenceConnector(Function<UUID, String> authorization, FyersHttpClient client, Clock clock) {
        this.authorization = authorization;
        this.client = client;
        this.clock = clock;
    }

    @Override public EvidenceSource source() { return EvidenceSource.FYERS; }

    @Override public boolean supports(EvidenceDomain domain) { return domain == EvidenceDomain.MARKET_DEPTH; }

    /**
     * Returns the provider depth object with a labelled request-time fallback when no observation time is present.
     */
    @Override
    public Object fetch(EvidenceDomain domain, EvidenceQuery query) {
        if (!supports(domain)) throw new EvidenceUnavailableException("FYERS does not expose " + domain);
        if (query.brokerContext() == null) {
            throw new EvidenceUnavailableException("FYERS market depth requires brokerContext");
        }
        String symbol = "NSE:" + query.symbol() + "-EQ";
        JsonNode response;
        Instant requestedAt;
        try {
            String auth = authorization.apply(query.brokerContext().userId());
            requestedAt = clock.instant();
            response = client.depth(auth, symbol);
        } catch (IllegalStateException unavailable) {
            throw new EvidenceUnavailableException(unavailable.getMessage());
        }
        JsonNode depth = response.path("d").path(symbol);
        if (!(depth instanceof ObjectNode book)) {
            throw new EvidenceUnavailableException("FYERS returned no market depth for " + symbol);
        }
        if (List.of("observedAt", "observed_at", "publishedAt", "published_at", "asOf", "as_of")
                .stream().noneMatch(book::hasNonNull)) {
            return book.deepCopy().put("observedAt", requestedAt.toString()).put("observedAtSource", "REQUEST_TIME");
        }
        return book;
    }
}
