package com.machingclee.domain.util.common.dto;

import java.util.List;

/**
 * One event → policy → command(s) link in the event-storming graph.
 *
 * @param fromEvent        simple name of the event the policy listens to, or null
 * @param toCommand        simple name of the first command the policy dispatches, or null
 * @param invariant        business rule the policy enforces, or null
 * @param fromEventContext {@code @BoundedContext} on the event type (class, else
 *                         package). Lets the visualizer place an event that no
 *                         command emits — e.g. one published through
 *                         {@code ExternalEventPublisher} — inside its bounding box.
 *                         Empty when the event carries no annotation; ignored for
 *                         events a command already emits, which inherit the
 *                         command's box.
 * @param toCommands       all commands the policy listener dispatches, in scan order
 */
public record PolicyFlowEntryDTO(String fromEvent, String toCommand, String invariant,
                                 String fromEventContext, List<String> toCommands) {
    public PolicyFlowEntryDTO {
        fromEventContext = fromEventContext != null ? fromEventContext : "";
        if (toCommands == null) {
            toCommands = toCommand != null ? List.of(toCommand) : List.of();
        } else {
            toCommands = List.copyOf(toCommands);
        }
        if (toCommand == null && !toCommands.isEmpty()) {
            toCommand = toCommands.get(0);
        }
    }

    public PolicyFlowEntryDTO(String fromEvent, String toCommand, String invariant,
                              String fromEventContext) {
        this(fromEvent, toCommand, invariant, fromEventContext,
                toCommand != null ? List.of(toCommand) : List.of());
    }

    public PolicyFlowEntryDTO(String fromEvent, String toCommand, String invariant) {
        this(fromEvent, toCommand, invariant, "");
    }

    public PolicyFlowEntryDTO() {
        this(null, null, null, "");
    }
}
