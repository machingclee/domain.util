package com.machingclee.domain.util.common.command;

import com.machingclee.domain.util.common.audit.AfterTransactionRecord;
import com.machingclee.domain.util.common.audit.AuditConfiguration;
import com.machingclee.domain.util.common.interfaces.AuditEvent;
import com.machingclee.domain.util.common.interfaces.AuditEventRepository;
import com.machingclee.domain.util.common.interfaces.Command;
import com.machingclee.domain.util.common.interfaces.CommandHandler;
import com.machingclee.domain.util.common.interfaces.DomainEventDispatcher;
import com.machingclee.domain.util.common.interfaces.EventQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AbstractCommandBusTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void invariantValuesJoinOnNewlines() {
        assertEquals(
                "A pin whose folder or script was deleted is removed\n"
                        + "Remaining pins keep contiguous orderings 0..n-1",
                AbstractCommandBus.joinInvariantLines(new String[] {
                        "A pin whose folder or script was deleted is removed",
                        "Remaining pins keep contiguous orderings 0..n-1"
                }));
    }

    @Test
    void singleInvariantKeepsItsOwnLineBreaks() {
        assertEquals("line one\nline two",
                AbstractCommandBus.joinInvariantLines(new String[] {"    line one\n    line two"}));
        assertNull(AbstractCommandBus.joinInvariantLines(new String[0]));
        assertNull(AbstractCommandBus.joinInvariantLines(null));
    }

    @Test
    void afterTransactionHandlerSeesFailureReasonAfterStamps() {
        RecordingRepo repo = new RecordingRepo();
        AuditConfiguration audit = new AuditConfiguration();
        AtomicReference<AfterTransactionRecord> seen = new AtomicReference<>();
        audit.addAfterTransactionHandler(seen::set);

        CustomCommandAuditor<SampleEvent> auditor = new CustomCommandAuditor<>(
                repo.proxy(), SampleEvent::new, audit, null);
        CustomCommandBus invoker = new CustomCommandBus(
                mock(ApplicationContext.class),
                dispatcherThatSavesEvent(audit, new IllegalStateException("boom")),
                new TrackingTransactionManager(),
                auditor,
                repo.proxy(),
                audit);

        CommandHandler<FailingCommand, Void> handler = (queue, command) -> {
            queue.add(new SampleDomainEvent("e"));
            return null;
        };

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> invoker.send(handler, new FailingCommand()));
        assertEquals("boom", thrown.getMessage());

        AfterTransactionRecord record = seen.get();
        assertFalse(record.isCommitted());
        assertEquals(2, record.getEvents().size());
        assertTrue(record.getEvents().stream().allMatch(e -> Boolean.FALSE.equals(e.getSuccess())));
        assertTrue(record.getEvents().stream().allMatch(e -> e.getFailureReason() != null
                && e.getFailureReason().contains("boom")));
    }

    @Test
    void failureReasonKeepsAppFramesAndDropsFrameworkNoise() {
        RecordingRepo repo = new RecordingRepo();
        AuditConfiguration audit = new AuditConfiguration();
        AtomicReference<AfterTransactionRecord> seen = new AtomicReference<>();
        audit.addAfterTransactionHandler(seen::set);

        RuntimeException failure = new RuntimeException("No multiple selections are allowed");
        failure.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.machingclee.booking.policy.BookingPolicy",
                        "preventSameDayDuplicateCarBookingOn", "BookingPolicy.java", 150),
                new StackTraceElement("org.springframework.security.web.FilterChainProxy",
                        "doFilter", "FilterChainProxy.java", 237),
                new StackTraceElement("org.apache.catalina.core.StandardEngineValve",
                        "invoke", "StandardEngineValve.java", 72),
                new StackTraceElement("com.machingclee.controller.BookingController",
                        "assignCustomerToScheduledCar", "BookingController.java", 248)
        });

        CustomCommandAuditor<SampleEvent> auditor = new CustomCommandAuditor<>(
                repo.proxy(), SampleEvent::new, audit, null);
        CustomCommandBus invoker = new CustomCommandBus(
                mock(ApplicationContext.class),
                dispatcherThatSavesEvent(audit, failure),
                new TrackingTransactionManager(),
                auditor,
                repo.proxy(),
                audit);

        CommandHandler<FailingCommand, Void> handler = (queue, command) -> {
            queue.add(new SampleDomainEvent("e"));
            return null;
        };

        assertThrows(RuntimeException.class, () -> invoker.send(handler, new FailingCommand()));

        String reason = seen.get().getEvents().get(0).getFailureReason();
        assertTrue(reason.contains("No multiple selections are allowed"));
        assertTrue(reason.contains("BookingPolicy.preventSameDayDuplicateCarBookingOn"));
        assertTrue(reason.contains("BookingController.assignCustomerToScheduledCar"));
        assertFalse(reason.contains("FilterChainProxy"));
        assertFalse(reason.contains("StandardEngineValve"));
    }

    @Test
    void afterTransactionHandlerSeesCommittedSnapshot() throws Exception {
        RecordingRepo repo = new RecordingRepo();
        AuditConfiguration audit = new AuditConfiguration();
        AtomicReference<AfterTransactionRecord> seen = new AtomicReference<>();
        audit.addAfterTransactionHandler(seen::set);

        CustomCommandAuditor<SampleEvent> auditor = new CustomCommandAuditor<>(
                repo.proxy(), SampleEvent::new, audit, null);
        CustomCommandBus invoker = new CustomCommandBus(
                mock(ApplicationContext.class),
                dispatcherThatSavesEvent(audit),
                new TrackingTransactionManager(),
                auditor,
                repo.proxy(),
                audit);

        CommandHandler<OkCommand, String> handler = (queue, command) -> {
            queue.add(new SampleDomainEvent("e"));
            return "ok";
        };

        assertEquals("ok", invoker.send(handler, new OkCommand()));

        AfterTransactionRecord record = seen.get();
        assertTrue(record.isCommitted());
        assertEquals(2, record.getEvents().size());
        assertTrue(record.getEvents().stream().allMatch(e -> Boolean.TRUE.equals(e.getSuccess())));
    }

    @Test
    void nestedInvokeDoesNotRunAfterTransactionHandler() throws Exception {
        RecordingRepo repo = new RecordingRepo();
        AuditConfiguration audit = new AuditConfiguration();
        AtomicInteger afterTx = new AtomicInteger();
        audit.addAfterTransactionHandler(record -> afterTx.incrementAndGet());

        CustomCommandAuditor<SampleEvent> auditor = new CustomCommandAuditor<>(
                repo.proxy(), SampleEvent::new, audit, null);
        CustomCommandBus invoker = new CustomCommandBus(
                mock(ApplicationContext.class),
                dispatcherThatSavesEvent(audit),
                new TrackingTransactionManager(),
                auditor,
                repo.proxy(),
                audit);

        CommandHandler<OkCommand, String> nested = (queue, command) -> "nested";
        CommandHandler<OkCommand, String> top = (queue, command) -> {
            try {
                return invoker.send(nested, new OkCommand());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };

        invoker.send(top, new OkCommand());

        assertEquals(1, afterTx.get());
    }

    private static DomainEventDispatcher dispatcherThatSavesEvent(AuditConfiguration audit) {
        return dispatcherThatSavesEvent(audit, null);
    }

    private static DomainEventDispatcher dispatcherThatSavesEvent(AuditConfiguration audit, RuntimeException fail) {
        return new DomainEventDispatcher() {
            @Override
            public void dispatchNow(EventQueue eventQueue, String requestId) {
            }

            @Override
            public void dispatch(EventQueue eventQueue, String requestId) {
                if (eventQueue.getImmediateEvents().isEmpty()) {
                    return;
                }
                SampleEvent event = new SampleEvent();
                event.requestId = requestId;
                event.eventType = "SampleDomainEvent";
                event.success = true;
                try {
                    audit.executeEvent(new com.machingclee.domain.util.common.audit.EventAuditRecord(
                            "evt", requestId, event));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                if (fail != null) {
                    throw fail;
                }
            }
        };
    }

    @Test
    void buffersAndFlushesOnceAtEndOfTopLevelCommand() throws Exception {
        RecordingRepo repo = new RecordingRepo();
        AuditConfiguration audit = new AuditConfiguration();
        CustomCommandAuditor<SampleEvent> auditor = new CustomCommandAuditor<>(
                repo.proxy(), SampleEvent::new, audit, null);
        CustomCommandBus invoker = new CustomCommandBus(
                mock(ApplicationContext.class),
                dispatcherThatSavesEvent(audit, null),
                new TrackingTransactionManager(),
                auditor,
                repo.proxy(),
                audit);

        CommandHandler<OkCommand, String> handler = (queue, command) -> {
            queue.add(new SampleDomainEvent("e"));
            return "ok";
        };

        String result = invoker.send(handler, new OkCommand());

        assertEquals("ok", result);
        assertEquals(0, repo.saveCalls.get());
        assertEquals(1, repo.saveAllCalls.get());
        assertEquals(2, repo.saved.size());
        assertTrue(repo.saved.stream().allMatch(e -> Boolean.TRUE.equals(e.getSuccess())));
    }

    static final class FailingCommand implements Command<Void> {
    }

    static final class OkCommand implements Command<String> {
    }

    record SampleDomainEvent(String value) {
    }

    static final class TrackingTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() throws TransactionException {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
        }
    }

    static final class RecordingRepo {
        final List<SampleEvent> saved = new ArrayList<>();
        final AtomicInteger nextId = new AtomicInteger(1);
        final AtomicInteger saveCalls = new AtomicInteger(0);
        final AtomicInteger saveAllCalls = new AtomicInteger(0);

        void save(SampleEvent event) {
            if (event.id == null) {
                event.id = nextId.getAndIncrement();
            }
            saved.removeIf(existing -> existing.id.equals(event.id));
            saved.add(event);
        }

        @SuppressWarnings("unchecked")
        AuditEventRepository<SampleEvent> proxy() {
            return (AuditEventRepository<SampleEvent>) Proxy.newProxyInstance(
                    AuditEventRepository.class.getClassLoader(),
                    new Class<?>[]{AuditEventRepository.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "save" -> {
                            saveCalls.incrementAndGet();
                            SampleEvent event = (SampleEvent) args[0];
                            save(event);
                            yield event;
                        }
                        case "saveAll" -> {
                            saveAllCalls.incrementAndGet();
                            Iterable<SampleEvent> events = (Iterable<SampleEvent>) args[0];
                            List<SampleEvent> out = new ArrayList<>();
                            for (SampleEvent event : events) {
                                save(event);
                                out.add(event);
                            }
                            yield out;
                        }
                        case "findById" -> {
                            Integer id = (Integer) args[0];
                            yield saved.stream().filter(e -> id.equals(e.id)).findFirst();
                        }
                        case "findAllByRequestId" -> {
                            String requestId = (String) args[0];
                            yield saved.stream().filter(e -> requestId.equals(e.requestId)).toList();
                        }
                        case "toString" -> "recording-repo";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> method.getReturnType() == Optional.class ? Optional.empty() : null;
                    });
        }
    }

    static class SampleEvent implements AuditEvent {
        Integer id;
        Boolean success;
        String requestId;
        String eventType;
        String failureReason;

        @Override
        public Integer getId() {
            return id;
        }

        @Override
        public Boolean getSuccess() {
            return success;
        }

        @Override
        public String getRequestId() {
            return requestId;
        }

        @Override
        public String getEventType() {
            return eventType;
        }

        @Override
        public String getFailureReason() {
            return failureReason;
        }

        @Override
        public void setCreatedAt(Double createdAt) {
        }

        @Override
        public void setEventType(String eventType) {
            this.eventType = eventType;
        }

        @Override
        public void setPayload(String payload) {
        }

        @Override
        public void setRequestUserEmail(String requestUserEmail) {
        }

        @Override
        public void setRequestId(String requestId) {
            this.requestId = requestId;
        }

        @Override
        public void setSuccess(Boolean success) {
            this.success = success;
        }

        @Override
        public void setFailureReason(String failureReason) {
            this.failureReason = failureReason;
        }

        @Override
        public void setEventOrder(Integer order) {
        }
    }
}
