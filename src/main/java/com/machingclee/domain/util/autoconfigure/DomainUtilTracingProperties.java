package com.machingclee.domain.util.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tracing / {@code @Observed} settings for {@code domain-util} internal spans
 * (names prefixed with {@code domain-util.}).
 *
 * <pre>
 * domain-util:
 *   tracing:
 *     enabled: false
 * </pre>
 *
 * Enabled by default so consumers with Micrometer Observation enabled receive
 * internal command, event, and audit spans unless explicitly turned off.
 */
@ConfigurationProperties(prefix = "domain-util.tracing")
public class DomainUtilTracingProperties {

    /**
     * Whether {@code domain-util}'s {@code @Observed} spans
     * ({@code domain-util.*}) are emitted. Default {@code true}.
     */
    private boolean enabled = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}
