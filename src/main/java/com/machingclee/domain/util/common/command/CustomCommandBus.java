package com.machingclee.domain.util.common.command;

import com.machingclee.domain.util.common.audit.AuditConfiguration;
import com.machingclee.domain.util.common.interfaces.AuditEvent;
import com.machingclee.domain.util.common.interfaces.AuditEventRepository;
import com.machingclee.domain.util.common.interfaces.CommandAuditorPort;
import com.machingclee.domain.util.common.interfaces.DomainEventDispatcher;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Concrete, ready-to-use CommandBus for consumers that do not need
 * to subclass AbstractCommandBus themselves.
 * <p>
 * Auto-config creates this bean when there is exactly one
 * {@link AuditEventRepository}. Consumers normally inject {@code CommandBus}
 * and do not declare this class.
 * <p>
 * Manual wiring (multi-PU / override):
 *
 * <pre>
 * {@code
 * @Bean
 * public CustomCommandBus commandBus(
 *         ApplicationContext context,
 *         DomainEventDispatcher dispatcher,
 *         PlatformTransactionManager tm,
 *         CommandAuditorPort<? extends AuditEvent> auditor,
 *         AuditEventRepository<? extends AuditEvent> repo,
 *         AuditConfiguration audit) {
 *     return new CustomCommandBus(context, dispatcher, tm, auditor, repo, audit);
 * }
 * }
 * </pre>
 */
public class CustomCommandBus extends AbstractCommandBus<AuditEvent> {

    public CustomCommandBus(
            ApplicationContext context,
            DomainEventDispatcher domainEventDispatcher,
            PlatformTransactionManager transactionManager,
            CommandAuditorPort<? extends AuditEvent> auditor,
            AuditEventRepository<? extends AuditEvent> eventRepository
    ) {
        this(context, domainEventDispatcher, transactionManager, auditor, eventRepository, null);
    }

    @SuppressWarnings("unchecked")
    public CustomCommandBus(
            ApplicationContext context,
            DomainEventDispatcher domainEventDispatcher,
            PlatformTransactionManager transactionManager,
            CommandAuditorPort<? extends AuditEvent> auditor,
            AuditEventRepository<? extends AuditEvent> eventRepository,
            AuditConfiguration auditConfiguration
    ) {
        super(context, domainEventDispatcher, transactionManager,
                (CommandAuditorPort<AuditEvent>) auditor,
                (AuditEventRepository<AuditEvent>) eventRepository,
                auditConfiguration);
    }
}
