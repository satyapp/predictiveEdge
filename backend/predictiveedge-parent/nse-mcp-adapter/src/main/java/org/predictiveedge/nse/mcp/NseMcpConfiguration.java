package org.predictiveedge.nse.mcp;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.predictiveedge.chart.application.LiveMarketScreenSource;
import org.predictiveedge.chart.application.Nifty500Universe;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(NseMcpProperties.class)
public class NseMcpConfiguration {
    /** Uses the public index file, so it does not depend on the NSE MCP connection. */
    @Bean
    Nifty500Universe nifty500Universe() {
        return new NiftyIndicesNifty500Universe(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), Clock.systemUTC());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "predictiveedge.nse.mcp", name = "enabled", havingValue = "true")
    NseMcpGateway nseMcpGateway(NseMcpProperties properties) {
        var timeout = properties.requiredRequestTimeout();
        Map<NseMcpServer, NseMcpOperations> operations = Map.of(
                NseMcpServer.BHAVCOPY,
                new SdkNseMcpOperations(properties.requiredUrl(NseMcpServer.BHAVCOPY), timeout),
                NseMcpServer.CM_MARKET,
                new SdkNseMcpOperations(properties.requiredUrl(NseMcpServer.CM_MARKET), timeout));
        return new NseMcpGateway(operations);
    }

    @Bean
    @ConditionalOnProperty(prefix = "predictiveedge.nse.mcp", name = "enabled", havingValue = "true")
    LiveMarketScreenSource nseMcpLiveMarketScreenSource(NseMcpGateway gateway, ObjectMapper json,
            Nifty500Universe nifty500) {
        return new NseMcpLiveMarketScreenSource(gateway, json, Clock.systemUTC(), nifty500);
    }
}
