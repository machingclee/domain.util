package com.machingclee.domain.util.common.bytecodescanner;

import com.machingclee.domain.util.common.interfaces.Command;
import com.machingclee.domain.util.common.interfaces.CommandHandler;
import com.machingclee.domain.util.common.interfaces.EventQueue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventTypeScannerTest {

    @Test
    void scansEventsAddedDirectlyInHandle() {
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new DirectHandleHandler());
        assertEquals(Set.of(AlphaEvent.class), asSet(events));
    }

    @Test
    void scansEventsAddedFromPrivateHelper() {
        // Regression: handlers that emit from helpers (not handle()) left "to": []
        // when the scanner only inspected handle().
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new HelperEmitHandler());
        assertEquals(Set.of(AlphaEvent.class, BetaEvent.class), asSet(events));
    }

    @Test
    void scansBuilderPatternInHelper() {
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new BuilderHelperHandler());
        assertTrue(asSet(events).contains(AlphaEvent.class),
                "expected AlphaEvent from builder().build() in helper, got " + events);
    }

    @Test
    void scansEventEnqueuedByCollaboratorTheHandlerCalls() {
        // The handler calls history.record(eventQueue, …); the event is NEW'd
        // inside that collaborator, not in the handler.
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new CollaboratorHandler());
        assertEquals(Set.of(AlphaEvent.class, GammaEvent.class), asSet(events));
    }

    @Test
    void doesNotScanCollaboratorMethodsTheHandlerNeverCalls() {
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new CollaboratorHandler());
        assertTrue(!asSet(events).contains(BetaEvent.class),
                "unused collaborator method must not contribute events, got " + events);
    }

    @Test
    void scansEventEnqueuedFromLambdaPassedToCollaborator() {
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new LambdaCollaboratorHandler());
        assertEquals(Set.of(GammaEvent.class), asSet(events));
    }

    @Test
    void scansEventsPassedToAddAllViaListOf() {
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new ListOfAddAllHandler());
        assertEquals(Set.of(AlphaEvent.class, BetaEvent.class), asSet(events));
    }

    @Test
    void scansEventsAccumulatedInListsThenAddAll() {
        // listOf + map + plus, then addAll: events are built into a list
        // before the queue ever sees them.
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new AccumulatedAddAllHandler());
        assertEquals(Set.of(AlphaEvent.class, BetaEvent.class), asSet(events));
    }

    @Test
    void doesNotReportObjectsAddedToADifferentList() {
        List<Class<?>> events = EventTypeScanner.scanEventTypes(new SeparateListHandler());
        assertEquals(Set.of(AlphaEvent.class), asSet(events));
    }

    private static Set<Class<?>> asSet(List<Class<?>> classes) {
        return classes.stream().collect(Collectors.toSet());
    }

    // ── sample domain types ──────────────────────────────────────────

    static class AlphaEvent {
        private final String value;

        AlphaEvent(String value) {
            this.value = value;
        }

        static Builder builder() {
            return new Builder();
        }

        static class Builder {
            private String value;

            Builder value(String value) {
                this.value = value;
                return this;
            }

            AlphaEvent build() {
                return new AlphaEvent(value);
            }
        }
    }

    static class BetaEvent {
        BetaEvent() {
        }
    }

    static class GammaEvent {
        GammaEvent(String label) {
        }
    }

    /**
     * Stands in for a session service: the handler never mentions {@link GammaEvent}.
     * {@link #unused} enqueues a different event and must stay invisible.
     */
    static class HistoryRecorder {
        void record(EventQueue eventQueue, String label) {
            write(eventQueue, label);
        }

        private void write(EventQueue eventQueue, String label) {
            eventQueue.addTransactional(new GammaEvent(label));
        }

        void unused(EventQueue eventQueue) {
            eventQueue.add(new BetaEvent());
        }
    }

    static class DummyCommand implements Command<Void> {
    }

    static class DirectHandleHandler implements CommandHandler<DummyCommand, Void> {
        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            eventQueue.add(new AlphaEvent("x"));
            return null;
        }
    }

    static class HelperEmitHandler implements CommandHandler<DummyCommand, Void> {
        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            emitBoth(eventQueue);
            return null;
        }

        private void emitBoth(EventQueue eventQueue) {
            eventQueue.add(AlphaEvent.builder().value("a").build());
            eventQueue.add(new BetaEvent());
        }
    }

    static class BuilderHelperHandler implements CommandHandler<DummyCommand, Void> {
        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            emit(eventQueue);
            return null;
        }

        private void emit(EventQueue eventQueue) {
            eventQueue.add(AlphaEvent.builder().value("z").build());
        }
    }

    static class CollaboratorHandler implements CommandHandler<DummyCommand, Void> {
        private final HistoryRecorder recorder = new HistoryRecorder();

        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            eventQueue.add(new AlphaEvent("x"));
            recorder.record(eventQueue, "Create script");
            return null;
        }
    }

    static class Note {
        Note(String value) {
        }
    }

    static class ListOfAddAllHandler implements CommandHandler<DummyCommand, Void> {
        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            eventQueue.addAll(List.of(new AlphaEvent("root"), new BetaEvent()));
            return null;
        }
    }

    static class AccumulatedAddAllHandler implements CommandHandler<DummyCommand, Void> {
        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            List<Object> events = new ArrayList<>();
            events.add(new AlphaEvent("root"));
            List<Object> children = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                children.add(new AlphaEvent("child"));
            }
            events.addAll(children);
            List<Object> scripts = new ArrayList<>();
            scripts.add(new BetaEvent());
            events.addAll(scripts);
            eventQueue.addAll(events);
            return null;
        }
    }

    static class SeparateListHandler implements CommandHandler<DummyCommand, Void> {
        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            List<Object> notes = new ArrayList<>();
            notes.add(new Note("kept off the queue"));
            List<Object> events = new ArrayList<>();
            events.add(new AlphaEvent("a"));
            eventQueue.addAll(events);
            return null;
        }
    }

    static class LambdaCollaboratorHandler implements CommandHandler<DummyCommand, Void> {
        private final HistoryRecorder recorder = new HistoryRecorder();

        @Override
        public Void handle(EventQueue eventQueue, DummyCommand command) {
            Runnable record = () -> recorder.record(eventQueue, "Create script");
            record.run();
            return null;
        }
    }
}
