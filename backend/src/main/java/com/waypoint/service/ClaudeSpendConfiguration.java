package com.waypoint.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The ONE cumulative spending cap and ledger for every paid Claude call Waypoint makes: Wavy chat, the agent, routing,
 * cited policy answers and timesheet document extraction all receive this same instance.
 *
 * <p>What the settings actually do:
 * <ul>
 *   <li>{@code waypoint.myhr.agent.spend-cap-usd=0} (the default): NO cumulative cap. Paid requests are NOT blocked;
 *       they are bounded only by the request-rate and concurrency limits ({@link ClaudeUsageGuard} and each path's own
 *       limits) and by whatever limit is set on the provider workspace.</li>
 *   <li>a positive cap together with {@code waypoint.myhr.agent.spend-ledger-file}: every request reserves its
 *       worst-case cost against the ledger before it is sent and is refused once the cap would be exceeded; a ledger
 *       that cannot be read or written refuses everything.</li>
 *   <li>a positive cap without a ledger file: every paid request is refused (fail closed).</li>
 * </ul>
 * The ledger is a file local to one instance: it does not survive an ephemeral disk being replaced and is not shared
 * between instances, so it does not replace a spending limit set on the provider workspace itself.
 */
@Configuration(proxyBeanMethods = false)
class ClaudeSpendConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ClaudeSpendConfiguration.class);

    @Bean
    ClaudeSpendLimiter claudeSpendLimiter(@Value("${waypoint.myhr.agent.spend-cap-usd:0}") double capUsd,
                                          @Value("${waypoint.myhr.agent.spend-ledger-file:}") String ledgerFile) {
        double cap = validatedCap(capUsd);
        describe(cap, ledgerFile);
        return ClaudeSpendLimiter.fromSettings(cap, ledgerFile);
    }

    /**
     * 0 (no cap) or a positive, finite amount. A negative or non-numeric value used to be read silently as "no cap";
     * it is now a startup error, so a mistyped cap can never quietly mean unlimited spending.
     */
    static double validatedCap(double capUsd) {
        if (Double.isNaN(capUsd) || Double.isInfinite(capUsd) || capUsd < 0) {
            throw new IllegalStateException("waypoint.myhr.agent.spend-cap-usd must be 0 (no cumulative cap) or a "
                    + "positive amount in USD");
        }
        return capUsd;
    }

    /** Startup warnings that say what the configured cap really does; the values themselves are not secret. */
    static void describe(double capUsd, String ledgerFile) {
        boolean hasLedger = ledgerFile != null && !ledgerFile.isBlank();
        if (capUsd == 0) {
            log.warn("No cumulative Claude spending cap is configured (waypoint.myhr.agent.spend-cap-usd=0): paid Claude "
                    + "requests are bounded only by request-rate limits and the provider workspace's own limit");
            if (hasLedger) log.warn("waypoint.myhr.agent.spend-ledger-file is ignored because no spending cap is set");
        } else if (!hasLedger) {
            log.error("waypoint.myhr.agent.spend-cap-usd is set without waypoint.myhr.agent.spend-ledger-file: every "
                    + "paid Claude request is refused until a ledger file is configured");
        }
    }
}
