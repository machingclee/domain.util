package com.machingclee.domain.util.common.command;

import com.machingclee.domain.util.annotation.Actor;
import com.machingclee.domain.util.annotation.BoundedContext;
import com.machingclee.domain.util.common.MdcContextKeys;
import com.machingclee.domain.util.common.RequestSequence;
import com.machingclee.domain.util.common.audit.AuditConfiguration;
import com.machingclee.domain.util.common.bytecodescanner.ControllerCommandScanner;
import com.machingclee.domain.util.common.bytecodescanner.EntityTypeScanner;
import com.machingclee.domain.util.common.bytecodescanner.EventTypeScanner;
import com.machingclee.domain.util.common.bytecodescanner.ExternalEventScanner;
import com.machingclee.domain.util.common.bytecodescanner.PolicyCommandScanner;
import com.machingclee.domain.util.common.dto.*;
import com.machingclee.domain.util.common.event.SmartEventQueue;
import com.machingclee.domain.util.common.event.specialevent.ToBeArrangedEvent;
import com.machingclee.domain.util.common.interfaces.*;
import io.micrometer.observation.annotation.Observed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Abstract base class for CommandBuses.
 * <p>
 * All shared invocation logic lives here. Subclasses only provide:
 * - the auditor
 * - the event repository (entity {@code @Table} decides physical storage)
 * - the transaction manager (injected by the subclass constructor)
 * <p>
 * Generic type E is the audit event entity persisted by this invoker.
 * Designed for a single pipeline per application: the invoker registers all
 * {@link CommandHandler} beans in the context.
 */
public abstract class AbstractCommandBus<E extends AuditEvent> implements CommandBus {

    private static final Logger logger = LoggerFactory.getLogger(AbstractCommandBus.class);

    private final DomainEventDispatcher domainEventDispatcher;
    private final ApplicationContext context;

    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate requiresNewTemplate;

    private final List<CommandEventFlowDTO> commandEventFlowList = new ArrayList<>();
    private final Map<String, PolicyDetailDTO> policyDetails = new HashMap<>();
    /**
     * Event types a policy listens to, keyed by simple name. Used to reflect the
     * payload schema of events no command emits, which the flow list never sees.
     */
    private final Map<String, Class<?>> listenedEventTypes = new LinkedHashMap<>();
    /**
     * Event types handed to {@link com.machingclee.domain.util.common.event.ExternalEventPublisher},
     * keyed by simple name. A published event is the start of a chain, so it has
     * to be listed even when no policy listens to it yet.
     */
    private final Map<String, Class<?>> publishedEventTypes = new LinkedHashMap<>();
    /**
     * Nested DTO field schemas keyed by readable type name (e.g.
     * BookingScheduledCar.DTO).
     */
    private final Map<String, Map<String, Object>> dtoRegistry = new LinkedHashMap<>();

    private volatile Map<Class<?>, CommandHandler<?, ?>> handlerMap;

    private final CommandAuditorPort<E> auditor;
    private final AuditEventRepository<E> eventRepository;
    private final AuditConfiguration auditConfiguration;

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    protected AbstractCommandBus(
            ApplicationContext context,
            DomainEventDispatcher domainEventDispatcher,
            PlatformTransactionManager transactionManager,
            CommandAuditorPort<E> auditor,
            AuditEventRepository<E> eventRepository) {
        this(context, domainEventDispatcher, transactionManager, auditor, eventRepository, null);
    }

    protected AbstractCommandBus(
            ApplicationContext context,
            DomainEventDispatcher domainEventDispatcher,
            PlatformTransactionManager transactionManager,
            CommandAuditorPort<E> auditor,
            AuditEventRepository<E> eventRepository,
            AuditConfiguration auditConfiguration) {
        this.domainEventDispatcher = domainEventDispatcher;
        this.context = context;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.auditor = auditor;
        this.eventRepository = eventRepository;
        this.auditConfiguration = auditConfiguration;
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    @Override
    public FlowResponseDTO getFlow() {
        getHandlerMap(); // trigger lazy init
        Map<String, Map<String, Object>> schema = commandEventFlowList.stream()
                .flatMap(f -> f.to().stream())
                .collect(Collectors.toMap(
                        EventPayloadDTO::event,
                        e -> {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> payload = (Map<String, Object>) e.payload();
                            return payload;
                        },
                        (existing, replacement) -> existing,
                        LinkedHashMap::new));
        // Events no command emits (external events) never pass through the flow
        // list above, so reflect their payload schema here or the diagram has
        // nothing to expand for them. Published events come first: a publish is
        // what makes an event external, whether or not a policy listens yet.
        for (String eventName : publishedEventTypes.keySet()) {
            if (!schema.containsKey(eventName)) {
                schema.put(eventName, eventPayloadSchema(eventName));
            }
        }
        for (PolicyDetailDTO policy : policyDetails.values()) {
            for (PolicyFlowEntryDTO flow : policy.flows()) {
                if (flow.fromEvent() != null && !schema.containsKey(flow.fromEvent())) {
                    schema.put(flow.fromEvent(), eventPayloadSchema(flow.fromEvent()));
                }
            }
        }
        return new FlowResponseDTO(
                new ArrayList<>(commandEventFlowList),
                new HashMap<>(policyDetails),
                schema,
                new LinkedHashMap<>(dtoRegistry),
                List.of(),
                Map.of(),
                List.of(),
                Map.of());
    }

    @Override
    @Observed(name = "domain-util.command.send", contextualName = "CommandBus.send")
    public <R> R send(Command<R> command) throws Exception {
        return send(command, (String) null);
    }

    public <R> R send(Command<R> command, String requestId) throws Exception {
        CommandHandler<?, ?> handler = getHandlerMap().get(command.getClass());
        if (handler == null) {
            throw new IllegalArgumentException(
                    "No handler registered for command: " + command.getClass().getSimpleName());
        }
        return send((CommandHandler<Command<R>, R>) handler, command, requestId);
    }

    @Override
    @Observed(name = "domain-util.command.send", contextualName = "CommandBus.send")
    public <T extends Command<R>, R> R send(CommandHandler<T, R> handler, T command) throws Exception {
        return send(handler, command, null);
    }

    public <T extends Command<R>, R> R send(CommandHandler<T, R> handler, T command, String overrideRequestId)
            throws Exception {
        String existingRequestId = overrideRequestId != null ? overrideRequestId : MDC.get(MdcContextKeys.REQUEST_ID);
        String requestId = existingRequestId != null ? existingRequestId : UUID.randomUUID().toString();
        boolean isNestedCommand = overrideRequestId == null && MDC.get(MdcContextKeys.REQUEST_ID) != null;

        // 1. Set requestId in MDC first — all subsequent logging will carry it
        MDC.put(MdcContextKeys.REQUEST_ID, requestId);

        logger.info("Command: {}, isNested: {}, requestId: {}",
                command.getClass().getSimpleName(), isNestedCommand, requestId);

        if (!isNestedCommand && auditConfiguration != null) {
            auditConfiguration.beginBuffer(requestId);
        }

        // 2. Log the command before any business logic. When per-request
        // buffering is active (default pipeline with no custom row handlers),
        // the row is kept in memory and flushed once in finally.
        E commandEvent = auditor.logCommandInTransaction(command, requestId);

        boolean committed = false;
        try {
            R result;

            if (isNestedCommand && TransactionSynchronizationManager.isSynchronizationActive()) {
                logger.debug("Executing nested command in existing transaction");
                SmartEventQueue eventQueue = new SmartEventQueue();
                try {
                    // 1. Execute business logic
                    result = handler.handle(eventQueue, command);

                    // 2. Dispatch — DomainEventLogger @EventListener persists each EventWrapper
                    // in its own REQUIRES_NEW transaction, so logs survive any outer rollback.
                    domainEventDispatcher.dispatch(eventQueue, requestId);

                    // 3. Mark command as successful in REQUIRES_NEW.
                    // The command audit row was inserted by logCommandInTransaction
                    // (REQUIRES_NEW) while the parent TX was already open. Under MySQL
                    // REPEATABLE READ the parent snapshot cannot see that row, so
                    // findById/setSuccess in the outer PC is a silent no-op. logSuccess
                    // mirrors logFailure and commits the flag in a fresh transaction.
                    // Skip when an override did not persist the row (id is null).
                    stampCommandSuccess(commandEvent);
                } catch (Exception e) {
                    // Stamp failure on this nested command's audit row only.
                    // Do NOT call markEventsFailed(requestId, ...) here — the
                    // parent command's events were already committed with
                    // success=true and must never be retroactively failed
                    // by a downstream nested command failure.
                    stampCommandFailure(commandEvent, e);
                    throw e;
                }
            } else {
                logger.debug("Executing top-level command in new transaction");
                final R[] resultHolder = (R[]) new Object[1];
                final Exception[] exceptionHolder = new Exception[1];

                try {
                    transactionTemplate.execute(status -> {
                        try {
                            SmartEventQueue eventQueue = new SmartEventQueue();
                            try {
                                // 1. Execute business logic
                                resultHolder[0] = handler.handle(eventQueue, command);

                                // 2. Dispatch — DomainEventLogger @EventListener persists each
                                // EventWrapper in its own REQUIRES_NEW transaction.
                                domainEventDispatcher.dispatch(eventQueue, requestId);

                                // 3. Mark command as successful via the auditor (REQUIRES_NEW)
                                // so this path cannot bypass an override that skipped save.
                                stampCommandSuccess(commandEvent);
                            } catch (Exception e) {
                                exceptionHolder[0] = e;
                                status.setRollbackOnly();
                            }
                        } catch (Exception e) {
                            exceptionHolder[0] = e;
                            status.setRollbackOnly();
                        }
                        return null;
                    });
                } catch (org.springframework.transaction.UnexpectedRollbackException ignored) {
                    // transaction was rolled back via setRollbackOnly() — real cause is in
                    // exceptionHolder
                } catch (RuntimeException e) {
                    // flush-time failures (e.g. ConstraintViolationException during commit)
                    // happen outside the inner try/catch — capture them so the failure
                    // is audited below
                    exceptionHolder[0] = e;
                }

                if (exceptionHolder[0] != null) {
                    // Stamp failure on this command's audit row only.
                    stampCommandFailure(commandEvent, exceptionHolder[0]);
                    // markEventsFailed is only for true top-level failures.
                    // Nested commands (same requestId from MDC, e.g. policy-dispatched
                    // notification after a POST_COMMIT event) must not retroactively
                    // fail the parent command / already-committed domain events.
                    // isNestedCommand can be true while isSynchronizationActive is false
                    // (afterCommit has no TX) — that still uses this branch for a fresh
                    // TX, but must keep the nested failure semantics.
                    if (!isNestedCommand) {
                        markEventsFailed(requestId, stackTraceOf(exceptionHolder[0]));
                    }
                    throw exceptionHolder[0];
                }

                result = resultHolder[0];
            }

            committed = true;
            logger.info("Command completed successfully: {}", command.getClass().getSimpleName());
            return result;
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            logger.error("Command failed: {}, error: {}",
                    command.getClass().getSimpleName(), cause.getMessage(), cause);
            throw e;
        } catch (Exception e) {
            logger.error("Command failed: {}, error: {}",
                    command.getClass().getSimpleName(), e.getMessage(), e);
            throw e;
        } finally {
            if (!isNestedCommand) {
                if (auditConfiguration != null) {
                    auditConfiguration.flushBuffer(requestId, eventRepository);
                }
                runAfterTransaction(requestId, committed);
                RequestSequence.clear();
                MDC.clear();
            }
        }
    }

    /**
     * After the command TX and {@link #stampCommandFailure} /
     * {@link #markEventsFailed}, so {@code getEvents()} includes
     * {@code failure_reason}. Nested invokes skip this — the top-level
     * invoke owns the requestId snapshot.
     */
    private void runAfterTransaction(String requestId, boolean committed) {
        if (auditConfiguration == null) {
            return;
        }
        auditConfiguration.executeAfterTransaction(requestId, committed, eventRepository);
    }

    // -------------------------------------------------------------------------
    // Failure helpers

    private void stampCommandSuccess(E commandEvent) {
        Integer id = commandEvent.getId();
        if (id == null) {
            if (auditConfiguration != null && auditConfiguration.isBuffering(commandEvent.getRequestId())) {
                commandEvent.setSuccess(true);
            }
            return;
        }
        auditor.logSuccess(id);
    }

    private void stampCommandFailure(E commandEvent, Throwable error) {
        Integer id = commandEvent.getId();
        if (id == null) {
            if (auditConfiguration != null && auditConfiguration.isBuffering(commandEvent.getRequestId())) {
                commandEvent.setSuccess(false);
                commandEvent.setFailureReason(stackTraceOf(error));
            }
            return;
        }
        auditor.logFailure(id, stackTraceOf(error));
    }

    /**
     * Compact stack for {@code failure_reason}: type + message and
     * application / library frames. Servlet / security / Tomcat / JDK
     * frames are omitted.
     */
    private static String stackTraceOf(Throwable t) {
        if (t == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        appendCompactTrace(sb, t, false, Collections.newSetFromMap(new IdentityHashMap<>()));
        return sb.toString();
    }

    private static void appendCompactTrace(StringBuilder sb, Throwable t, boolean causedBy,
            Set<Throwable> seen) {
        if (!seen.add(t)) {
            return;
        }
        if (causedBy) {
            sb.append("Caused by: ");
        }
        sb.append(t).append('\n');
        for (StackTraceElement element : t.getStackTrace()) {
            if (isApplicationFrame(element.getClassName())) {
                sb.append("\tat ").append(element).append('\n');
            }
        }
        if (t.getCause() != null) {
            appendCompactTrace(sb, t.getCause(), true, seen);
        }
    }

    private static boolean isApplicationFrame(String className) {
        return !className.startsWith("java.")
                && !className.startsWith("jdk.")
                && !className.startsWith("sun.")
                && !className.startsWith("jakarta.servlet.")
                && !className.startsWith("org.springframework.")
                && !className.startsWith("org.apache.catalina.")
                && !className.startsWith("org.apache.tomcat.")
                && !className.startsWith("org.apache.coyote.")
                && !className.startsWith("org.aspectj.");
    }

    /**
     * Marks all domain-event records that were committed by DomainEventLogger
     * for this requestId as failed. Runs in a fresh REQUIRES_NEW transaction
     * so it always commits even when the caller is in a rolled-back context.
     */
    private void markEventsFailed(String requestId, String reason) {
        if (auditConfiguration != null && auditConfiguration.isBuffering(requestId)) {
            auditConfiguration.markEventsFailed(requestId, reason);
            return;
        }
        requiresNewTemplate.execute(status -> {
            eventRepository.findAllByRequestId(requestId).forEach(evt -> {
                if (Boolean.FALSE.equals(evt.getSuccess()))
                    return; // command record — already handled
                evt.setSuccess(false);
                evt.setFailureReason(reason);
                eventRepository.save(evt);
            });
            return null;
        });
        if (auditConfiguration != null) {
            auditConfiguration.markEventsFailed(requestId, reason);
        }
    }

    // -------------------------------------------------------------------------
    // Handler map construction — lazy, like Kotlin's `by lazy {}`

    private Map<Class<?>, CommandHandler<?, ?>> getHandlerMap() {
        if (handlerMap == null) {
            synchronized (this) {
                if (handlerMap == null) {
                    handlerMap = buildHandlerMap();
                }
            }
        }
        return handlerMap;
    }

    private Map<Class<?>, CommandHandler<?, ?>> buildHandlerMap() {
        List<Policy> policies = new ArrayList<>(context.getBeansOfType(Policy.class).values());
        logger.info("[{}] Found {} policy bean(s)", getClass().getSimpleName(), policies.size());

        @SuppressWarnings("rawtypes")
        List<CommandHandler<?, ?>> allHandlers = context.getBeansOfType(CommandHandler.class)
                .values()
                .stream()
                .map(h -> (CommandHandler<?, ?>) h)
                .collect(Collectors.toList());
        logger.info("[{}] Found {} total CommandHandler bean(s): {}", getClass().getSimpleName(), allHandlers.size(),
                allHandlers.stream().map(h -> AopUtils.getTargetClass(h).getSimpleName()).collect(Collectors.toList()));

        List<CommandHandler<?, ?>> commandHandlers = allHandlers;

        Map<Class<?>, CommandHandler<?, ?>> map = new HashMap<>();

        // 2. Scan controller endpoints — map HTTP endpoints to Commands
        Map<String, ControllerCommandScanner.EndpointInfo> endpointMap = ControllerCommandScanner
                .scanEndpoints(context);
        logger.info("[{}] Auto-detected {} controller endpoint(s)",
                getClass().getSimpleName(), endpointMap.size());

        for (CommandHandler<?, ?> handler : commandHandlers) {
            Class<?> commandClass = extractCommandClass(handler);
            if (commandClass == null) {
                logger.warn("Could not determine command type for handler: {}",
                        handler.getClass().getSimpleName());
                continue;
            }
            if (map.containsKey(commandClass)) {
                throw new IllegalStateException(
                        "Multiple handlers found for command: " + commandClass.getSimpleName());
            }
            map.put(commandClass, handler);
            logger.info("Registered command handler: {} for {}",
                    handler.getClass().getSimpleName(), commandClass.getSimpleName());

            List<Class<?>> scannedEvents = EventTypeScanner.scanEventTypes(handler);
            List<EventPayloadDTO> eventPayloads = EventTypeScanner.buildEventPayloads(scannedEvents, dtoRegistry);
            CommandPayloadDTO commandPayload = new CommandPayloadDTO(
                    commandClass.getSimpleName(),
                    EventTypeScanner.buildPayloadSchema(commandClass, dtoRegistry));
            List<InvolvedEntityDTO> involvedEntities = EntityTypeScanner.scanEntityTypes(handler);
            String context = resolveBoundedContext(commandClass);
            Actor actorAnnotation = commandClass.getAnnotation(Actor.class);
            List<String> actors = actorAnnotation != null
                    ? List.of(actorAnnotation.value())
                    : List.of();

            // Merge endpoint info if this command is invoked from an HTTP endpoint
            ControllerCommandScanner.EndpointInfo endpoint = endpointMap.get(commandClass.getSimpleName());
            String httpMethod = endpoint != null ? endpoint.httpMethod() : "";
            String path = endpoint != null ? endpoint.path() : "";
            String summary = endpoint != null ? endpoint.summary() : "";
            String description = endpoint != null ? endpoint.description() : "";
            List<String> roles = endpoint != null ? endpoint.roles() : List.of();

            commandEventFlowList.add(new CommandEventFlowDTO(
                    commandPayload,
                    eventPayloads,
                    context,
                    actors,
                    httpMethod,
                    path,
                    summary,
                    description,
                    roles,
                    involvedEntities));
            logger.info("Auto-detected command payload for {}: {}", commandClass.getSimpleName(), commandPayload);
            logger.info("Auto-detected events for {}: {}", commandClass.getSimpleName(), eventPayloads);
            logger.info("Auto-detected entities for {}: {}", commandClass.getSimpleName(), involvedEntities);
        }

        // Before the policy flows: a published event is added as its own flow
        // there, and that only sees events already recorded.
        scanPublishedEvents();
        buildPolicyFlows(policies);
        return map;
    }

    /**
     * Events published through {@code ExternalEventPublisher} start a chain
     * rather than coming out of a command, so {@link EventTypeScanner} never
     * sees them. Record them here. A policy that listens to one already carries
     * it as {@code fromEvent}; this is what lists the ones nothing listens to
     * yet, and what gives every published event its payload schema.
     */
    private void scanPublishedEvents() {
        for (String beanName : context.getBeanDefinitionNames()) {
            Class<?> type;
            try {
                type = context.getType(beanName);
            } catch (RuntimeException e) {
                continue;
            }
            if (type == null || !ExternalEventScanner.referencesPublisher(type)) {
                continue;
            }
            for (Class<?> eventType : ExternalEventScanner.scan(type)) {
                publishedEventTypes.putIfAbsent(eventType.getSimpleName(), eventType);
            }
        }
        if (!publishedEventTypes.isEmpty()) {
            logger.info("[{}] Auto-detected {} externally published event(s): {}",
                    getClass().getSimpleName(), publishedEventTypes.size(), publishedEventTypes.keySet());
        }
    }

    private void buildPolicyFlows(List<Policy> policies) {
        for (Policy policy : policies) {
            String policyName = policy.getClass().getSimpleName();
            List<PolicyFlowEntryDTO> flows = new ArrayList<>();

            Map<String, List<Class<?>>> scannedCommands = PolicyCommandScanner.scanNextCommands(policy);

            for (Method method : AopUtils.getTargetClass(policy).getDeclaredMethods()) {
                boolean isEventListener = method.isAnnotationPresent(
                        org.springframework.context.event.EventListener.class);
                if (!isEventListener)
                    continue;

                Invariant invariantAnnotation = method.getAnnotation(Invariant.class);

                Class<?>[] paramTypes = method.getParameterTypes();
                Class<?> firstParam = paramTypes.length > 0 ? paramTypes[0] : null;
                boolean listensToEvent = firstParam != null && firstParam != ToBeArrangedEvent.class;
                String fromEvent = listensToEvent ? firstParam.getSimpleName() : null;
                if (listensToEvent) {
                    listenedEventTypes.putIfAbsent(fromEvent, firstParam);
                }
                // The event's own context. Only matters for events no command emits
                // (external events): the visualizer uses it to draw their bounding box,
                // since they have no command to inherit one from.
                String fromEventContext = listensToEvent ? resolveBoundedContext(firstParam) : "";
                String invariant = invariantAnnotation == null
                        ? null
                        : joinInvariantLines(invariantAnnotation.value());

                List<String> commandNames = scannedCommands
                        .getOrDefault(method.getName(), List.of())
                        .stream()
                        .map(Class::getSimpleName)
                        .distinct()
                        .toList();
                String firstCommand = commandNames.isEmpty() ? null : commandNames.get(0);
                flows.add(new PolicyFlowEntryDTO(
                        fromEvent, firstCommand, invariant, fromEventContext, commandNames));
            }

            logger.info("Auto-detected policy flows for {}: {}", policyName, flows);
            policyDetails.put(policyName, new PolicyDetailDTO(flows));
        }
        addPublishedEventFlows();
    }

    /**
     * Makes sure every externally published event shows on the diagram.
     * <p>
     * The visualizer only draws an external event from a policy flow's
     * {@code fromEvent} plus {@code fromEventContext}. An event a policy already
     * listens to is named there, but only when that listener declared an
     * invariant — so a published event is written onto the first policy that
     * hears it. One that nothing listens to yet gets a single flow of its own,
     * under {@code ExternalEventPublisher}, since there is no policy to hang it
     * on. Either way the context is the event's own {@code @BoundedContext};
     * without one the diagram has no box to put it in.
     */
    private void addPublishedEventFlows() {
        if (publishedEventTypes.isEmpty()) {
            return;
        }
        List<PolicyFlowEntryDTO> unheard = new ArrayList<>();
        for (Class<?> eventType : publishedEventTypes.values()) {
            String name = eventType.getSimpleName();
            String context = resolveBoundedContext(eventType);
            if (context.isEmpty()) {
                logger.info("Externally published event {} has no @BoundedContext, so the diagram "
                        + "cannot place it", name);
            }
            String policy = policyListeningTo(name);
            if (policy == null) {
                unheard.add(new PolicyFlowEntryDTO(name, null, null, context));
                continue;
            }
            List<PolicyFlowEntryDTO> flows = new ArrayList<>(policyDetails.get(policy).flows());
            for (int i = 0; i < flows.size(); i++) {
                PolicyFlowEntryDTO flow = flows.get(i);
                if (name.equals(flow.fromEvent()) && flow.fromEventContext().isEmpty()) {
                    flows.set(i, new PolicyFlowEntryDTO(
                            flow.fromEvent(), flow.toCommand(), flow.invariant(), context, flow.toCommands()));
                }
            }
            policyDetails.put(policy, new PolicyDetailDTO(flows));
        }
        if (!unheard.isEmpty()) {
            policyDetails.put("ExternalEventPublisher", new PolicyDetailDTO(unheard));
        }
    }

    /** Name of the first policy with a flow that starts from {@code eventName}. */
    private String policyListeningTo(String eventName) {
        for (Map.Entry<String, PolicyDetailDTO> entry : policyDetails.entrySet()) {
            for (PolicyFlowEntryDTO flow : entry.getValue().flows()) {
                if (eventName.equals(flow.fromEvent())) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }

    /**
     * Payload schema of an event known only through a policy listener, reflected
     * the same way command-emitted events are. Empty when the type was not seen.
     */
    private Map<String, Object> eventPayloadSchema(String eventName) {
        Class<?> eventType = publishedEventTypes.get(eventName);
        if (eventType == null) {
            eventType = listenedEventTypes.get(eventName);
        }
        if (eventType == null) {
            return Map.of();
        }
        return EventTypeScanner.buildPayloadSchema(eventType, dtoRegistry);
    }

    /**
     * {@code @BoundedContext} on the type, falling back to its package.
     * Returns "" when neither is present, matching the command-flow convention
     * (callers that want a "default" bucket decide that themselves).
     */
    private static String resolveBoundedContext(Class<?> type) {
        BoundedContext onClass = type.getAnnotation(BoundedContext.class);
        if (onClass != null && !onClass.value().isBlank()) {
            return onClass.value().trim();
        }
        Package pkg = type.getPackage();
        if (pkg != null) {
            BoundedContext onPkg = pkg.getAnnotation(BoundedContext.class);
            if (onPkg != null && !onPkg.value().isBlank()) {
                return onPkg.value().trim();
            }
        }
        return "";
    }

    private Class<?> extractCommandClass(CommandHandler<?, ?> handler) {
        Class<?> targetClass = AopUtils.getTargetClass(handler);
        for (Type genericInterface : targetClass.getGenericInterfaces()) {
            if (genericInterface instanceof ParameterizedType pt
                    && pt.getRawType() == CommandHandler.class) {
                Type[] args = pt.getActualTypeArguments();
                if (args.length > 0 && args[0] instanceof Class<?> clazz) {
                    return clazz;
                }
            }
        }
        return null;
    }

    /**
     * One policy method is one flow. Every {@code @Invariant} value is kept,
     * separated by a newline, then de-indented as a single block.
     */
    static String joinInvariantLines(String[] values) {
        if (values == null || values.length == 0) {
            return null;
        }
        return stripCommonLeadingWhitespace(String.join("\n", values));
    }

    /**
     * Strip the common leading whitespace from every non-blank line,
     * preserving relative indentation (code blocks, nested lists, etc.).
     * <p>
     * m = min { leading-whitespace-count(line) | line is non-blank }
     * <br>
     * Then subtract m spaces from the start of each non-blank line.
     */
    static String stripCommonLeadingWhitespace(String s) {
        if (s == null || s.isEmpty())
            return s;

        String[] lines = s.split("\n", -1);

        // --- find min indent across non-blank lines ---
        int minIndent = Integer.MAX_VALUE;
        for (String line : lines) {
            if (!line.isBlank()) {
                int indent = 0;
                while (indent < line.length() && line.charAt(indent) == ' ') {
                    indent++;
                }
                if (indent < minIndent)
                    minIndent = indent;
            }
        }

        if (minIndent == Integer.MAX_VALUE || minIndent == 0)
            return s;

        // --- strip exactly minIndent spaces from each non-blank line ---
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0)
                sb.append('\n');
            String line = lines[i];
            if (!line.isBlank()) {
                int skip = Math.min(minIndent, line.length());
                sb.append(line, skip, line.length());
            }
            // blank lines stay empty
        }
        return sb.toString();
    }
}
