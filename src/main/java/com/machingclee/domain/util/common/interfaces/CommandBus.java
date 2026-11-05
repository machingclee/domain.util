package com.machingclee.domain.util.common.interfaces;

import com.machingclee.domain.util.common.dto.FlowResponseDTO;

public interface CommandBus {
    <T extends Command<R>, R> R send(CommandHandler<T, R> handler, T command) throws Exception;

    <R> R send(Command<R> command) throws Exception;
    <R> R send(Command<R> command, String requestId) throws Exception;

    FlowResponseDTO getFlow();
}
