package com.machingclee.domain.util.autoconfigure;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationPredicate;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class DomainUtilTracingAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DomainUtilAutoConfiguration.class));

    @Test
    void tracingEnabledByDefaultDoesNotRegisterSuppressingPredicate() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(DomainUtilTracingProperties.class).isEnabled()).isTrue();
            assertThat(context).doesNotHaveBean("domainUtilObservationPredicate");
        });
    }

    @Test
    void tracingDisabledRegistersPredicateThatSuppressesOnlyDomainUtilSpans() {
        contextRunner
                .withPropertyValues("domain-util.tracing.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(DomainUtilTracingProperties.class).isEnabled()).isFalse();
                    assertThat(context).hasBean("domainUtilObservationPredicate");

                    ObservationPredicate predicate = context.getBean(
                            "domainUtilObservationPredicate", ObservationPredicate.class);
                    Observation.Context ctx = new Observation.Context();

                    assertThat(predicate.test("domain-util.command.send", ctx)).isFalse();
                    assertThat(predicate.test("domain-util.audit.flush-buffer", ctx)).isFalse();
                    assertThat(predicate.test("UpdateTicketCommand", ctx)).isTrue();
                    assertThat(predicate.test("http.server.requests", ctx)).isTrue();
                });
    }
}
