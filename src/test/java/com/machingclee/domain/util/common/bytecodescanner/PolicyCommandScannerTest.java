package com.machingclee.domain.util.common.bytecodescanner;

import com.machingclee.domain.util.common.interfaces.Command;
import com.machingclee.domain.util.common.interfaces.CommandBus;
import org.junit.jupiter.api.Test;
import org.springframework.context.event.EventListener;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PolicyCommandScannerTest {

    static class DummyEvent {
        private final String label;
        private final boolean flag;
        private final Command<?> undoCommand;
        private final Command<?> redoCommand;

        DummyEvent(String label, boolean flag, Command<?> undoCommand, Command<?> redoCommand) {
            this.label = label;
            this.flag = flag;
            this.undoCommand = undoCommand;
            this.redoCommand = redoCommand;
        }

        String getLabel() { return label; }
        boolean isFlag() { return flag; }
        Command<?> getUndoCommand() { return undoCommand; }
        Command<?> getRedoCommand() { return redoCommand; }
    }

    static class PushHistoryStepCommand implements Command<Void> {
        final String label;
        final Command<?> undoCommand;
        final Command<?> redoCommand;

        PushHistoryStepCommand(String label, Command<?> undoCommand, Command<?> redoCommand) {
            this.label = label;
            this.undoCommand = undoCommand;
            this.redoCommand = redoCommand;
        }
    }

    static class SecondaryCommand implements Command<Void> {
        final String note;

        SecondaryCommand(String note) {
            this.note = note;
        }
    }

    static class ThirdCommand implements Command<Void> {
        final String note;

        ThirdCommand(String note) {
            this.note = note;
        }
    }

    static class CollaboratorDispatcher {
        private final CommandBus commandBus;

        CollaboratorDispatcher(CommandBus commandBus) {
            this.commandBus = commandBus;
        }

        void dispatchFromCollaborator(DummyEvent event) throws Exception {
            commandBus.send(new ThirdCommand(event.getLabel()));
        }
    }

    static class SampleHistoryPolicy {
        private final CommandBus commandBus;
        private final CollaboratorDispatcher collaborator;

        SampleHistoryPolicy(CommandBus commandBus, CollaboratorDispatcher collaborator) {
            this.commandBus = commandBus;
            this.collaborator = collaborator;
        }

        @EventListener
        void onHistoryUndoRedoReady(DummyEvent event) throws Exception {
            commandBus.send(new PushHistoryStepCommand(
                    event.getLabel(),
                    event.getUndoCommand(),
                    event.getRedoCommand()
            ));
        }

        @EventListener
        void onMultiCommand(DummyEvent event) throws Exception {
            commandBus.send(new PushHistoryStepCommand(
                    event.getLabel(),
                    event.getUndoCommand(),
                    event.getRedoCommand()
            ));
            commandBus.send(new SecondaryCommand(event.getLabel()));
        }

        @EventListener
        void onWrappedPrivateHelper(DummyEvent event) throws Exception {
            dispatchViaPrivateHelper(event);
        }

        private void dispatchViaPrivateHelper(DummyEvent event) throws Exception {
            commandBus.send(new SecondaryCommand(event.getLabel()));
        }

        @EventListener
        void onWrappedCollaborator(DummyEvent event) throws Exception {
            collaborator.dispatchFromCollaborator(event);
        }

        @EventListener
        void onWrappedGenericSender(DummyEvent event) throws Exception {
            sendSafely(new SecondaryCommand(event.getLabel()));
            sendSafely(new ThirdCommand(event.getLabel()));
        }

        private void sendSafely(Command<?> cmd) {
            try {
                commandBus.send(cmd);
            } catch (Exception ignored) {
            }
        }

        @EventListener
        void onFactoryReturningCommandInterface(DummyEvent event) throws Exception {
            Command<?> cmd = buildCommand(event);
            commandBus.send(cmd);
        }

        private Command<?> buildCommand(DummyEvent event) {
            if (event.isFlag()) {
                return new SecondaryCommand(event.getLabel());
            }
            return new ThirdCommand(event.getLabel());
        }

        @EventListener
        void onLambdaDispatch(DummyEvent event) {
            Optional.ofNullable(event.getLabel()).ifPresent(label -> {
                try {
                    commandBus.send(new ThirdCommand(label));
                } catch (Exception ignored) {
                }
            });
        }
    }

    static class SampleController {
        private final CommandBus commandBus;
        private final CollaboratorDispatcher collaborator;

        SampleController(CommandBus commandBus, CollaboratorDispatcher collaborator) {
            this.commandBus = commandBus;
            this.collaborator = collaborator;
        }

        void endpointWithHelper(DummyEvent event) throws Exception {
            execute(new SecondaryCommand(event.getLabel()));
        }

        void endpointWithCollaborator(DummyEvent event) throws Exception {
            collaborator.dispatchFromCollaborator(event);
        }

        private <R> R execute(Command<R> cmd) throws Exception {
            return commandBus.send(cmd);
        }
    }

    @Test
    void detectsDirectMultiWrappedCollaboratorFactoryAndLambdaCommands() {
        Map<String, List<Class<?>>> scanned =
                PolicyCommandScanner.scanNextCommands(new SampleHistoryPolicy(null, null));

        assertEquals(List.of(PushHistoryStepCommand.class), scanned.get("onHistoryUndoRedoReady"));
        assertEquals(
                List.of(PushHistoryStepCommand.class, SecondaryCommand.class),
                scanned.get("onMultiCommand"));
        assertEquals(List.of(SecondaryCommand.class), scanned.get("onWrappedPrivateHelper"));
        assertEquals(List.of(ThirdCommand.class), scanned.get("onWrappedCollaborator"));
        assertEquals(
                List.of(SecondaryCommand.class, ThirdCommand.class),
                scanned.get("onWrappedGenericSender"));
        assertEquals(
                List.of(SecondaryCommand.class, ThirdCommand.class),
                scanned.get("onFactoryReturningCommandInterface"));
        assertEquals(List.of(ThirdCommand.class), scanned.get("onLambdaDispatch"));
    }

    @Test
    void controllerScannerFollowsWrappedHelperAndCollaboratorCalls() {
        Map<String, Set<String>> scanned = ControllerCommandScanner.scanInvokeCalls(
                SampleController.class,
                Set.of("endpointWithHelper", "endpointWithCollaborator"));

        assertEquals(
                Set.of(SecondaryCommand.class.getName().replace('.', '/')),
                scanned.get("endpointWithHelper"));
        assertEquals(
                Set.of(ThirdCommand.class.getName().replace('.', '/')),
                scanned.get("endpointWithCollaborator"));
    }
}
