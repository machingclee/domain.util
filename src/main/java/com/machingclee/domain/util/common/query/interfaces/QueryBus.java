package com.machingclee.domain.util.common.query.interfaces;

/**
 * QueryBus is responsible for routing queries to their appropriate
 * handlers.
 * Unlike CommandBus, queries are read-only operations and:
 * - Do not produce domain events
 * - Use read-only transactions (@Transactional(readOnly = true))
 * - Are typically lighter weight
 * - Can be cached or optimized for read performance
 */
public interface QueryBus {
    /**
     * Sends the query to its handler.
     *
     * @param query The query to execute
     * @return The query result
     */
    <R> R send(Query<R> query) throws Exception;
}
