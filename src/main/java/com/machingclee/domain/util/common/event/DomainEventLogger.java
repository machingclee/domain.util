package com.machingclee.domain.util.common.event;

import com.machingclee.domain.util.common.ExecutionContext;
import com.machingclee.domain.util.common.MdcContextKeys;
import com.machingclee.domain.util.common.RequestSequence;
import com.machingclee.domain.util.common.audit.AuditConfiguration;
import com.machingclee.domain.util.common.audit.EventAuditRecord;
import com.machingclee.domain.util.common.event.enums.DispatchTiming;
import com.machingclee.domain.util.common.interfaces.AuditEvent;
import com.machingclee.domain.util.common.interfaces.AuditEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.micrometer.observation.annotation.Observed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.function.Supplier;

/**
 * Persists domain events using the injected audit repository.
 * <p>
 * Physical storage (table name, Postgres schema, datasource) is decided
 * entirely
 * by the consumer's {@link AuditEvent} entity (e.g. {@code @Table}) and
 * {@link AuditEventRepository} — not by this library.
 * <p>
 * Auto-config creates one logger when there is a single
 * {@link AuditEventRepository} bean. Register your own only to override that
 * bean or to target a specific persistence unit:
 *
 * <pre>
 * {@code
 * @Component
 * public class SomeDomainDomainEventLogger extends DomainEventLogger {
 *     public SomeDomainDomainEventLogger(SomeDomainEventRepository repo,
 *             ApplicationEventPublisher publisher) {
 *         super(repo, SomeDomainEvent::new, publisher);
 *     }
 * }
 * }
 * </pre>
 * <p>
 * Prefer a single logger bean. Multiple logger beans would each receive every
 * {@link EventWrapper} and may double-write.
 */
public class DomainEventLogger {

    private static final Logger logger = LoggerFactory.getLogger(DomainEventLogger.class);

    private final ObjectMapper objectMapper = new ObjectMapper()
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);

    private final AuditEventRepository<AuditEvent> eventRepository;
    private final Supplier<AuditEvent> eventFactory;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final AuditConfiguration audit;

    public DomainEventLogger(AuditEventRepository<? extends AuditEvent> eventRepository,
            Supplier<? extends AuditEvent> eventFactory,
            ApplicationEventPublisher applicationEventPublisher) {
        this(eventRepository, eventFactory, applicationEventPublisher, new AuditConfiguration(), null);
    }

    @SuppressWarnings("unchecked")
    public DomainEventLogger(AuditEventRepository<? extends AuditEvent> eventRepository,
            Supplier<? extends AuditEvent> eventFactory,
            ApplicationEventPublisher applicationEventPublisher,
            AuditConfiguration audit,
            PlatformTransactionManager transactionManager) {
        this.eventRepository = (AuditEventRepository<AuditEvent>) eventRepository;
        this.eventFactory = (Supplier<AuditEvent>) eventFactory;
        this.applicationEventPublisher = applicationEventPublisher;
        this.audit = audit;
        audit.bindOriginalEventAuditHandler(record ->
                this.eventRepository.save(record.getAuditEvent()));
        audit.bindTransactionManager(transactionManager);
    }

    @EventListener
    @Observed(name = "domain-util.event.record-sync", contextualName = "DomainEventLogger.recordSynchronousEvent")
    public void recordSynchronousEvent(EventWrapper<Object> wrapperEvent) {
        if (wrapperEvent.getTiming() != DispatchTiming.IMMEDIATE)
            return;
        try {
            persistEventWithPreciseTiming(wrapperEvent);
        } catch (Exception e) {
            logger.warn("Failed to persist synchronous event: {}", e.getMessage(), e);
        }
    }

    /**
     * Listens for post-commit EventWrappers. The {@code fallbackExecution = true}
     * is required so that events dispatched inside a
     * {@code TransactionSynchronization.afterCommit()} callback (where there is
     * no longer an active transaction) are still recorded — without it Spring
     * would silently skip the listener and the event would never be logged.
     * <p>
     * For the canonical within-transaction case this listener still fires
     * only after the enclosing transaction commits, preserving the existing
     * deferred semantics.
     * <p>
     * {@link #persistEventWithPreciseTiming} assigns {@code event_order} via
     * {@link RequestSequence#next(String)} using the resolved request id
     * (MDC or {@link ExecutionContext}), so order stays correct even when MDC
     * has already been cleared by the time this listener runs.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @Observed(name = "domain-util.event.record-tx", contextualName = "DomainEventLogger.recordTransactionalEvent")
    public void recordTransactionalEvent(EventWrapper<Object> wrapperEvent) {
        if (wrapperEvent.getTiming() != DispatchTiming.POST_COMMIT)
            return;
        try {
            persistEventWithPreciseTiming(wrapperEvent);
        } catch (Exception e) {
            logger.warn("Failed to persist transactional event: {}", e.getMessage(), e);
        }
    }

    private void persistEventWithPreciseTiming(EventWrapper<Object> wrappedEvent) throws Exception {
        Object event = wrappedEvent.getEvent();
        ExecutionContext ctx = wrappedEvent.getContext();

        String rawId = MDC.get(MdcContextKeys.REQUEST_ID);
        if ((rawId == null || rawId.isBlank()) && ctx != null) {
            rawId = ctx.requestId();
        }
        String requestId = rawId != null ? rawId : "";

        String userId = (ctx != null && ctx.userEmail() != null) ? ctx.userEmail() : "";
        String eventTypeName = event.getClass().getSimpleName();
        String commandAwareEventType = (ctx != null && ctx.commandName() != null)
                ? ctx.commandName() + " > " + eventTypeName
                : eventTypeName;

        long uniqueTimestamp = System.currentTimeMillis() + (System.nanoTime() % 1000);

        AuditEvent eventToSave = eventFactory.get();
        eventToSave.setCreatedAt((double) uniqueTimestamp);
        eventToSave.setEventType(commandAwareEventType);
        eventToSave.setPayload(writePayload(event));
        eventToSave.setRequestUserEmail(userId);
        eventToSave.setRequestId(requestId);
        // Prefer the resolved request id over MDC alone — POST_COMMIT logging
        // may run after a dispatcher finally-block cleared MDC.
        eventToSave.setEventOrder(RequestSequence.next(requestId.isBlank() ? null : requestId));
        eventToSave.setSuccess(true);

        audit.executeEvent(new EventAuditRecord(event, requestId, eventToSave, wrappedEvent));
        logger.info("AUDIT: Event [{}] saved with createdAt={}", commandAwareEventType, uniqueTimestamp);
    }

    private String writePayload(Object event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize domain event", e);
        }
    }
}
