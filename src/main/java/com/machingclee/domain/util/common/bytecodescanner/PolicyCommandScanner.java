package com.machingclee.domain.util.common.bytecodescanner;

import com.machingclee.domain.util.common.interfaces.Command;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.event.EventListener;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.*;

/**
 * Uses ASM bytecode scanning to automatically detect which Command types
 * a Policy's {@code @EventListener} method (or a Controller endpoint method)
 * dispatches via {@code commandBus.send(...)}.
 * <p>
 * Tracks the JVM operand stack and local variables so:
 * <ul>
 *   <li>Constructor arguments that call getters returning {@code Command}
 *       (e.g. {@code new PushHistoryStepCommand(event.getUndo(), event.getRedo())})
 *       never overwrite the constructed command type.</li>
 *   <li>Commands built via builder/factory methods, stored in local variables,
 *       or passed alongside extra arguments ({@code send(cmd, requestId)} or
 *       {@code send(handler, cmd)}) are resolved accurately.</li>
 *   <li>Wrapped helper functions — same-class private helpers, collaborator
 *       methods, factory methods returning {@code Command<?>}, wrapper methods
 *       accepting {@code Command<?>} and forwarding to {@code commandBus.send(cmd)},
 *       and lambdas ({@code invokedynamic}) — are followed up to
 *       {@value #MAX_CALLEE_DEPTH} levels deep.</li>
 * </ul>
 */
public class PolicyCommandScanner {

    private static final Logger logger = LoggerFactory.getLogger(PolicyCommandScanner.class);

    private static final String COMMAND_INTERNAL = Type.getInternalName(Command.class);
    private static final String OBJECT_INTERNAL = "java/lang/Object";

    /**
     * How deep to follow helper/collaborator/lambda calls from an entry method.
     * Depth 0 is the entry method itself.
     */
    private static final int MAX_CALLEE_DEPTH = 5;

    /**
     * Scans all {@code @EventListener} methods in the given policy and returns a
     * map of method name → list of concrete command classes passed to
     * {@code CommandBus.send(...)}, directly or through wrapped helper functions.
     */
    public static Map<String, List<Class<?>>> scanNextCommands(Object policy) {
        Class<?> targetClass = AopUtils.getTargetClass(policy);

        Set<String> listenerMethodNames = new LinkedHashSet<>();
        for (Method method : targetClass.getDeclaredMethods()) {
            if (method.isAnnotationPresent(EventListener.class)) {
                listenerMethodNames.add(method.getName());
            }
        }

        if (listenerMethodNames.isEmpty()) {
            return Map.of();
        }

        Map<String, Set<String>> methodToCommandTypes = scanSendCalls(targetClass, listenerMethodNames);
        ClassLoader classLoader = resolveClassLoader(targetClass);

        Map<String, List<Class<?>>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : methodToCommandTypes.entrySet()) {
            List<Class<?>> classes = new ArrayList<>();
            for (String internalName : entry.getValue()) {
                String className = internalName.replace('/', '.');
                try {
                    classes.add(Class.forName(className, false, classLoader));
                } catch (ClassNotFoundException e) {
                    logger.warn("Cannot load command class: {}", className);
                }
            }
            result.put(entry.getKey(), classes);
        }
        return result;
    }

    /**
     * Scans the given entry methods on {@code targetClass} (and any helper,
     * collaborator, or lambda callees reachable from each entry method up to
     * {@value #MAX_CALLEE_DEPTH} levels) for {@code CommandBus.send(...)} calls.
     * <p>
     * Shared with {@link ControllerCommandScanner}.
     *
     * @return map of entry method name → set of concrete command internal class names
     */
    static Map<String, Set<String>> scanSendCalls(Class<?> targetClass, Set<String> entryMethodNames) {
        if (entryMethodNames == null || entryMethodNames.isEmpty()) {
            return Map.of();
        }

        ClassLoader classLoader = resolveClassLoader(targetClass);
        String targetInternalName = targetClass.getName().replace('.', '/');

        Map<String, Set<String>> methodToCommands = new LinkedHashMap<>();
        Map<String, Deque<CalleeRef>> methodToPending = new LinkedHashMap<>();
        Map<String, Set<String>> methodToVisited = new LinkedHashMap<>();
        Map<String, byte[]> classBytesCache = new HashMap<>();

        byte[] targetBytes = readClassBytes(targetInternalName, classLoader, classBytesCache);
        if (targetBytes == null) {
            logger.warn("Cannot find class resource for {}", targetClass.getName());
            return Map.of();
        }

        try {
            ClassReader classReader = new ClassReader(targetBytes);
            classReader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!entryMethodNames.contains(name)) {
                        return null;
                    }
                    if ((access & Opcodes.ACC_BRIDGE) != 0 || (access & Opcodes.ACC_SYNTHETIC) != 0) {
                        return null;
                    }
                    Set<String> collected = methodToCommands.computeIfAbsent(name, k -> new LinkedHashSet<>());
                    Deque<CalleeRef> pending = methodToPending.computeIfAbsent(name, k -> new ArrayDeque<>());
                    Set<String> visited = methodToVisited.computeIfAbsent(name, k -> new LinkedHashSet<>());
                    visited.add(CalleeRef.keyOf(targetInternalName, name, descriptor, List.of()));
                    return new CommandSendMethodVisitor(
                            access,
                            descriptor,
                            List.of(),
                            collected,
                            null,
                            pending,
                            classLoader,
                            classBytesCache,
                            0);
                }
            }, ClassReader.EXPAND_FRAMES);
        } catch (Exception e) {
            logger.warn("Failed to scan command sends for {}: {}", targetClass.getSimpleName(), e.getMessage());
            return Map.of();
        }

        // BFS follow helper/collaborator/lambda callees per entry method so commands
        // dispatched from wrapped functions are attributed to the right listener/endpoint.
        for (Map.Entry<String, Deque<CalleeRef>> entry : methodToPending.entrySet()) {
            String entryName = entry.getKey();
            Deque<CalleeRef> pending = entry.getValue();
            Set<String> collected = methodToCommands.get(entryName);
            Set<String> visited = methodToVisited.get(entryName);

            int depth = 1;
            while (!pending.isEmpty() && depth <= MAX_CALLEE_DEPTH) {
                int levelSize = pending.size();
                for (int i = 0; i < levelSize; i++) {
                    CalleeRef callee = pending.poll();
                    if (callee == null) continue;
                    if (EntityTypeScanner.shouldSkipOwner(callee.ownerInternalName())) continue;
                    if (!visited.add(callee.key())) continue;
                    scanSpecificMethod(
                            callee,
                            collected,
                            null,
                            pending,
                            classLoader,
                            classBytesCache,
                            depth);
                }
                depth++;
            }
        }

        return methodToCommands;
    }

    private static void scanSpecificMethod(
            CalleeRef callee,
            Set<String> collectedCommands,
            Set<String> collectedReturns,
            Deque<CalleeRef> pendingCallees,
            ClassLoader classLoader,
            Map<String, byte[]> classBytesCache,
            int depth) {
        byte[] bytes = readClassBytes(callee.ownerInternalName(), classLoader, classBytesCache);
        if (bytes == null) {
            logger.debug("Cannot find class resource for {}", callee.ownerInternalName());
            return;
        }
        try {
            ClassReader reader = new ClassReader(bytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!callee.methodName().equals(name) || !callee.descriptor().equals(descriptor)) {
                        return null;
                    }
                    return new CommandSendMethodVisitor(
                            access,
                            descriptor,
                            callee.argValues(),
                            collectedCommands,
                            collectedReturns,
                            pendingCallees,
                            classLoader,
                            classBytesCache,
                            depth);
                }
            }, ClassReader.EXPAND_FRAMES);
        } catch (Exception e) {
            logger.debug("Failed to scan callee {}.{}: {}",
                    callee.ownerInternalName(), callee.methodName(), e.getMessage());
        }
    }

    /**
     * When a helper factory method has an abstract/erased return type such as
     * {@code Command<?>} or {@code Object}, scan its {@code ARETURN} sites to
     * recover the concrete command class(es) it constructs and returns.
     */
    private static Set<String> scanReturnedTypes(
            CalleeRef callee,
            ClassLoader classLoader,
            Map<String, byte[]> classBytesCache,
            int depth) {
        if (depth > MAX_CALLEE_DEPTH || EntityTypeScanner.shouldSkipOwner(callee.ownerInternalName())) {
            return Set.of();
        }
        Set<String> returns = new LinkedHashSet<>();
        // Ignore any send() side-effects here; the caller's BFS also follows callees.
        scanSpecificMethod(callee, null, returns, null, classLoader, classBytesCache, depth);
        return returns;
    }

    private static byte[] readClassBytes(
            String ownerInternalName,
            ClassLoader classLoader,
            Map<String, byte[]> cache) {
        if (cache.containsKey(ownerInternalName)) {
            return cache.get(ownerInternalName);
        }
        String resourcePath = ownerInternalName + ".class";
        try (InputStream is = classLoader.getResourceAsStream(resourcePath)) {
            byte[] bytes = is != null ? is.readAllBytes() : null;
            cache.put(ownerInternalName, bytes);
            return bytes;
        } catch (Exception e) {
            cache.put(ownerInternalName, null);
            return null;
        }
    }

    private static ClassLoader resolveClassLoader(Class<?> targetClass) {
        ClassLoader cl = targetClass.getClassLoader();
        return cl != null ? cl : ClassLoader.getSystemClassLoader();
    }

    private static boolean isGenericType(String internalName) {
        return internalName == null
                || internalName.isEmpty()
                || OBJECT_INTERNAL.equals(internalName)
                || COMMAND_INTERNAL.equals(internalName);
    }

    /**
     * Represents one abstract JVM value on the operand stack or in a local slot.
     * Holds one or more internal class names (multiple when a factory returns
     * different command subclasses across branches).
     */
    private static final class Value {
        private static final Value UNKNOWN = new Value(Set.of());
        private static final Value PRIMITIVE = new Value(Set.of());

        private final Set<String> types;

        private Value(Set<String> types) {
            this.types = types;
        }

        static Value of(String internalName) {
            if (internalName == null || internalName.isEmpty()) return UNKNOWN;
            return new Value(Set.of(internalName));
        }

        static Value ofAll(Set<String> internalNames) {
            if (internalNames == null || internalNames.isEmpty()) return UNKNOWN;
            return new Value(Collections.unmodifiableSet(new LinkedHashSet<>(internalNames)));
        }

        boolean hasConcreteType() {
            for (String t : types) {
                if (!isGenericType(t)) return true;
            }
            return false;
        }

        String keyPart() {
            if (types.isEmpty()) return "_";
            if (types.size() == 1) return types.iterator().next();
            List<String> sorted = new ArrayList<>(types);
            Collections.sort(sorted);
            return String.join(",", sorted);
        }
    }

    /**
     * A method invocation to follow during BFS, carrying any concrete argument
     * types from the call site so wrapper functions like {@code send(Command<?>)}
     * preserve the caller's concrete command class.
     */
    private record CalleeRef(
            String ownerInternalName,
            String methodName,
            String descriptor,
            List<Value> argValues) {

        String key() {
            return keyOf(ownerInternalName, methodName, descriptor, argValues);
        }

        static String keyOf(String owner, String name, String desc, List<Value> args) {
            StringBuilder sb = new StringBuilder(owner).append('.').append(name).append(desc);
            if (args != null && !args.isEmpty()) {
                sb.append('|');
                for (int i = 0; i < args.size(); i++) {
                    if (i > 0) sb.append(';');
                    sb.append(args.get(i).keyPart());
                }
            }
            return sb.toString();
        }
    }

    /**
     * Abstract stack/local interpreter for a single method body.
     * Captures concrete command types passed to {@code CommandBus.send(...)},
     * tracks concrete returned types for helper factories, and enqueues
     * application callees and lambdas for BFS traversal.
     */
    private static class CommandSendMethodVisitor extends MethodVisitor {

        private final Set<String> collectedCommands;
        private final Set<String> collectedReturns;
        private final Deque<CalleeRef> pendingCallees;
        private final ClassLoader classLoader;
        private final Map<String, byte[]> classBytesCache;
        private final int depth;

        /** Top of stack is the last element. */
        private final Deque<Value> stack = new ArrayDeque<>();
        private final Map<Integer, Value> locals = new HashMap<>();
        /** NEW instruction label → type, so a frame can name an uninitialized object. */
        private final Map<Label, String> uninitializedTypes = new HashMap<>();
        private Label currentLabel;

        CommandSendMethodVisitor(
                int access,
                String methodDescriptor,
                List<Value> incomingArgValues,
                Set<String> collectedCommands,
                Set<String> collectedReturns,
                Deque<CalleeRef> pendingCallees,
                ClassLoader classLoader,
                Map<String, byte[]> classBytesCache,
                int depth) {
            super(Opcodes.ASM9);
            this.collectedCommands = collectedCommands;
            this.collectedReturns = collectedReturns;
            this.pendingCallees = pendingCallees;
            this.classLoader = classLoader;
            this.classBytesCache = classBytesCache;
            this.depth = depth;
            seedParameterLocals(access, methodDescriptor, incomingArgValues);
        }

        private void seedParameterLocals(int access, String descriptor, List<Value> incomingArgValues) {
            boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
            int slot = isStatic ? 0 : 1;
            Type[] paramTypes = Type.getArgumentTypes(descriptor);
            for (int i = 0; i < paramTypes.length; i++) {
                Value seeded = (incomingArgValues != null && i < incomingArgValues.size())
                        ? incomingArgValues.get(i)
                        : Value.UNKNOWN;
                if (!seeded.hasConcreteType() && paramTypes[i].getSort() == Type.OBJECT) {
                    seeded = Value.of(paramTypes[i].getInternalName());
                }
                locals.put(slot, seeded);
                slot += paramTypes[i].getSize();
            }
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stackItems) {
            Map<Integer, Value> next = new HashMap<>();
            int slot = 0;
            for (int i = 0; i < numLocal; i++) {
                Object item = local[i];
                if (item == Opcodes.LONG || item == Opcodes.DOUBLE) {
                    next.put(slot, Value.PRIMITIVE);
                    slot += 2;
                    continue;
                }
                if (item != Opcodes.TOP && item != Opcodes.UNINITIALIZED_THIS) {
                    Value incoming = valueFromFrame(item);
                    Value previous = locals.get(slot);
                    // Preserve a more specific type already known for this local
                    // (e.g. a concrete Command subtype seeded from a caller argument
                    // when the frame only declares the Command interface).
                    if (previous != null && previous.hasConcreteType() && !incoming.hasConcreteType()) {
                        next.put(slot, previous);
                    } else {
                        next.put(slot, incoming);
                    }
                }
                slot += 1;
            }
            locals.clear();
            locals.putAll(next);

            stack.clear();
            for (int i = 0; i < numStack; i++) {
                Object item = stackItems[i];
                if (item == Opcodes.TOP) continue;
                stack.addLast(valueFromFrame(item));
            }
        }

        @Override
        public void visitLabel(Label label) {
            currentLabel = label;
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
                        Opcodes.DCONST_0, Opcodes.DCONST_1 -> push(Value.PRIMITIVE);
                case Opcodes.POP, Opcodes.POP2, Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> pop();
                case Opcodes.DUP -> push(peek());
                case Opcodes.DUP_X1 -> {
                    Value v1 = pop();
                    Value v2 = pop();
                    push(v1);
                    push(v2);
                    push(v1);
                }
                case Opcodes.DUP_X2 -> {
                    Value v1 = pop();
                    Value v2 = pop();
                    Value v3 = pop();
                    push(v1);
                    push(v3);
                    push(v2);
                    push(v1);
                }
                case Opcodes.DUP2 -> {
                    Value v1 = pop();
                    Value v2 = pop();
                    push(v2);
                    push(v1);
                    push(v2);
                    push(v1);
                }
                case Opcodes.SWAP -> {
                    Value top = pop();
                    Value next = pop();
                    push(top);
                    push(next);
                }
                case Opcodes.AALOAD -> {
                    pop();
                    pop();
                    push(Value.UNKNOWN);
                }
                case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD,
                        Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> {
                    pop();
                    pop();
                    push(Value.PRIMITIVE);
                }
                case Opcodes.AASTORE, Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE,
                        Opcodes.DASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE -> {
                    pop();
                    pop();
                    pop();
                }
                case Opcodes.ARRAYLENGTH, Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG,
                        Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D,
                        Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F,
                        Opcodes.I2B, Opcodes.I2C, Opcodes.I2S -> {
                    pop();
                    push(Value.PRIMITIVE);
                }
                case Opcodes.IADD, Opcodes.LADD, Opcodes.FADD, Opcodes.DADD,
                        Opcodes.ISUB, Opcodes.LSUB, Opcodes.FSUB, Opcodes.DSUB,
                        Opcodes.IMUL, Opcodes.LMUL, Opcodes.FMUL, Opcodes.DMUL,
                        Opcodes.IDIV, Opcodes.LDIV, Opcodes.FDIV, Opcodes.DDIV,
                        Opcodes.IREM, Opcodes.LREM, Opcodes.FREM, Opcodes.DREM,
                        Opcodes.ISHL, Opcodes.LSHL, Opcodes.ISHR, Opcodes.LSHR,
                        Opcodes.IUSHR, Opcodes.LUSHR, Opcodes.IAND, Opcodes.LAND,
                        Opcodes.IOR, Opcodes.LOR, Opcodes.IXOR, Opcodes.LXOR,
                        Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG -> {
                    pop();
                    pop();
                    push(Value.PRIMITIVE);
                }
                case Opcodes.ARETURN -> {
                    Value returned = pop();
                    if (collectedReturns != null) {
                        for (String t : returned.types) {
                            if (!isGenericType(t)) {
                                collectedReturns.add(t);
                            }
                        }
                    }
                    stack.clear();
                }
                case Opcodes.ATHROW -> {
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
                push(Value.PRIMITIVE);
            } else if (opcode == Opcodes.NEWARRAY) {
                pop();
                push(Value.UNKNOWN);
            }
        }

        @Override
        public void visitVarInsn(int opcode, int slot) {
            switch (opcode) {
                case Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD -> push(Value.PRIMITIVE);
                case Opcodes.ALOAD -> push(locals.getOrDefault(slot, Value.UNKNOWN));
                case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE -> pop();
                case Opcodes.ASTORE -> locals.put(slot, pop());
                default -> {
                }
            }
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            switch (opcode) {
                case Opcodes.NEW -> {
                    if (currentLabel != null) {
                        uninitializedTypes.put(currentLabel, type);
                    }
                    push(Value.of(type));
                }
                case Opcodes.CHECKCAST -> {
                    Value top = pop();
                    // Keep concrete subtype when casting up to Command or Object.
                    if (top.hasConcreteType() && isGenericType(type)) {
                        push(top);
                    } else {
                        push(Value.of(type));
                    }
                }
                case Opcodes.INSTANCEOF -> {
                    pop();
                    push(Value.PRIMITIVE);
                }
                case Opcodes.ANEWARRAY -> {
                    pop();
                    push(Value.UNKNOWN);
                }
                default -> {
                }
            }
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            Type fieldType = Type.getType(descriptor);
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
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            pop();
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            pop();
        }

        @Override
        public void visitLdcInsn(Object value) {
            if (value instanceof String) {
                push(Value.of("java/lang/String"));
            } else if (value instanceof Type type && type.getSort() == Type.OBJECT) {
                push(Value.of("java/lang/Class"));
            } else {
                push(Value.PRIMITIVE);
            }
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            for (int i = 0; i < numDimensions; i++) {
                pop();
            }
            push(Value.UNKNOWN);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name,
                                    String descriptor, boolean isInterface) {
            Type[] argTypes = Type.getArgumentTypes(descriptor);
            List<Value> arguments = new ArrayList<>(argTypes.length);
            for (int i = 0; i < argTypes.length; i++) {
                arguments.add(pop());
            }
            Collections.reverse(arguments);
            if (opcode != Opcodes.INVOKESTATIC) {
                pop(); // receiver
            }

            if ("send".equals(name) && owner != null && owner.contains("CommandBus")) {
                if (collectedCommands != null && !arguments.isEmpty()) {
                    // CommandBus.send(CommandHandler, Command) passes the command at index 1;
                    // send(Command) and send(Command, String) pass it at index 0.
                    int cmdArgIndex = (argTypes.length >= 2
                            && argTypes[0].getSort() == Type.OBJECT
                            && argTypes[0].getInternalName().contains("CommandHandler"))
                            ? 1
                            : 0;
                    if (cmdArgIndex < arguments.size()) {
                        for (String cmdType : arguments.get(cmdArgIndex).types) {
                            if (!isGenericType(cmdType)) {
                                collectedCommands.add(cmdType);
                            }
                        }
                    }
                }
                pushReturn(descriptor);
                return;
            }

            if ("<init>".equals(name)) {
                // Arguments and the uninitialized instance were popped; a DUP'd reference
                // to `owner` remains on top of the stack (if the caller kept the result).
                return;
            }

            // If this application method returns the Command interface (e.g. a helper
            // factory `Command<?> buildCommand(event)`), inspect its ARETURN sites to
            // recover the concrete command class(es).
            Type returnType = Type.getReturnType(descriptor);
            if (returnType.getSort() == Type.OBJECT
                    && COMMAND_INTERNAL.equals(returnType.getInternalName())
                    && !EntityTypeScanner.shouldSkipOwner(owner)) {
                Set<String> returned = scanReturnedTypes(
                        new CalleeRef(owner, name, descriptor, arguments),
                        classLoader,
                        classBytesCache,
                        depth + 1);
                if (!returned.isEmpty()) {
                    push(Value.ofAll(returned));
                } else {
                    pushReturn(descriptor);
                }
            } else {
                pushReturn(descriptor);
            }

            enqueueCallee(owner, name, descriptor, arguments);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor,
                                           Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            Type[] argTypes = Type.getArgumentTypes(descriptor);
            List<Value> capturedArgs = new ArrayList<>(argTypes.length);
            for (int i = 0; i < argTypes.length; i++) {
                capturedArgs.add(pop());
            }
            Collections.reverse(capturedArgs);
            pushReturn(descriptor);

            if (bootstrapMethodArguments == null) return;
            for (Object arg : bootstrapMethodArguments) {
                if (arg instanceof Handle handle) {
                    // For a non-static lambda method, capturedArgs[0] is `this` (receiver),
                    // and remaining capturedArgs map to the lambda's leading parameters.
                    List<Value> lambdaArgs = handle.getTag() == Opcodes.H_INVOKESTATIC
                            ? capturedArgs
                            : (capturedArgs.size() > 1 ? capturedArgs.subList(1, capturedArgs.size()) : List.of());
                    enqueueCallee(handle.getOwner(), handle.getName(), handle.getDesc(), lambdaArgs);
                }
            }
        }

        private void enqueueCallee(String owner, String name, String descriptor, List<Value> argValues) {
            if (pendingCallees == null) return;
            if (owner == null || owner.startsWith("[")) return;
            if ("<init>".equals(name) || "<clinit>".equals(name)) return;
            if (EntityTypeScanner.shouldSkipOwner(owner)) return;
            pendingCallees.add(new CalleeRef(owner, name, descriptor, List.copyOf(argValues)));
        }

        private void pushReturn(String descriptor) {
            Type returnType = Type.getReturnType(descriptor);
            if (returnType.getSort() != Type.VOID) {
                push(valueFromType(returnType));
            }
        }

        private Value valueFromType(Type type) {
            if (type.getSort() == Type.OBJECT) {
                return Value.of(type.getInternalName());
            }
            return Value.PRIMITIVE;
        }

        private Value valueFromFrame(Object item) {
            if (item instanceof String internalName) {
                return internalName.startsWith("[") ? Value.UNKNOWN : Value.of(internalName);
            }
            if (item instanceof Label label) {
                String uninit = uninitializedTypes.get(label);
                return uninit != null ? Value.of(uninit) : Value.UNKNOWN;
            }
            if (item == Opcodes.INTEGER || item == Opcodes.FLOAT
                    || item == Opcodes.LONG || item == Opcodes.DOUBLE) {
                return Value.PRIMITIVE;
            }
            return Value.UNKNOWN;
        }

        private void push(Value value) {
            stack.addLast(value);
        }

        private Value pop() {
            return stack.isEmpty() ? Value.UNKNOWN : stack.removeLast();
        }

        private Value peek() {
            return stack.isEmpty() ? Value.UNKNOWN : stack.peekLast();
        }
    }
}
