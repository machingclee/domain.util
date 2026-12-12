package com.machingclee.domain.util.common.bytecodescanner;

import com.machingclee.domain.util.common.dto.EventPayloadDTO;
import com.machingclee.domain.util.common.interfaces.EventQueue;
import org.objectweb.asm.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Uses ASM bytecode scanning to automatically detect which event types a
 * CommandHandler adds to the EventQueue.
 * <p>
 * Scans every concrete method on the handler class (not only {@code handle()}),
 * so events emitted from private helpers such as {@code saveNotificationAndEmit}
 * are still discovered. Bridge and synthetic methods on the handler itself are
 * skipped.
 * <p>
 * Calls out of the handler into other application classes are followed (up to
 * {@value #MAX_CALLEE_DEPTH} levels). Only the method that was actually invoked
 * is scanned, so an event created inside that collaborator and passed to
 * {@code eventQueue.add} or {@code addTransactional} is attributed to the
 * command. A synthetic callee reached from an {@code invokedynamic} (a lambda)
 * is scanned. JDK and framework packages are not followed.
 * <p>
 * Events passed as a list — {@code listOf(new SomeEvent(...))}, a {@code map}
 * that builds events, then {@code eventQueue.addAll(events)} — are recovered
 * by remembering which types were added to that list. Stack-map frames are
 * expanded so a loop that fills the list does not wipe those element types.
 * <p>
 * This removes the need to manually override declareEvents().
 */
public class EventTypeScanner {

    private static final Logger logger = LoggerFactory.getLogger(EventTypeScanner.class);

    private static final String EVENT_QUEUE_INTERNAL = org.objectweb.asm.Type.getInternalName(EventQueue.class);
    private static final String ADD_METHOD_NAME = "add";
    private static final String ADD_ALL_METHOD_NAME = "addAll";
    private static final String ADD_TRANSACTIONAL_METHOD_NAME = "addTransactional";
    private static final String ADD_ALL_TRANSACTIONAL_METHOD_NAME = "addAllTransactional";

    /**
     * How deep to follow method calls from the handler into application code.
     * Depth 0 is the handler itself.
     */
    private static final int MAX_CALLEE_DEPTH = 5;

    /**
     * Scan the given handler and return the event classes instantiated and
     * passed to {@code eventQueue.add*} — including private helpers and
     * collaborator methods the handler actually calls.
     */
    public static List<Class<?>> scanEventTypes(Object handler) {
        Class<?> targetClass = AopUtils.getTargetClass(handler);
        ClassLoader classLoader = targetClass.getClassLoader();
        if (classLoader == null) {
            classLoader = ClassLoader.getSystemClassLoader();
        }

        Set<String> eventTypeInternalNames = new LinkedHashSet<>();
        Set<String> scannedMethodKeys = new LinkedHashSet<>();
        Deque<CalleeRef> pendingCallees = new ArrayDeque<>();

        String handlerInternalName = targetClass.getName().replace('.', '/');
        if (!scanClassMethods(
                handlerInternalName,
                classLoader,
                null,
                eventTypeInternalNames,
                pendingCallees,
                scannedMethodKeys)) {
            return List.of();
        }

        int depth = 0;
        while (!pendingCallees.isEmpty() && depth < MAX_CALLEE_DEPTH) {
            int levelSize = pendingCallees.size();
            for (int i = 0; i < levelSize; i++) {
                CalleeRef callee = pendingCallees.poll();
                if (callee == null) continue;
                if (EntityTypeScanner.shouldSkipOwner(callee.ownerInternalName())) continue;
                if (!scannedMethodKeys.add(callee.key())) continue;
                scanClassMethods(
                        callee.ownerInternalName(),
                        classLoader,
                        callee,
                        eventTypeInternalNames,
                        pendingCallees,
                        scannedMethodKeys);
            }
            depth++;
        }

        List<Class<?>> result = new ArrayList<>();
        for (String internalName : eventTypeInternalNames) {
            String className = internalName.replace('/', '.');
            try {
                result.add(Class.forName(className, false, classLoader));
            } catch (ClassNotFoundException e) {
                logger.warn("Cannot load event class: {}", className);
            }
        }
        return result;
    }

    /**
     * Scan methods of a class.
     *
     * @param specific if non-null, only that method is scanned (including a
     *                 synthetic lambda body). If null, every real method on the
     *                 handler is scanned and constructors are skipped.
     * @return {@code false} when the class resource itself cannot be read and
     *         this was the handler scan. Missing collaborator classes return
     *         {@code true} so the rest of the call graph is still scanned.
     */
    private static boolean scanClassMethods(
            String ownerInternalName,
            ClassLoader classLoader,
            CalleeRef specific,
            Set<String> eventTypeInternalNames,
            Deque<CalleeRef> pendingCallees,
            Set<String> scannedMethodKeys) {

        String classResourcePath = ownerInternalName + ".class";
        try (InputStream is = classLoader.getResourceAsStream(classResourcePath)) {
            if (is == null) {
                if (specific == null) {
                    logger.warn("Cannot find class resource for {}", ownerInternalName);
                    return false;
                }
                logger.debug("Cannot find class resource for {}", ownerInternalName);
                return true;
            }

            ClassReader classReader = new ClassReader(is);
            classReader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if ("<clinit>".equals(name)) {
                        return null;
                    }
                    if (specific != null) {
                        if (!specific.methodName().equals(name)
                                || !specific.descriptor().equals(descriptor)) {
                            return null;
                        }
                    } else {
                        // Skip bridges (e.g. handle(EventQueue, Object)) and compiler-generated methods.
                        // Keep all real methods so private helpers that call eventQueue.add are visible.
                        if ((access & Opcodes.ACC_BRIDGE) != 0 || (access & Opcodes.ACC_SYNTHETIC) != 0) {
                            return null;
                        }
                        if ("<init>".equals(name)) {
                            return null;
                        }
                        scannedMethodKeys.add(ownerInternalName + "." + name + descriptor);
                    }
                    return new EventCollectingMethodVisitor(eventTypeInternalNames, pendingCallees);
                }
            }, ClassReader.EXPAND_FRAMES);
            return true;
        } catch (Exception e) {
            if (specific == null) {
                logger.warn("Failed to scan event types for {}: {}", ownerInternalName, e.getMessage());
                return false;
            }
            logger.debug("Failed to scan methods of {}: {}", ownerInternalName, e.getMessage());
            return true;
        }
    }

    /**
     * A method the handler (or a followed collaborator) actually invokes.
     */
    private record CalleeRef(String ownerInternalName, String methodName, String descriptor) {
        String key() {
            return ownerInternalName + "." + methodName + descriptor;
        }
    }

    /**
     * Build {@link EventPayloadDTO} instances from scanned event classes,
     * reflecting on each event's declared fields to produce a payload schema.
     */
    public static List<EventPayloadDTO> buildEventPayloads(List<Class<?>> eventClasses) {
        return buildEventPayloads(eventClasses, null);
    }

    /**
     * Same as {@link #buildEventPayloads(List)} but also registers nested DTO
     * field schemas into {@code dtoRegistry} (keyed by readable type name such as
     * {@code BookingScheduledCar.DTO}) so the visualizer can expand nested types.
     */
    public static List<EventPayloadDTO> buildEventPayloads(
            List<Class<?>> eventClasses,
            Map<String, Map<String, Object>> dtoRegistry) {
        return eventClasses.stream()
                .map(cls -> new EventPayloadDTO(
                        cls.getSimpleName(),
                        buildPayloadSchema(cls, dtoRegistry)))
                .toList();
    }

    /**
     * Reflect on a class's declared fields and return a schema map
     * where keys are field names and values are TypeScript-style type descriptors.
     * Used for both domain events and commands.
     */
    public static Map<String, Object> buildPayloadSchema(Class<?> clazz) {
        return buildPayloadSchema(clazz, null);
    }

    /**
     * Reflect on a class's declared fields and return a schema map.
     * When {@code dtoRegistry} is non-null, every custom nested type is also
     * registered under its readable name with its own field schema so the
     * frontend can expand {@code xxx.DTO} beyond a bare type name.
     */
    public static Map<String, Object> buildPayloadSchema(
            Class<?> clazz,
            Map<String, Map<String, Object>> dtoRegistry) {
        Map<String, Object> schema = new LinkedHashMap<>();
        for (Field field : clazz.getDeclaredFields()) {
            if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            schema.put(field.getName(), describeType(field.getGenericType(), dtoRegistry));
        }
        return schema;
    }

    // ─────────────────────────────────────────────────────────────────
    // Java → TypeScript type mapping
    // ─────────────────────────────────────────────────────────────────

    private static final Set<String> TS_STRING_TYPES = Set.of(
            "java.lang.String", "java.lang.CharSequence",
            "java.util.UUID",
            "java.time.LocalDateTime", "java.time.LocalDate", "java.time.LocalTime",
            "java.time.Instant", "java.util.Date", "java.sql.Date", "java.sql.Timestamp",
            "java.time.ZonedDateTime", "java.time.OffsetDateTime", "java.time.OffsetTime",
            "java.math.BigInteger"
    );

    private static final Set<String> TS_NUMBER_TYPES = Set.of(
            "int", "long", "double", "float", "short", "byte",
            "java.lang.Integer", "java.lang.Long", "java.lang.Double",
            "java.lang.Float", "java.lang.Short", "java.lang.Byte",
            "java.math.BigDecimal", "java.lang.Number"
    );

    private static final Set<String> TS_BOOLEAN_TYPES = Set.of(
            "boolean", "java.lang.Boolean"
    );

    private static final Set<String> TS_ARRAY_TYPES = Set.of(
            "java.util.List", "java.util.Collection", "java.util.Set",
            "java.util.ArrayList", "java.util.LinkedList", "java.util.HashSet",
            "java.util.LinkedHashSet", "java.util.TreeSet",
            "java.util.SortedSet", "java.util.NavigableSet",
            "java.util.Deque", "java.util.Queue",
            "java.util.Vector", "java.util.Stack"
    );

    private static final Set<String> TS_PRIMITIVE_NAMES = Set.of(
            "string", "number", "boolean", "void", "any"
    );

    /**
     * Produce a TypeScript type descriptor for a Java {@link Type}.
     * <ul>
     *   <li>Built-in Java types → TS primitives ({@code string}, {@code number}, {@code boolean})</li>
     *   <li>{@code List<X>} / {@code Set<X>} → {@code X[]}</li>
     *   <li>{@code Map<K, V>} → {@code Record<K, V>}</li>
     *   <li>{@code Optional<X>} → {@code X | null}</li>
     *   <li>Custom classes keep their simple name</li>
     * </ul>
     * Nested structures (e.g. {@code List<Map<String, SomeDTO>>}) are
     * translated recursively. When a registry is provided, custom types are
     * registered with their field schemas for nested expansion in the UI.
     */
    private static Object describeType(Type type, Map<String, Map<String, Object>> dtoRegistry) {
        if (type instanceof Class<?> cls) {
            return tsTypeForClass(cls, dtoRegistry);
        }
        if (type instanceof ParameterizedType pt) {
            Class<?> raw = (Class<?>) pt.getRawType();
            Type[] args = pt.getActualTypeArguments();

            // List<X>, Set<X>, Collection<X> → X[]
            if (TS_ARRAY_TYPES.contains(raw.getName()) && args.length == 1) {
                return describeType(args[0], dtoRegistry) + "[]";
            }

            // Map<K, V> → Record<K, V>
            if (Map.class.isAssignableFrom(raw) && args.length == 2) {
                return "Record<" + describeType(args[0], dtoRegistry)
                        + ", " + describeType(args[1], dtoRegistry) + ">";
            }

            // Optional<X> → X | null
            if (raw == java.util.Optional.class && args.length == 1) {
                return describeType(args[0], dtoRegistry) + " | null";
            }

            // Fallback: RawName<A, B> with translated args
            String rawName = getReadableClassName(raw);
            registerCustomType(raw, dtoRegistry);
            List<String> argDescs = new ArrayList<>();
            for (Type arg : args) {
                argDescs.add(String.valueOf(describeType(arg, dtoRegistry)));
            }
            return rawName + "<" + String.join(", ", argDescs) + ">";
        }
        return type.getTypeName();
    }

    /**
     * Map a Java {@link Class} to its TypeScript type name, optionally
     * registering custom types into the DTO registry.
     */
    private static String tsTypeForClass(Class<?> cls, Map<String, Map<String, Object>> dtoRegistry) {
        String name = cls.isPrimitive() ? cls.getName() : cls.getName();

        if (TS_STRING_TYPES.contains(name)) return "string";
        if (TS_NUMBER_TYPES.contains(name)) return "number";
        if (TS_BOOLEAN_TYPES.contains(name)) return "boolean";
        if ("void".equals(name) || "java.lang.Void".equals(name)) return "void";
        if ("java.lang.Object".equals(name)) return "any";

        // byte[] → string (base64 in JSON)
        if (cls == byte[].class || cls == Byte[].class) return "string";

        // Enum → string
        if (cls.isEnum()) return "string";

        // Arrays of objects: ElementType[]
        if (cls.isArray()) {
            Class<?> component = cls.getComponentType();
            return tsTypeForClass(component, dtoRegistry) + "[]";
        }

        registerCustomType(cls, dtoRegistry);
        return getReadableClassName(cls);
    }

    /**
     * Register a custom type's field schema under its readable name.
     * Cycle-safe: inserts a placeholder before reflecting nested fields.
     */
    private static void registerCustomType(
            Class<?> cls,
            Map<String, Map<String, Object>> dtoRegistry) {
        if (dtoRegistry == null || cls == null) return;
        if (cls.isPrimitive() || cls.isArray() || cls.isEnum()) return;
        if (cls.getPackageName() != null && (
                cls.getPackageName().startsWith("java.")
                        || cls.getPackageName().startsWith("javax.")
                        || cls.getPackageName().startsWith("jakarta.")
                        || cls.getPackageName().startsWith("kotlin.")
                        || cls.getPackageName().startsWith("scala.")
        )) {
            return;
        }

        String typeName = getReadableClassName(cls);
        if (TS_PRIMITIVE_NAMES.contains(typeName)) return;
        if (dtoRegistry.containsKey(typeName)) return;

        // Placeholder first to break cycles (A.DTO → B.DTO → A.DTO)
        Map<String, Object> nested = new LinkedHashMap<>();
        dtoRegistry.put(typeName, nested);

        for (Field field : cls.getDeclaredFields()) {
            if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            nested.put(field.getName(), describeType(field.getGenericType(), dtoRegistry));
        }
    }

    /**
     * Public wrapper around {@link #describeType(Type, Map)} that returns the
     * TypeScript-style type name as a string while also registering nested
     * custom types into the DTO registry.  Useful for callers that need a
     * single type descriptor rather than a full field schema.
     *
     * @param type         the Java type to describe
     * @param dtoRegistry  optional registry for nested DTO field schemas
     * @return TypeScript-style type name (e.g. {@code "string"}, {@code "number"},
     *         {@code "BookingScheduleLink.CreateCompleteForRegisteredParam"})
     */
    public static String describeTypeName(Type type,
                                          Map<String, Map<String, Object>> dtoRegistry) {
        return String.valueOf(describeType(type, dtoRegistry));
    }

    /**
     * Return a readable class name: for inner classes, prefix with the
     * enclosing class simple name (e.g. {@code SellingCarSalesOffer.DTO}).
     */
    public static String getReadableClassName(Class<?> cls) {
        if (cls.getEnclosingClass() != null) {
            return getReadableClassName(cls.getEnclosingClass()) + "." + cls.getSimpleName();
        }
        return cls.getSimpleName();
    }

    /**
     * A value on the operand stack or in a local.
     * <p>
     * {@code elements} is non-null for lists and other collections. Every copy
     * made by {@code dup}, {@code checkcast}, or {@code aload} shares that set,
     * so {@code collection.add(new SomeEvent())} is still visible when the same
     * list is later passed to {@code eventQueue.addAll}.
     */
    private static final class Value {
        private static final Value INT = new Value("I", null);
        private static final Value UNKNOWN = new Value(null, null);

        private final String type;
        private final Set<String> elements;

        private Value(String type, Set<String> elements) {
            this.type = type;
            this.elements = elements;
        }

        static Value object(String internalName) {
            Set<String> elements = isCollectionName(internalName) ? new LinkedHashSet<>() : null;
            return new Value(internalName, elements);
        }

        static Value collection(String internalName, Set<String> elements) {
            return new Value(
                    internalName == null ? "java/util/List" : internalName,
                    new LinkedHashSet<>(elements));
        }

        Value withType(String internalName) {
            Set<String> shared = elements;
            if (shared == null && isCollectionName(internalName)) {
                shared = new LinkedHashSet<>();
            }
            return new Value(internalName, shared);
        }
    }

    /**
     * Simulates the operand stack and locals far enough to see which object is
     * passed to {@code eventQueue.add*} and, for {@code addAll}, which event
     * types were put into that list.
     * <p>
     * Stack-map frames are expanded by the class reader. At each frame, locals
     * whose type did not change keep their element set, so a loop that adds
     * events does not forget them at the join point.
     */
    private static class EventCollectingMethodVisitor extends MethodVisitor {

        private final Set<String> collectedTypes;
        private final Deque<CalleeRef> pendingCallees;
        /** Top of stack is the last element. */
        private final Deque<Value> stack = new ArrayDeque<>();
        private final Map<Integer, Value> locals = new HashMap<>();
        /** NEW instruction label → type, so a frame can name an uninitialized event. */
        private final Map<Label, String> uninitializedTypes = new HashMap<>();
        private Label currentLabel;

        EventCollectingMethodVisitor(Set<String> collectedTypes, Deque<CalleeRef> pendingCallees) {
            super(Opcodes.ASM9);
            this.collectedTypes = collectedTypes;
            this.pendingCallees = pendingCallees;
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stackItems) {
            Map<Integer, Value> next = new HashMap<>();
            for (int i = 0; i < numLocal; i++) {
                if (local[i] == Opcodes.TOP || local[i] == Opcodes.UNINITIALIZED_THIS) {
                    continue;
                }
                Value incoming = valueFromFrame(local[i]);
                Value previous = locals.get(i);
                if (previous != null && sameTrackedValue(previous, incoming)) {
                    next.put(i, previous.elements == null
                            ? previous
                            : new Value(incoming.type == null ? previous.type : incoming.type, previous.elements));
                } else {
                    next.put(i, incoming);
                }
            }
            locals.clear();
            locals.putAll(next);
            stack.clear();
            for (int i = 0; i < numStack; i++) {
                if (stackItems[i] == Opcodes.TOP) continue;
                stack.addLast(valueFromFrame(stackItems[i]));
            }
        }

        @Override
        public void visitInsn(int opcode) {
            switch (opcode) {
                case Opcodes.NOP, Opcodes.RETURN, Opcodes.IRETURN, Opcodes.FRETURN,
                        Opcodes.DRETURN, Opcodes.LRETURN -> {
                }
                case Opcodes.ACONST_NULL -> push(Value.UNKNOWN);
                case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                        Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
                        Opcodes.LCONST_0, Opcodes.LCONST_1,
                        Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2,
                        Opcodes.DCONST_0, Opcodes.DCONST_1 -> push(Value.INT);
                case Opcodes.POP, Opcodes.POP2 -> pop();
                case Opcodes.DUP -> push(peek());
                case Opcodes.SWAP -> {
                    Value top = pop();
                    Value next = pop();
                    push(top);
                    push(next);
                }
                case Opcodes.ATHROW, Opcodes.ARETURN -> {
                    pop();
                    stack.clear();
                }
                default -> {
                }
            }
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                push(Value.INT);
            } else if (opcode == Opcodes.NEWARRAY) {
                pop();
                push(Value.UNKNOWN);
            }
        }

        @Override
        public void visitVarInsn(int opcode, int slot) {
            switch (opcode) {
                case Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD -> push(Value.INT);
                case Opcodes.ALOAD -> push(locals.getOrDefault(slot, Value.UNKNOWN));
                case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE -> pop();
                case Opcodes.ASTORE -> locals.put(slot, pop());
                default -> {
                }
            }
        }

        @Override
        public void visitLabel(Label label) {
            currentLabel = label;
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            switch (opcode) {
                case Opcodes.NEW -> {
                    if (currentLabel != null) {
                        uninitializedTypes.put(currentLabel, type);
                    }
                    push(Value.object(type));
                }
                case Opcodes.CHECKCAST -> push(pop().withType(type));
                case Opcodes.INSTANCEOF -> {
                    pop();
                    push(Value.INT);
                }
                case Opcodes.ANEWARRAY -> {
                    pop();
                    push(Value.object(type));
                }
                default -> {
                }
            }
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            org.objectweb.asm.Type fieldType = org.objectweb.asm.Type.getType(descriptor);
            switch (opcode) {
                case Opcodes.GETSTATIC -> push(valueFromType(fieldType));
                case Opcodes.GETFIELD -> {
                    pop();
                    push(valueFromType(fieldType));
                }
                case Opcodes.PUTSTATIC -> pop();
                case Opcodes.PUTFIELD -> {
                    pop();
                    pop();
                }
                default -> {
                }
            }
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            switch (opcode) {
                case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
                        Opcodes.IFNULL, Opcodes.IFNONNULL -> pop();
                case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                        Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> {
                    pop();
                    pop();
                }
                default -> {
                }
            }
        }

        @Override
        public void visitLdcInsn(Object value) {
            if (value instanceof String) {
                push(Value.object("java/lang/String"));
            } else if (value instanceof org.objectweb.asm.Type type
                    && type.getSort() == org.objectweb.asm.Type.OBJECT) {
                push(Value.object("java/lang/Class"));
            } else {
                push(Value.INT);
            }
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name,
                                    String descriptor, boolean isInterface) {
            org.objectweb.asm.Type[] argumentTypes = org.objectweb.asm.Type.getArgumentTypes(descriptor);
            List<Value> arguments = new ArrayList<>();
            for (int i = 0; i < argumentTypes.length; i++) {
                arguments.add(pop());
            }
            java.util.Collections.reverse(arguments);
            boolean isStatic = opcode == Opcodes.INVOKESTATIC;
            Value receiver = isStatic ? null : pop();

            boolean isEventQueueCall = isInterface
                    && (EVENT_QUEUE_INTERNAL.equals(owner) || owner.endsWith("EventQueue"));
            if (isEventQueueCall) {
                boolean isSingleAdd = ADD_METHOD_NAME.equals(name)
                        || ADD_TRANSACTIONAL_METHOD_NAME.equals(name);
                boolean isBulkAdd = ADD_ALL_METHOD_NAME.equals(name)
                        || ADD_ALL_TRANSACTIONAL_METHOD_NAME.equals(name);
                if (isSingleAdd && !arguments.isEmpty()) {
                    recordValue(arguments.get(0));
                } else if (isBulkAdd && !arguments.isEmpty()) {
                    recordElements(arguments.get(0));
                }
            } else if ("<init>".equals(name)) {
                // Arguments and the uninitialized instance are consumed.
                // A dup'd reference to that instance stays on the stack.
            } else if (isListFactory(owner, name)) {
                push(Value.collection(objectReturnType(descriptor), elementsOf(arguments)));
            } else if (isPlus(owner, name)) {
                List<Value> parts = new ArrayList<>();
                if (receiver != null) parts.add(receiver);
                parts.addAll(arguments);
                push(Value.collection(objectReturnType(descriptor), elementsOf(parts)));
            } else if (isCollectionAdd(owner, name)) {
                Value target = receiver != null ? receiver : (arguments.isEmpty() ? null : arguments.get(0));
                if (target != null && target.elements != null) {
                    List<Value> parts = receiver == null ? arguments.subList(1, arguments.size()) : arguments;
                    if (ADD_METHOD_NAME.equals(name)) {
                        for (Value part : parts) {
                            target.elements.addAll(singleElement(part));
                        }
                    } else {
                        target.elements.addAll(elementsOf(parts));
                    }
                }
                pushReturn(descriptor);
            } else {
                pushReturn(descriptor);
                enqueueCallee(owner, name, descriptor);
            }
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor,
                                           Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            // Drop the dynamic call's arguments so the stack stays aligned.
            org.objectweb.asm.Type[] argumentTypes = org.objectweb.asm.Type.getArgumentTypes(descriptor);
            for (int i = 0; i < argumentTypes.length; i++) {
                pop();
            }
            pushReturn(descriptor);
            if (bootstrapMethodArguments == null) return;
            for (Object arg : bootstrapMethodArguments) {
                if (arg instanceof Handle handle) {
                    enqueueCallee(handle.getOwner(), handle.getName(), handle.getDesc());
                }
            }
        }

        private void recordValue(Value value) {
            if (value == null || value.elements != null) return;
            recordType(value.type);
        }

        private void recordElements(Value value) {
            if (value == null) return;
            if (value.elements != null) {
                for (String element : value.elements) {
                    recordType(element);
                }
                return;
            }
            recordType(value.type);
        }

        private void recordType(String internalName) {
            if (internalName == null || internalName.indexOf('/') < 0) return;
            if (isCollectionName(internalName)) return;
            if (EntityTypeScanner.shouldSkipOwner(internalName)) return;
            collectedTypes.add(internalName);
        }

        private void pushReturn(String descriptor) {
            String objectType = objectReturnType(descriptor);
            if (objectType != null) {
                push(Value.object(objectType));
            } else if (!descriptor.endsWith(")V")) {
                push(Value.INT);
            }
        }

        private void enqueueCallee(String owner, String name, String descriptor) {
            if (owner == null || name == null || descriptor == null) return;
            if ("<clinit>".equals(name) || "<init>".equals(name)) return;
            if (EntityTypeScanner.shouldSkipOwner(owner)) return;
            pendingCallees.add(new CalleeRef(owner, name, descriptor));
        }

        private void push(Value value) {
            stack.addLast(value == null ? Value.UNKNOWN : value);
        }

        private Value pop() {
            return stack.isEmpty() ? Value.UNKNOWN : stack.removeLast();
        }

        private Value peek() {
            return stack.isEmpty() ? Value.UNKNOWN : stack.peekLast();
        }

        private Value valueFromFrame(Object item) {
            if (item instanceof String internalName) {
                return Value.object(internalName);
            }
            // An uninitialized object (still before <init>) is a Label pointing at NEW.
            if (item instanceof Label label) {
                String type = uninitializedTypes.get(label);
                return type == null ? Value.UNKNOWN : Value.object(type);
            }
            return Value.INT;
        }
    }

    private static boolean isCollectionName(String internalName) {
        if (internalName == null) return false;
        return internalName.equals("java/lang/Iterable")
                || internalName.equals("java/util/Collection")
                || internalName.equals("java/util/List")
                || internalName.equals("java/util/ArrayList")
                || internalName.equals("java/util/LinkedList")
                || internalName.equals("java/util/Set")
                || internalName.equals("java/util/HashSet")
                || internalName.equals("java/util/LinkedHashSet")
                || internalName.startsWith("kotlin/collections/");
    }

    private static boolean isListFactory(String owner, String name) {
        if ("listOf".equals(name) || "listOfNotNull".equals(name)) {
            return owner.startsWith("kotlin/collections/");
        }
        if ("of".equals(name)) {
            return "java/util/List".equals(owner);
        }
        return "asList".equals(name) && "java/util/Arrays".equals(owner);
    }

    private static boolean isPlus(String owner, String name) {
        return "plus".equals(name) && owner.startsWith("kotlin/collections/");
    }

    private static boolean isCollectionAdd(String owner, String name) {
        if (!ADD_METHOD_NAME.equals(name) && !ADD_ALL_METHOD_NAME.equals(name)) return false;
        return isCollectionName(owner);
    }

    /** Event types carried by a value: the list's elements, or the value itself. */
    private static Set<String> elementsOf(List<Value> values) {
        Set<String> elements = new LinkedHashSet<>();
        for (Value value : values) {
            if (value == null) continue;
            if (value.elements != null) {
                elements.addAll(value.elements);
            } else {
                elements.addAll(singleElement(value));
            }
        }
        return elements;
    }

    /** A single object placed into a list. Collections are not flattened here. */
    private static Set<String> singleElement(Value value) {
        if (value == null || value.type == null || value.elements != null) return Set.of();
        if (isCollectionName(value.type) || EntityTypeScanner.shouldSkipOwner(value.type)) return Set.of();
        return Set.of(value.type);
    }

    private static boolean sameTrackedValue(Value previous, Value incoming) {
        if (previous.type == null || incoming.type == null) return false;
        if (previous.type.equals(incoming.type)) return true;
        return previous.elements != null && incoming.elements != null;
    }

    private static Value valueFromType(org.objectweb.asm.Type type) {
        if (type.getSort() == org.objectweb.asm.Type.OBJECT) {
            return Value.object(type.getInternalName());
        }
        if (type.getSort() == org.objectweb.asm.Type.ARRAY) {
            return Value.object(type.getElementType().getSort() == org.objectweb.asm.Type.OBJECT
                    ? type.getElementType().getInternalName()
                    : type.getDescriptor());
        }
        return Value.INT;
    }

    private static String objectReturnType(String descriptor) {
        int returnStart = descriptor.lastIndexOf(')') + 1;
        if (returnStart <= 0 || returnStart >= descriptor.length()) return null;
        String returnDesc = descriptor.substring(returnStart);
        if (returnDesc.startsWith("L") && returnDesc.endsWith(";")) {
            return returnDesc.substring(1, returnDesc.length() - 1);
        }
        return null;
    }
}
