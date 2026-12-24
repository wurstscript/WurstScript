package de.peeeq.wurstio;

import java.util.concurrent.CancellationException;
import com.google.common.base.Preconditions;
import com.google.common.collect.Maps;
import org.wurstscript.projectconfig.WurstProjectConfigData;
import de.peeeq.wurstio.intermediateLang.interpreter.CompiletimeNatives;
import de.peeeq.wurstio.intermediateLang.interpreter.ProgramStateIO;
import de.peeeq.wurstio.jassinterpreter.InterpreterException;
import de.peeeq.wurstio.jassinterpreter.ReflectionNativeProvider;
import de.peeeq.wurstio.jassinterpreter.mocks.TimerMock;
import de.peeeq.wurstio.jassinterpreter.providers.GamecacheProvider;
import de.peeeq.wurstio.jassinterpreter.providers.HashtableProvider;
import de.peeeq.wurstio.mpq.MpqEditor;
import de.peeeq.wurstscript.WLogger;
import de.peeeq.wurstscript.ast.Element;
import de.peeeq.wurstscript.ast.GlobalVarDef;
import de.peeeq.wurstscript.ast.GlobalOrLocalVarDef;
import de.peeeq.wurstscript.ast.TranslatedToImFunction;
import de.peeeq.wurstscript.attributes.CompileError;
import de.peeeq.wurstscript.attributes.ErrorHandler;
import de.peeeq.wurstscript.gui.WurstGui;
import de.peeeq.wurstscript.intermediatelang.*;
import de.peeeq.wurstscript.intermediatelang.interpreter.ILInterpreter;
import de.peeeq.wurstscript.intermediatelang.interpreter.ILStackFrame;
import de.peeeq.wurstscript.intermediatelang.interpreter.LocalState;
import de.peeeq.wurstscript.intermediatelang.interpreter.ProgramState;
import de.peeeq.wurstscript.intermediatelang.optimizer.FunctionSplitter;
import de.peeeq.wurstscript.jassIm.*;
import de.peeeq.wurstscript.jassinterpreter.TestFailException;
import de.peeeq.wurstscript.jassinterpreter.TestSuccessException;
import de.peeeq.wurstscript.parser.WPos;
import de.peeeq.wurstscript.translation.imtranslation.ClassManagementVars;
import de.peeeq.wurstscript.translation.imtranslation.*;
import de.peeeq.wurstscript.translation.lua.translation.LuaHotReload;
import de.peeeq.wurstscript.types.TypesHelper;
import de.peeeq.wurstscript.utils.Pair;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.PrintStream;
import java.util.*;
import java.util.stream.Collectors;

public class CompiletimeFunctionRunner implements AutoCloseable {

    private final ImProg imProg;
    private final ILInterpreter interpreter;
    private final WurstGui gui;
    private final FunctionFlagToRun functionFlag;
    private final Map<ImFunction, Pair<de.peeeq.wurstscript.jassIm.Element, String>> failTests = Maps.newLinkedHashMap();
    private final ProgramStateIO globalState;
    private final ImTranslator translator;
    private boolean injectObjects;
    private final Deque<Runnable> delayedActions = new ArrayDeque<>();
    /**
     * The objects to allocate in the compile-time state, by allocator: the {@link ClassManagementVars} of their
     * inheritance group on Jass, and {@link #SHARED_LUA_ALLOCATOR} for all of them on Lua.
     */
    private final Map<Object, List<CompiletimeObjectInit>> compiletimeObjects = new LinkedHashMap<>();
    private static final Object SHARED_LUA_ALLOCATOR = new Object();
    private final Map<String, Long> compiletimeFunctionNanos = new LinkedHashMap<>();
    private long compiletimeExprNanos = 0L;
    /**
     * What each compiletime expression computes, for the identity of the objects and hashtables its value holds
     * ({@link #globalIdentity}): the function holding it and its place among that function's compiletime expressions.
     */
    private final Map<ImCompiletimeExpr, String> expressionPaths = new IdentityHashMap<>();
    private final Map<ILconst, String> materializationPaths = new IdentityHashMap<>();
    private final Map<ImCompiletimeExpr, String> expressionRoots = new IdentityHashMap<>();
    private final Map<String, Integer> expressionCounts = new TreeMap<>();
    private final Map<String, Integer> persistedExpressionCounts = new TreeMap<>();
    /** Where the value being materialised was found, for a global {@link #globalForObject} or {@link #globalForHandle} makes. */
    private String pendingPath = "";
    /**
     * The state of a {@code @compiletime} global being replayed: that global, and which of its states (one per
     * specialisation of a generic one), where the values the replay writes are found ({@link #globalIdentity}).
     */
    private String statePath = "";

    public ILInterpreter getInterpreter() {
        return interpreter;
    }

    public ProgramStateIO getGlobalState() {
        return globalState;
    }


    public enum FunctionFlagToRun {
        Tests {
            @Override
            public boolean matches(ImFunction f) {
                return f.hasFlag(FunctionFlagEnum.IS_TEST) || f.isCompiletime();
            }
        },
        CompiletimeFunctions {
            @Override
            public boolean matches(ImFunction f) {
                return f.isCompiletime();
            }
        };

        public abstract boolean matches(ImFunction f);
    }


    public CompiletimeFunctionRunner(
        ImTranslator tr, ImProg imProg, Optional<File> mapFile, MpqEditor mpqEditor, WurstGui gui,
        FunctionFlagToRun flag, WurstProjectConfigData projectConfigData, boolean isProd, boolean cache) {
        Preconditions.checkNotNull(imProg);
        this.translator = tr;
        this.imProg = imProg;
        globalState = new ProgramStateIO(mapFile, mpqEditor, gui, imProg, true);
        // The interpreter is handed a program; this hands over the one thing it cannot work out from
        // the program alone, which is what a specialised node was copied from.
        globalState.setSpecialisations(tr);
        if (tr.isLuaTarget()) {
            globalState.useLuaTarget();
        }
        initializeBackendConstants();
        this.interpreter = new ILInterpreter(imProg, gui, mapFile, globalState);

        interpreter.addNativeProvider(new CompiletimeNatives(globalState, projectConfigData, isProd));
        interpreter.addNativeProvider(new ReflectionNativeProvider(interpreter));
        this.gui = gui;
        this.functionFlag = flag;
    }

    private void initializeBackendConstants() {
        for (ImVar global : imProg.getGlobals()) {
            if (global.getName().equals("MagicFunctions_isLua")) {
                globalState.setValUntracked(global, ILconstBool.instance(translator.isLuaTarget()));
                return;
            }
        }
    }

    public void run() {
        try {
            long t0 = System.nanoTime();
            List<Either<ImCompiletimeExpr, ImFunction>> toExecute = new ArrayList<>();
            collectCompiletimeExpressions(toExecute);
            collectCompiletimeFunctions(toExecute);
            long tCollected = System.nanoTime();

            toExecute.sort(Comparator.comparingInt(this::getOrderIndex));
            long tSorted = System.nanoTime();

            execute(toExecute);
            long tExecuted = System.nanoTime();
            if (globalState.typeIdsRead()) {
                translator.rememberTypeIdsBeforeGenerics(globalState.genericTypeIdReads());
            }

            if (functionFlag == FunctionFlagToRun.CompiletimeFunctions) {
                emitCompiletimeState();
            }

            if (functionFlag == FunctionFlagToRun.CompiletimeFunctions) {
                interpreter.writebackGlobalState(isInjectObjects());
            }
            long tWriteback = System.nanoTime();
            runDelayedActions();
            translator.setCompiletimeExpressionCounts(persistedExpressionCounts);
            translator.setLuaIndexedStringBytes(globalState.luaIndexedStrings().stream().map(ILconstString::getVal).toList());
            translator.setCompiletimeIntegerReferences(globalState.objectIdsRead());
            emitCompiletimeObjectAllocs();
            if (functionFlag == FunctionFlagToRun.CompiletimeFunctions) {
                insertCompiletimeScalarStateInitCalls();
                insertCompiletimeArrayStateInitCalls();
            }
            long tDelayed = System.nanoTime();

            partitionCompiletimeStateInitFunction();
            long tPartitioned = System.nanoTime();
            logCompiletimeTiming(toExecute, t0, tCollected, tSorted, tExecuted, tWriteback, tDelayed, tPartitioned);

        } catch (CancellationException e) {
            throw e;
        } catch (InterpreterException e) {
            Element origin = e.getTrace();
            sendErrors(origin, e.getMessage(), e);
            if (isUnitTestMode()) {
                throw e;
            }
        } catch (Throwable e) {
            WLogger.severe(e);
            de.peeeq.wurstscript.jassIm.Element s = interpreter.getLastStatement();
            Element origin = s == null ? null : s.attrTrace();
            if (origin != null) {
                sendErrors(origin, describeFailure(e), e);
            } else {
                throw new Error("could not get origin", e);
            }
            if (isUnitTestMode()) {
                throw e;
            }
        }

    }

    private void logCompiletimeTiming(List<Either<ImCompiletimeExpr, ImFunction>> toExecute,
                                      long t0, long tCollected, long tSorted, long tExecuted,
                                      long tWriteback, long tDelayed, long tPartitioned) {
        int exprCount = 0;
        int funcCount = 0;
        for (Either<ImCompiletimeExpr, ImFunction> e : toExecute) {
            if (e.isLeft()) {
                exprCount++;
            } else {
                funcCount++;
            }
        }
        WLogger.info(String.format(
            "Compiletime breakdown: total=%dms collect=%dms sort=%dms execute=%dms writeback=%dms delayed=%dms partition=%dms funcs=%d exprs=%d exprEval=%dms",
            ms(tPartitioned - t0),
            ms(tCollected - t0),
            ms(tSorted - tCollected),
            ms(tExecuted - tSorted),
            ms(tWriteback - tExecuted),
            ms(tDelayed - tWriteback),
            ms(tPartitioned - tDelayed),
            funcCount,
            exprCount,
            ms(compiletimeExprNanos)
        ));
        if (!compiletimeFunctionNanos.isEmpty()) {
            List<Map.Entry<String, Long>> top = compiletimeFunctionNanos.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .limit(10)
                .collect(Collectors.toList());
            StringBuilder sb = new StringBuilder("Top compiletime functions:");
            for (Map.Entry<String, Long> e : top) {
                sb.append("\n  ").append(e.getKey()).append(": ").append(ms(e.getValue())).append("ms");
            }
            WLogger.info(sb.toString());
        }
    }

    private static long ms(long nanos) {
        return nanos / 1_000_000L;
    }

    private void partitionCompiletimeStateInitFunction() {
        if (compiletimeStateInitFunction != null) {
            Set<ImFunction> before = Collections.newSetFromMap(new IdentityHashMap<>());
            before.addAll(imProg.getFunctions());
            FunctionSplitter.splitFunc(translator, compiletimeStateInitFunction);
            List<ImFunction> parts = new ArrayList<>();
            for (ImFunction f : imProg.getFunctions()) {
                if (!before.contains(f)) {
                    parts.add(f);
                }
            }
            translator.setCompiletimeStateFunctions(compiletimeStateInitFunction, parts);
        }
        List<ImFunction> splitTargets = new ArrayList<>(scalarStateSplitTargets);
        splitTargets.addAll(arrayStateSplitTargets);
        splitTargets.sort(Comparator.comparing(ImFunction::getName));
        for (ImFunction stateFunction : splitTargets) {
            if (!stateFunction.getBody().isEmpty()) {
                FunctionSplitter.splitFunc(translator, stateFunction);
            }
        }
    }

    private boolean isUnitTestMode() {
        return Optional.ofNullable(imProg)
                .map(ImProg::attrTrace)
                .map(Element::getErrorHandler)
                .map(ErrorHandler::isUnitTestMode)
                .orElse(false);
    }

    private void sendErrors(Element origin, String msg, Throwable ex) {
        gui.sendError(new CompileError(origin.attrSource(),
                msg == null || msg.isBlank() ? describeFailure(ex) : msg,
                CompileError.ErrorType.ERROR, ex));

        // stackframe messages ...
        for (ILStackFrame sf : interpreter.getStackFrames().getStackFrames().reversed()) {
            gui.sendError(sf.makeCompileError());
        }
    }

    static String describeFailure(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    /**
     * Run actions that must be run after all other code
     */
    private void runDelayedActions() {
        while (!delayedActions.isEmpty()) {
            delayedActions.removeFirst().run();
        }
    }

    private void execute(List<Either<ImCompiletimeExpr, ImFunction>> es) {
        for (Either<ImCompiletimeExpr, ImFunction> e : es) {
            if (e.isLeft()) {
                ImCompiletimeExpr cte = e.getLeft();
                executeCompiletimeExpr(cte);
            } else {
                ImFunction f = e.getRight();
                executeCompiletimeFunction(f);
            }
        }
        interpreter.completeTimers();
    }

    private int getOrderIndex(Either<ImCompiletimeExpr, ImFunction> e) {
        if (e.isLeft()) {
            ImCompiletimeExpr cte = e.getLeft();
            return cte.getExecutionOrderIndex();
        } else {
            ImFunction f = e.getRight();
            for (FunctionFlag flag : f.getFlags()) {
                if (flag instanceof FunctionFlagCompiletime cflag) {
                    return cflag.getOrderIndex();

                }
            }
            return 0;
        }
    }

    private void collectCompiletimeFunctions(List<Either<ImCompiletimeExpr, ImFunction>> toExecute) {
        for (ImFunction f : imProg.getFunctions()) {
            if (functionFlag.matches(f)) {
                toExecute.add(Either.forRight(f));
            }
        }
    }

    /**
     * The functions a run with {@code flag} starts from or evaluates: the ones it executes, and the ones holding an
     * expression it evaluates, which it does whether anything calls the function or not. A pass which removes the
     * functions nothing reaches before the run takes these as roots, or the run misses code it would have executed.
     */
    public static Set<ImFunction> functionsOfTheRun(ImProg prog, FunctionFlagToRun flag) {
        Set<ImFunction> result = new LinkedHashSet<>();
        for (ImFunction f : prog.getFunctions()) {
            if (flag.matches(f)) {
                result.add(f);
            }
        }
        // collectCompiletimeExpressions finds the expressions of the whole program, so this does too
        ImFunction.DefaultVisitor holders = new ImFunction.DefaultVisitor() {
            private ImFunction holder;

            @Override
            public void visit(ImFunction f) {
                holder = f;
                super.visit(f);
            }

            @Override
            public void visit(ImCompiletimeExpr e) {
                super.visit(e);
                result.add(holder);
            }
        };
        for (ImFunction f : ImHelper.calculateFunctionsOfProg(prog)) {
            f.accept(holders);
        }
        return result;
    }

    private void collectCompiletimeExpressions(List<Either<ImCompiletimeExpr, ImFunction>> toExecute) {
        Map<String, Integer> ordinals = new HashMap<>();
        imProg.accept(new de.peeeq.wurstscript.jassIm.Element.DefaultVisitor() {
            @Override
            public void visit(ImCompiletimeExpr e) {
                super.visit(e);
                toExecute.add(Either.forLeft(e));
                if (translator.getRunArgs().isLuaHotReload()) {
                    ImType type = e.attrTyp();
                    // Scalar results cannot own a snapshot. Keep their edits out of the reference ordinal space.
                    if (TypesHelper.isIntType(type) || TypesHelper.isRealType(type)
                        || TypesHelper.isBoolType(type) || TypesHelper.isStringType(type)) {
                        return;
                    }
                }
                ImFunction holder = e.getNearestFunc();
                String root = holder == null ? "program" : LuaHotReload.functionId(holder);
                for (Element scope = e.getTrace(); scope != null; scope = scope.getParent()) {
                    if (scope instanceof GlobalOrLocalVarDef binding) {
                        root += ":binding:" + binding.getName();
                        break;
                    }
                    if (scope instanceof TranslatedToImFunction) {
                        break;
                    }
                }
                int ordinal = ordinals.merge(root, 1, Integer::sum) - 1;
                expressionPaths.put(e, root + "#" + ordinal);
                expressionRoots.put(e, root);
            }
        });
        expressionCounts.putAll(ordinals);
    }


    private void executeCompiletimeExpr(ImCompiletimeExpr cte) {
        long t0 = System.nanoTime();
        try {
            ProgramState globalState = interpreter.getGlobalState();
            globalState.setLastStatement(cte);
            globalState.resetStackframes();
            globalState.pushStackframe(cte, cte.attrTrace().attrErrorPos());
            LocalState localState = new LocalState();
            ILconst value = cte.evaluate(globalState, localState);
            for (ImCompiletimeExpr evaluated : globalState.takeEvaluatedCompiletimeExpressions()) {
                ILconst result = Objects.requireNonNull(globalState.getCompiletimeResult(evaluated));
                if (!hasMaterializedValue(result)) {
                    continue;
                }
                String path = expressionPaths.get(evaluated);
                if (path == null) {
                    throw new IllegalStateException("Unregistered compile-time expression " + evaluated);
                }
                rememberMaterializationPaths(result, path);
            }
            if (hasMaterializedValue(value)) {
                String root = expressionRoots.get(cte);
                persistedExpressionCounts.put(root, expressionCounts.get(root));
            }
            ImExpr newExpr = constantToExpr(cte.getTrace(), value, null, expressionPaths.getOrDefault(cte, ""));
            if (translator.isLuaTarget() && value instanceof ILconstInt zero && zero.getVal() == 0) {
                // convert 0 to null/nil, if the value is 0 and not a numeric type
                ImExpr expr = cte.getExpr();

                if(expr instanceof ImNull) {
                    newExpr = ImHelper.nullExpr();
                } else {
                    @Nullable ImType exprType = null;
                    if(expr instanceof ImFunctionCall imFunctionCall) {
                        exprType = imFunctionCall.getFunc().getReturnType();
                    } else if(expr instanceof ImVarAccess imVarAccess) {
                        exprType = imVarAccess.getVar().getType();
                    } else if(expr instanceof ImVarArrayAccess imVarArrayAccess) {
                        ImType type = imVarArrayAccess.getVar().getType();
                        if(type instanceof ImArrayLikeType imArrayLikeType) {
                            exprType = imArrayLikeType.getEntryType();
                        }
                    }
                    if (exprType != null && luaZeroIsNull(exprType, zero)) {
                        newExpr = ImHelper.nullExpr();
                    }
                }
                // TODO is this complete? Are there more cases where 0 must be replaced?
                // A function can return null
                // null can be a literal
                // null can be a variable
            }
            cte.replaceBy(newExpr);
        } catch (InterpreterException e) {
            String msg = ILInterpreter.buildStacktrace(globalState, e);
            e.setStacktrace(msg);
            e.setTrace(cte.attrTrace());
            throw e;
        } finally {
            compiletimeExprNanos += System.nanoTime() - t0;
        }
    }

    private static boolean hasMaterializedValue(ILconst value) {
        if (value instanceof ILconstObject || value instanceof IlConstHandle) {
            return true;
        }
        if (value instanceof ILconstTuple tuple) {
            for (ILconst component : tuple.values()) {
                if (hasMaterializedValue(component)) return true;
            }
        }
        return false;
    }

    /** A dependency owns its returned graph before an earlier source binding can alias the graph or one of its fields. */
    private void rememberMaterializationPaths(ILconst root, String rootPath) {
        record Visit(ILconst value, String path) {}
        Deque<Visit> pending = new ArrayDeque<>();
        pending.push(new Visit(root, rootPath));
        while (!pending.isEmpty()) {
            Visit visit = pending.pop();
            ILconst value = visit.value();
            String path = visit.path();
            if (value instanceof ILconstObject object) {
                if (materializationPaths.putIfAbsent(object, path) != null) {
                    continue;
                }
                // Preserve depth-first ownership of aliases without recursing on user data.
                List<Visit> children = new ArrayList<>();
                for (var field : object.getAttributes().rowMap().entrySet()) {
                    for (var element : field.getValue().entrySet()) {
                        if (hasMaterializedValue(element.getValue())) {
                            children.add(new Visit(element.getValue(), objectIdentity(path) + "."
                                + LuaHotReload.variableId(field.getKey()) + element.getKey()));
                        }
                    }
                }
                children.reversed().forEach(pending::push);
            } else if (value instanceof IlConstHandle handle) {
                materializationPaths.putIfAbsent(handle, path);
            } else if (value instanceof ILconstTuple tuple) {
                for (int i = tuple.values().size() - 1; i >= 0; i--) {
                    pending.push(new Visit(tuple.values().get(i), path + "/" + i));
                }
            }
        }
    }


    private final GetAForB<ILconstObject, ImVar> globalForObject = new GetAForB<ILconstObject, ImVar>() {
        @Override
        public ImVar initFor(ILconstObject obj) {
            // Traced to the program, as the globals for handles are: the object's trace is its allocation, which
            // lies in its class, and a global traced into a generic class is taken for a static field of that
            // class (EliminateGenerics.identifyGenericGlobals), which this global, holding one object, is not.
            ImVar res = JassIm.ImVar(imProg.getTrace(), obj.getType(), obj.getType() + "_compiletime", false);
            imProg.getGlobals().add(res);
            globalState.setValUntracked(res, obj);
            String path = globalIdentity(res);

            registerCompiletimeObject(obj, res);


            Element trace = obj.getTrace();

            delayedActions.add(() -> {
                if (obj.isDestroyed()) {
                    // Destroy releases the descriptor, not the field storage. Only the last
                    // occupant of the slot may replay its fields, even if it too was destroyed
                    // and the sole retained alias came from an earlier allocation.
                    ILconstObject last = Objects.requireNonNull(globalState.getObjectByIndex(obj.getObjectId(), obj.getType()));
                    if (last != obj) {
                        if (last.getType().equalsType(obj.getType())) {
                            constantToExpr(trace, last, last.getType(), path + "/slot");
                        }
                        return;
                    }
                    if (translator.isLuaTarget()) {
                        restoreLuaFieldDefaults(obj, res);
                    }
                }
                for (Map.Entry<ImVar, Map<List<Integer>, ILconst>> entry : obj.getAttributes().rowMap().entrySet()) {
                    ImVar var = entry.getKey();
                    Map<List<Integer>, ILconst> value1 = entry.getValue();
                    for (Map.Entry<List<Integer>, ILconst> entry2 : value1.entrySet()) {
                        List<Integer> indexes = entry2.getKey();
                        ILconst attrValue = entry2.getValue();
                        ImExprs indexesT = JassIm.ImExprs();
                        for (Integer i : indexes) {
                            indexesT.add(JassIm.ImIntVal(i));
                        }
                        // The owner is already allocated at its original id. Its own saved id
                        // needs no extra reference to the global or runtime cast.
                        ImExpr value2 = attrValue instanceof ILconstInt id && id.getReferencedObject() == obj
                            ? JassIm.ImIntVal(id.getVal())
                            : constantToExpr(attrValue instanceof IlConstHandle ? var.getTrace() : trace, attrValue, null,
                                path + "." + LuaHotReload.variableId(var) + indexes);
                        if (translator.isLuaTarget() && attrValue instanceof ILconstInt zero && zero.getVal() == 0) {
                            ImType varType = var.getType();
                            if(varType instanceof ImArrayLikeType) {
                                varType = ((ImArrayLikeType) varType).getEntryType();
                            }
                            if (luaZeroIsNull(varType, zero)) {
                                value2 = ImHelper.nullExpr();
                            }
                        }
                        addCompiletimeStateInit(JassIm.ImSet(trace, JassIm.ImMemberAccess(trace, JassIm.ImVarAccess(res), JassIm.ImTypeArguments(), var, indexesT), value2));
                    }
                }
            });

            return res;
        }
    };

    /** A dead slot has no allocation to supply Lua's per-instance array tables and scalar defaults. */
    private void restoreLuaFieldDefaults(ILconstObject obj, ImVar slot) {
        Element trace = obj.getTrace();
        for (ImVar field : LuaFieldDefaults.fieldsOf(obj.getImClass(), translator)) {
            if (obj.get(field, List.of()).isPresent()) {
                continue;
            }
            ImMemberAccess target = JassIm.ImMemberAccess(trace, JassIm.ImVarAccess(slot),
                JassIm.ImTypeArguments(), field, JassIm.ImExprs());
            ImType type = target.attrTyp();
            ImExpr value;
            if (type instanceof ImArrayLikeType) {
                ImVar array = JassIm.ImVar(trace, type, "retainedFieldArray", false);
                getCompiletimeStateInitFunction().getLocals().add(array);
                value = JassIm.ImVarAccess(array);
            } else if (type instanceof ImSimpleType || type instanceof ImTupleType) {
                value = LuaFieldDefaults.retainedFieldDefault(type);
                if (value instanceof ImNull) {
                    continue;
                }
            } else {
                continue;
            }
            addCompiletimeStateInit(JassIm.ImSet(trace, target, value));
        }
    }

    private final GetAForB<IlConstHandle, ImVar> globalForHandle = new GetAForB<IlConstHandle, ImVar>() {
        @Override
        public ImVar initFor(IlConstHandle a) {

            Element trace = imProg.getTrace();

            ImExpr init;

            Object obj = a.getObj();
            if (obj instanceof HashtableProvider.WurstHashtable || obj instanceof GamecacheProvider.Cache) {
                ImType type = obj instanceof GamecacheProvider.Cache
                    ? JassIm.ImSimpleType("gamecache") : TypesHelper.imHashTable();
                ImVar res = JassIm.ImVar(trace, type, type + "_compiletime", false);
                imProg.getGlobals().add(res);
                globalState.setValUntracked(res, a);
                String path = globalIdentity(res);

                init = obj instanceof GamecacheProvider.Cache cache
                    ? constantToExprGameCache(trace, res, path, cache)
                    : constantToExprHashtable(trace, res, path, (HashtableProvider.WurstHashtable) obj);
                addCompiletimeStateInitAlloc(trace, res, init);

                return res;
            } else {
                throw new InterpreterException(trace, "Cannot persist a compile-time handle of type " + obj.getClass().getSimpleName() + " at " + pendingPath);
            }
        }
    };

    /**
     * The identity of a global which holds an object or hashtable a compile-time value holds: where the value was found
     * ({@link #pendingPath}), from what it was computed for (a compiletime expression, a global's state) through the
     * fields, indexes and tuple components which lead to it. A Lua hot-reload build names the global after it
     * ({@link ImTranslator#compiletimeGlobalIdentity}), so adding, moving or removing another compile-time value
     * renames none of the others: numbered in the order they were found, the running map's objects were given to other
     * constants.
     */
    private String globalIdentity(ImVar global) {
        String identity = objectIdentity(pendingPath);
        translator.setCompiletimeGlobalIdentity(global, identity);
        return identity;
    }

    /** Bound the space used by the prefixes of a long chain while retaining a stable owner on hot reload. */
    private static String objectIdentity(String path) {
        if (path.length() > 1024) {
            return "compiletime:sha256:" + com.google.common.hash.Hashing.sha256()
                .hashString(path, java.nio.charset.StandardCharsets.UTF_8);
        }
        return "compiletime:" + path;
    }

    /**
     * The text for a string a compiletime expression produced, which becomes a literal in the
     * generated script.
     * <p>
     * A string held by the interpreter is a sequence of bytes and may hold half of a character -
     * slicing one in half is a thing the standard library does deliberately. A literal cannot: the
     * script is written as UTF-8 and neither Jass nor the escaping here can write a byte down
     * numerically, so half a character would go in as the replacement character and come back out
     * three bytes long. Refused rather than carried across at a different length.
     */
    private String literalText(ILconstString value, Element trace) {
        if (!value.isText()) {
            throw new CompileError(trace, "A compiletime expression returned a string holding part of a"
                + " multibyte character, which cannot be written into the generated script. Slice it"
                + " where the program runs rather than at compiletime, or keep whole characters.");
        }
        return value.text();
    }

    /**
     * A real as a decimal literal both backends read: the shortest decimal which reads back as the
     * same float, without the exponent Java prints from 10^7 on and below 10^-3, which Jass does not parse.
     */
    private static String realLiteral(Element trace, float value) {
        if (!Float.isFinite(value)) {
            throw new InterpreterException(trace, "The compile-time real " + value + " has no literal.");
        }
        String plain = new java.math.BigDecimal(Float.toString(value)).toPlainString();
        return plain.contains(".") ? plain : plain + ".";
    }

    private static boolean luaZeroIsNull(ImType type, ILconstInt zero) {
        // An erased field can hold both the number 0 and a null class reference.
        if (type instanceof ImAnyType) {
            return zero.isNullReference();
        }
        return !TypesHelper.isIntType(type) && !TypesHelper.isRealType(type);
    }

    /** {@code value} as an expression; {@code path} says where it was found ({@link #globalIdentity}). */
    private ImExpr constantToExpr(Element trace, ILconst value, @Nullable ImType expectedType, String path) {
        if (value instanceof ILconstBool iLconstBool) {
            return JassIm.ImBoolVal(iLconstBool.getVal());
        } else if (value instanceof ILconstInt iLconstInt) {
            // Only an erased numeric zero needs Lua's sentinel. An ordinary zero stays raw.
            if (iLconstInt.isErasedZero()) {
                return JassIm.ImCast(JassIm.ImIntVal(0), JassIm.ImAnyType(), TypesHelper.imInt());
            }
            // Old generic storage erases object references to ints. Only a direct cast carries
            // the allocator identity. Arithmetic results and ordinary ints remain literals.
            ILconstObject object = iLconstInt.getReferencedObject();
            if (object != null && !object.isDestroyed()) {
                ImExpr ref = constantToExpr(trace, object, object.getType(), path);
                return JassIm.ImCast(ref, object.getType(), TypesHelper.imInt());
            }
            return JassIm.ImIntVal(iLconstInt.getVal());
        } else if (value instanceof ILconstReal iLconstReal) {
            return JassIm.ImRealVal(realLiteral(trace, iLconstReal.getVal()));
        } else if (value instanceof ILconstString iLconstString) {
            return JassIm.ImStringVal(literalText(iLconstString, trace));
        } else if (value instanceof ILconstNull) {
            return expectedType == null ? ImHelper.nullExpr() : JassIm.ImNull(expectedType.copy());
        } else if (value instanceof ILconstTuple iLconstTuple) {
            List<ImExpr> list = new ArrayList<>();
            ImTupleType tupleType = expectedType instanceof ImTupleType imTupleType ? imTupleType : null;
            int index = 0;
            for (ILconst e : iLconstTuple.values()) {
                ImType elementType = tupleType != null && index < tupleType.getTypes().size()
                    ? tupleType.getTypes().get(index) : null;
                ImExpr imExpr = constantToExpr(trace, e, elementType, path + "/" + index);
                list.add(imExpr);
                index++;
            }
            return JassIm.ImTupleExpr(
                    JassIm.ImExprs(
                        list
                    )
            );
        } else if (value instanceof IlConstHandle h) {
            if (h.getObj() instanceof TimerMock) {
                throw new CompileError(trace, "Cannot persist a timer at compile time. Create it at runtime or "
                    + "remove its entry from compile-time storage before migration.");
            }
            pendingPath = materializationPaths.getOrDefault(h, path);
            ImVar hVar = globalForHandle.getFor(h);
            translator.recordCompiletimeReferenceOwner(path, hVar);
            return JassIm.ImVarAccess(hVar);
        } else if (value instanceof ILconstObject) {
            ILconstObject obj = globalState.toObject(value);
            pendingPath = materializationPaths.getOrDefault(obj, path);
            ImVar v = globalForObject.getFor(obj);
            translator.recordCompiletimeReferenceOwner(path, v);
            return JassIm.ImVarAccess(v);
        }
        throw new InterpreterException(trace, "Compiletime expression returned unsupported value " + value);

    }

    private void registerCompiletimeObject(ILconstObject obj, ImVar targetVar) {
        Object allocator = translator.isLuaTarget()
            ? SHARED_LUA_ALLOCATOR
            : translator.getClassManagementVarsFor(obj.getType().getClassDef());
        compiletimeObjects.computeIfAbsent(allocator, k -> new ArrayList<>())
            .add(new CompiletimeObjectInit(obj, targetVar));
    }

    private void emitCompiletimeObjectAllocs() {
        if (compiletimeObjects.isEmpty()) {
            return;
        }

        List<ImStmt> objectInits = new ArrayList<>();

        for (Map.Entry<Object, List<CompiletimeObjectInit>> entry : compiletimeObjects.entrySet()) {
            List<CompiletimeObjectInit> objs = entry.getValue();
            if (objs.isEmpty()) {
                continue;
            }

            objs.sort(Comparator.comparingInt(o -> o.object.getObjectId()));

            // The ids are unique in the interpreter's id space: the inheritance group of the erased classes on Jass
            // (ProgramState.classKey), which the groups after the generics divide, and one space on Lua.
            CompiletimeObjectInit first = objs.getFirst();
            int finalMax = Math.max(globalState.getMaxReservedId(first.object.getImClass()),
                objs.getLast().object.getObjectId());
            // An expression may have been lowered before a later @compiletime function destroyed
            // its object and reused the slot. Keep the numeric reference but allocate only the survivor.
            for (CompiletimeObjectInit init : objs) {
                if (!translator.isLuaTarget() && init.object.getObjectId() >= translator.jassArraySize()) {
                    throw new CompileError(init.object.getTrace(), "Cannot migrate object id "
                        + init.object.getObjectId() + " with JASS_MAX_ARRAY_SIZE = " + translator.jassArraySize()
                        + ". The highest usable index is " + (translator.jassArraySize() - 1) + ".");
                }
                if (init.object.isDestroyed()) {
                    objectInits.add(assignObject(init, JassIm.ImCast(JassIm.ImIntVal(init.object.getObjectId()),
                        TypesHelper.imInt(), init.object.getType().copy())));
                }
            }
            objs.removeIf(init -> init.object.isDestroyed());
            @Nullable ClassManagementVars erasedGroup = entry.getKey() instanceof ClassManagementVars v ? v : null;
            if (erasedGroup == null) {
                emitLuaObjectAllocs(objs, finalMax, objectInits, first.object.getTrace());
            } else if (objs.isEmpty()) {
                objectInits.add(translator.jassAdvanceObjectIds(first.object.getTrace(),
                    classesOfGroup(erasedGroup), finalMax));
            } else {
                emitJassObjectAllocs(objs, finalMax, erasedGroup, objectInits);
            }
        }

        getCompiletimeStateInitFunction().getBody().addAll(0, objectInits);
    }

    /**
     * Lua has one allocator for every class; its intrinsic empties the free list along with each new maximum, so it
     * is called before the first object even when that one needs no gap.
     */
    private void emitLuaObjectAllocs(List<CompiletimeObjectInit> objs, int finalMax, List<ImStmt> objectInits,
                                     Element trace) {
        int currentMax = 0;
        for (CompiletimeObjectInit init : objs) {
            int desiredId = init.object.getObjectId();
            int targetMax = desiredId - 1;
            if (targetMax > currentMax || init == objs.get(0)) {
                objectInits.add(JassIm.ImFunctionCall(init.object.getTrace(), translator.luaResumeObjectIdsFunc(),
                    JassIm.ImTypeArguments(), JassIm.ImExprs(JassIm.ImIntVal(targetMax)), false, CallType.NORMAL));
            }
            objectInits.add(allocate(init));
            currentMax = desiredId;
        }
        if (finalMax > currentMax) {
            objectInits.add(JassIm.ImFunctionCall(trace, translator.luaResumeObjectIdsFunc(),
                JassIm.ImTypeArguments(), JassIm.ImExprs(JassIm.ImIntVal(finalMax)), false, CallType.NORMAL));
        }
    }

    /**
     * Jass has an allocator per inheritance group of the classes after the generics are eliminated, which make a class
     * of each instantiation of a new-generic class. Those groups divide the group of the erased classes the objects
     * were numbered in, and are known only then, so the replay names the class of each write
     * ({@link ImTranslator#jassSetObjectIdMaxFunc}) and the class elimination writes that group's allocator.
     * <p>
     * Each allocator empties its free list before its first object, and is set to an object's id - 1 before the
     * object unless it already is: the objects come in the order of their ids, so the allocator's highest id is below
     * the object's. With a new-generic class in the erased group, that is tracked for each instantiation, since the
     * generics may put each into a group of its own; instantiations which share a group then write it more often
     * than needed.
     * <p>
     * Each allocator ends at the highest reserved id of the erased group, so the ids of dropped objects and
     * observed ids of destroyed objects are not handed out again, and neither are the ids another instantiation took:
     * a compile-time value may hold any of them. With a new-generic class in the erased group that holds for every
     * class the generics make of it, those without a replayed object and those only the run time allocates included,
     * which only the class elimination knows ({@link ImTranslator#jassAdvanceObjectIds}).
     */
    private void emitJassObjectAllocs(List<CompiletimeObjectInit> objs, int finalMax, ClassManagementVars erasedGroup,
                                      List<ImStmt> objectInits) {
        boolean perInstantiation = groupHasNewGenericClass(erasedGroup);
        Map<Object, Integer> lastId = new LinkedHashMap<>();
        Map<Object, CompiletimeObjectInit> firstObject = new LinkedHashMap<>();
        for (CompiletimeObjectInit init : objs) {
            ImClassType type = init.object.getType();
            Object allocator = perInstantiation
                ? new Instantiation(type.getClassDef(), new GenericTypes(type.getTypeArguments()))
                : SHARED_ERASED_GROUP;
            int desiredId = init.object.getObjectId();
            Integer last = lastId.get(allocator);
            if (last == null) {
                // Ensure replayed allocations are driven by maxIndex and not by stale free-list state.
                objectInits.add(objectIdIntrinsicCall(init, translator.jassClearObjectFreeListFunc()));
                firstObject.put(allocator, init);
                last = 0;
            }
            if (desiredId - 1 > last) {
                objectInits.add(objectIdIntrinsicCall(init, translator.jassSetObjectIdMaxFunc(),
                    JassIm.ImIntVal(desiredId - 1)));
            }
            objectInits.add(allocate(init));
            lastId.put(allocator, desiredId);
        }
        if (perInstantiation) {
            objectInits.add(translator.jassAdvanceObjectIds(objs.get(0).object.getTrace(),
                classesOfGroup(erasedGroup), finalMax));
            return;
        }
        for (Map.Entry<Object, Integer> e : lastId.entrySet()) {
            if (finalMax > e.getValue()) {
                objectInits.add(objectIdIntrinsicCall(firstObject.get(e.getKey()), translator.jassSetObjectIdMaxFunc(),
                    JassIm.ImIntVal(finalMax)));
            }
        }
    }

    /** The classes of the erased group, in the order of the program. */
    private List<ImClass> classesOfGroup(ClassManagementVars erasedGroup) {
        List<ImClass> result = new ArrayList<>();
        for (ImClass c : imProg.getClasses()) {
            if (translator.getClassManagementVarsFor(c) == erasedGroup) {
                result.add(c);
            }
        }
        return result;
    }

    /** The key of the one allocator of an erased group which has no new-generic class. */
    private static final Object SHARED_ERASED_GROUP = new Object();

    /** A class with its type arguments, compared as the specialisation tells instantiations apart. */
    private record Instantiation(ImClass clazz, GenericTypes typeArguments) {
    }

    /** Whether the generics can divide the group: whether a class in it is a new-generic class. */
    private boolean groupHasNewGenericClass(ClassManagementVars erasedGroup) {
        for (ImClass c : imProg.getClasses()) {
            if (!c.getTypeVariables().isEmpty() && translator.getClassManagementVarsFor(c) == erasedGroup) {
                return true;
            }
        }
        return false;
    }

    private ImStmt objectIdIntrinsicCall(CompiletimeObjectInit init, ImFunction intrinsic, ImExpr... values) {
        ImExprs arguments = JassIm.ImExprs(JassIm.ImTypeIdOfClass((ImClassType) init.object.getType().copy()));
        arguments.addAll(Arrays.asList(values));
        return JassIm.ImFunctionCall(init.object.getTrace(), intrinsic, JassIm.ImTypeArguments(), arguments, false,
            CallType.NORMAL);
    }

    private ImStmt allocate(CompiletimeObjectInit init) {
        ImAlloc alloc = JassIm.ImAlloc(init.object.getTrace(), init.object.getType());
        return assignObject(init, alloc);
    }

    private ImStmt assignObject(CompiletimeObjectInit init, ImExpr value) {
        ImSet assign = JassIm.ImSet(init.object.getTrace(), JassIm.ImVarAccess(init.targetVar), value);
        imProg.getGlobalInits().put(init.targetVar, Collections.singletonList(assign));
        return assign;
    }

    private static class CompiletimeObjectInit {
        private final ILconstObject object;
        private final ImVar targetVar;

        private CompiletimeObjectInit(ILconstObject object, ImVar targetVar) {
            this.object = object;
            this.targetVar = targetVar;
        }
    }

    private static class StateReplayLocation {
        private final @Nullable ImFunction target;
        private final Set<ImSet> initializers;

        private StateReplayLocation(@Nullable ImFunction target, Set<ImSet> initializers) {
            this.target = target;
            this.initializers = initializers;
        }
    }

    private static class PackageStateReplay {
        private final ImFunction target;
        private final Set<ImSet> initializers;
        private final ImFunction replay;

        private PackageStateReplay(ImFunction target, Set<ImSet> initializers, ImFunction replay) {
            this.target = target;
            this.initializers = initializers;
            this.replay = replay;
        }
    }

    private ImFunction compiletimeStateInitFunction = null;
    private ImFunction compiletimeScalarStateInitFunction = null;
    private ImFunction compiletimeArrayStateInitFunction = null;
    private final List<PackageStateReplay> packageScalarStateReplays = new ArrayList<>();
    private final List<PackageStateReplay> packageArrayStateReplays = new ArrayList<>();
    private final List<ImFunction> scalarStateSplitTargets = new ArrayList<>();
    private final List<ImFunction> arrayStateSplitTargets = new ArrayList<>();
    private int genericScalarStateInitCounter;
    private int genericArrayStateInitCounter;

    private ImFunction getCompiletimeStateInitFunction() {
        ImFunction res = this.compiletimeStateInitFunction;
        if (res == null) {
            Element trace = imProg.getTrace();
            res = JassIm.ImFunction(trace, "initCompiletimeState", JassIm.ImTypeVars(), JassIm.ImVars(), JassIm.ImVoid(), JassIm.ImVars(), JassIm.ImStmts(), Collections.emptyList());
            imProg.getFunctions().add(res);
            compiletimeStateInitFunction = res;
            ImFunction mainFunc = translator.getMainFunc();
            ImFunction globalInitFunc = translator.getGlobalInitFunc();
            Preconditions.checkNotNull(mainFunc);
            ListIterator<ImStmt> iterator = mainFunc.getBody().listIterator();
            ImFunctionCall call = JassIm.ImFunctionCall(trace, res, JassIm.ImTypeArguments(), JassIm.ImExprs(), true, CallType.NORMAL);
            while (iterator.hasNext()) {
                ImStmt stmt = iterator.next();
                if (stmt instanceof ImFunctionCall fc) {
                    if (fc.getFunc() == globalInitFunc) {
                        // call initCompiletimeState right after globalInitFunc
                        iterator.add(call);
                        return res;
                    }
                }
            }
            iterator.add(call);
        }
        return res;
    }

    // insert at the beginning
    private void addCompiletimeStateInitAlloc(Element trace, ImVar v, ImExpr init) {
        ImSet imSet = JassIm.ImSet(trace, JassIm.ImVarAccess(v), init.copy());
        imProg.getGlobalInits().put(v, Collections.singletonList(imSet));
        getCompiletimeStateInitFunction().getBody().add(0, imSet);
    }

    // insert at the end
    private void addCompiletimeStateInit(ImStmt stmt) {
        getCompiletimeStateInitFunction().getBody().add(stmt);
    }

    private ImFunction getCompiletimeScalarStateInitFunction(StateReplayLocation location) {
        if (location.target == null && compiletimeScalarStateInitFunction != null) {
            return compiletimeScalarStateInitFunction;
        }
        Element trace = imProg.getTrace();
        String name = location.target == null
            ? "initCompiletimeScalarState"
            : "initCompiletimeScalarState_" + genericScalarStateInitCounter++;
        ImFunction result = JassIm.ImFunction(trace, name, JassIm.ImTypeVars(), JassIm.ImVars(),
            JassIm.ImVoid(), JassIm.ImVars(), JassIm.ImStmts(), Collections.emptyList());
        imProg.getFunctions().add(result);
        scalarStateSplitTargets.add(result);
        if (location.target == null) {
            compiletimeScalarStateInitFunction = result;
        } else {
            packageScalarStateReplays.add(new PackageStateReplay(
                location.target, location.initializers, result));
        }
        return result;
    }

    private ImFunction getCompiletimeArrayStateInitFunction(StateReplayLocation location) {
        if (location.target == null && compiletimeArrayStateInitFunction != null) {
            return compiletimeArrayStateInitFunction;
        }
        Element trace = imProg.getTrace();
        String name = location.target == null
            ? "initCompiletimeArrayState"
            : "initCompiletimeArrayState_" + genericArrayStateInitCounter++;
        ImFunction result = JassIm.ImFunction(trace, name, JassIm.ImTypeVars(), JassIm.ImVars(),
            JassIm.ImVoid(), JassIm.ImVars(), JassIm.ImStmts(), Collections.emptyList());
        imProg.getFunctions().add(result);
        arrayStateSplitTargets.add(result);
        if (location.target == null) {
            compiletimeArrayStateInitFunction = result;
        } else {
            packageArrayStateReplays.add(new PackageStateReplay(
                location.target, location.initializers, result));
        }
        return result;
    }

    private void insertCompiletimeScalarStateInitCalls() {
        insertCompiletimeMigratedStateInitCalls(packageScalarStateReplays, compiletimeScalarStateInitFunction);
    }

    private void insertCompiletimeArrayStateInitCalls() {
        insertCompiletimeMigratedStateInitCalls(packageArrayStateReplays, compiletimeArrayStateInitFunction);
    }

    private void insertCompiletimeMigratedStateInitCalls(List<PackageStateReplay> packageStateReplays,
                                                         @Nullable ImFunction mainStateReplay) {
        if (packageStateReplays.isEmpty() && mainStateReplay == null) {
            return;
        }
        ImFunction globalInitFunction = translator.getGlobalInitFunc();
        List<PackageStateReplay> packageReplays = new ArrayList<>(packageStateReplays);
        packageReplays.sort(Comparator
            .comparing((PackageStateReplay replay) -> replay.target.getName())
            .thenComparing(replay -> replay.replay.getName()));
        for (PackageStateReplay packageReplay : packageReplays) {
            if (packageReplay.replay.getBody().isEmpty()) {
                continue;
            }
            int insertionIndex = findLastInitializer(packageReplay.target, packageReplay.initializers);
            if (insertionIndex >= 0) {
                packageReplay.target.getBody().add(
                    insertionIndex + 1, newCompiletimeStateInitCall(packageReplay.replay));
            }
        }

        ImFunction mainReplay = mainStateReplay;
        if (mainReplay != null && !mainReplay.getBody().isEmpty()) {
            ImStmts mainBody = translator.getMainFunc().getBody();
            ImFunction stateInit = compiletimeStateInitFunction;
            if (stateInit != null) {
                for (int i = 0; i < mainBody.size(); i++) {
                    ImStmt stmt = mainBody.get(i);
                    if (stmt instanceof ImFunctionCall imFunctionCall && imFunctionCall.getFunc() == stateInit) {
                        mainBody.add(i + 1, newCompiletimeStateInitCall(mainReplay));
                        return;
                    }
                }
            }
            for (int i = 0; i < mainBody.size(); i++) {
                ImStmt stmt = mainBody.get(i);
                if (stmt instanceof ImFunctionCall imFunctionCall && imFunctionCall.getFunc() == globalInitFunction) {
                    mainBody.add(i + 1, newCompiletimeStateInitCall(mainReplay));
                    return;
                }
            }
            mainBody.add(0, newCompiletimeStateInitCall(mainReplay));
        }
    }

    private int findLastInitializer(ImFunction function, Set<ImSet> modifiedInitializers) {
        if (function == null || function.getBody().isEmpty()) {
            return -1;
        }
        int insertionIndex = -1;
        for (int i = 0; i < function.getBody().size(); i++) {
            if (function.getBody().get(i) instanceof ImSet
                && modifiedInitializers.contains(function.getBody().get(i))) {
                insertionIndex = i;
            }
        }
        return insertionIndex;
    }

    private ImFunctionCall newCompiletimeStateInitCall(ImFunction replayFunction) {
        return JassIm.ImFunctionCall(imProg.getTrace(), replayFunction,
            JassIm.ImTypeArguments(), JassIm.ImExprs(), true, CallType.NORMAL);
    }

    private void emitCompiletimeState() {
        // constantToExpr may materialize object handles as additional globals.
        // Iterate over a snapshot to avoid modifying the collection in-flight.
        Set<ImVar> runtimeScalarWrites = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<RuntimeArrayWrite> runtimeArrayWrites = findRuntimeWrites(runtimeScalarWrites);
        List<ImVar> modifiedScalars = new ArrayList<>(globalState.getModifiedScalars());
        List<ImVar> modifiedArrays = new ArrayList<>(globalState.getModifiedArrays());
        Map<ImVar, Integer> globalOrder = new IdentityHashMap<>();
        for (int i = 0; i < imProg.getGlobals().size(); i++) {
            globalOrder.put(imProg.getGlobals().get(i), i);
        }
        Comparator<ImVar> stableGlobalOrder = Comparator
            .comparingInt((ImVar var) -> globalOrder.getOrDefault(var, Integer.MAX_VALUE))
            .thenComparing(ImVar::getName);
        modifiedScalars.sort(stableGlobalOrder);
        for (ImVar var : modifiedScalars) {
            if (!imProg.getGlobals().contains(var) || var.getType() instanceof ImArrayLikeType
                || !isCompiletimeStateMigrationTarget(var)) {
                continue;
            }
            StateReplayLocation replayLocation = findReplayTarget(var);
            ImFunction replayFunction = getCompiletimeScalarStateInitFunction(replayLocation);
            int stateIndex = 0;
            for (ProgramState.ScalarState state : globalState.getScalarStates(var)) {
                statePath = "state:" + LuaHotReload.variableId(var) + "#" + stateIndex++;
                if (!isPersistableCompiletimeValue(state.getValue())) {
                    String message = "Unsupported compiletime scalar value for " + var.getName()
                        + ": " + state.getValue();
                    if (runtimeScalarWrites.contains(var)) {
                        WLogger.warning(message + "; runtime initialization remains authoritative ("
                            + sourceDiagnostic(var) + ")");
                        continue;
                    }
                    throw new InterpreterException(var.getTrace(), message);
                }
                if (!state.isGeneric()) {
                    replayFunction.getBody().add(JassIm.ImSet(var.getTrace(), JassIm.ImVarAccess(var),
                        constantToExpr(var.getTrace(), state.getValue(), var.getType(), statePath)));
                } else if (state.getTypeArguments().isEmpty()) {
                    throw new InterpreterException(var.getTrace(),
                        "Could not determine the generic specialization for compiletime scalar " + var.getName());
                } else {
                    emitCompiletimeGenericScalarState(replayFunction, var, state);
                }
            }
        }
        modifiedArrays.sort(stableGlobalOrder);
        for (ImVar var : modifiedArrays) {
            if (!imProg.getGlobals().contains(var) || !isCompiletimeStateMigrationTarget(var)) {
                continue;
            }
            if (!(var.getType() instanceof ImArrayLikeType)) {
                continue;
            }
            StateReplayLocation replayLocation = findReplayTarget(var);
            ImFunction replayFunction = getCompiletimeArrayStateInitFunction(replayLocation);
            UnsupportedArrayEntries unsupportedEntries = new UnsupportedArrayEntries();
            int stateIndex = 0;
            for (ProgramState.ArrayState state : globalState.getArrayStates(var)) {
                statePath = "state:" + LuaHotReload.variableId(var) + "#" + stateIndex++;
                if (!state.isGeneric()) {
                    emitCompiletimeArrayEntries(replayFunction, var, state.getValue(),
                        new ArrayList<>(), ((ImArrayLikeType) var.getType()).getEntryType(), runtimeArrayWrites,
                        state.getModifiedIndexes(), unsupportedEntries);
                } else if (state.getTypeArguments().isEmpty()) {
                    throw new InterpreterException(var.getTrace(),
                        "Could not determine the generic specialization for compiletime array " + var.getName());
                } else {
                    emitCompiletimeGenericArrayState(replayFunction, var, state,
                        ((ImArrayLikeType) var.getType()).getEntryType(), runtimeArrayWrites, unsupportedEntries);
                }
            }
            if (!unsupportedEntries.isEmpty()) {
                WLogger.warning("Compiletime array '" + var.getName() + "' contains "
                    + unsupportedEntries.count + " unsupported compiletime entries"
                    + " (first at index " + unsupportedEntries.firstIndexes
                    + ", value type " + unsupportedEntries.firstValueType + "); "
                    + "runtime initialization remains authoritative (" + sourceDiagnostic(var) + ")");
            }
        }
    }

    private boolean isCompiletimeStateMigrationTarget(ImVar var) {
        // Compiletime state is deliberately opt-in per global. This keeps
        // compiletime-only scratch values and incidental writes out of runtime init.
        return var.getTrace() instanceof GlobalVarDef
            && ((GlobalVarDef) var.getTrace()).hasAnnotation("@compiletime");
    }

    private String sourceDiagnostic(ImVar var) {
        return var.getTrace().attrSource().printShort();
    }

    private StateReplayLocation findReplayTarget(ImVar var) {
        List<ImSet> initializers = imProg.getGlobalInits().getOrDefault(var, Collections.emptyList());
        if (initializers.isEmpty()) {
            return new StateReplayLocation(null, Collections.emptySet());
        }
        List<ImFunction> candidates = new ArrayList<>();
        candidates.add(translator.getGlobalInitFunc());
        candidates.addAll(translator.initFuncMap.values());
        for (ImFunction candidate : candidates) {
            Set<ImSet> matching = Collections.newSetFromMap(new IdentityHashMap<>());
            for (ImSet initializer : initializers) {
                for (ImStmt statement : candidate.getBody()) {
                    if (statement == initializer) {
                        matching.add(initializer);
                        break;
                    }
                }
            }
            if (!matching.isEmpty()) {
                if (candidate != translator.getGlobalInitFunc()) {
                    return new StateReplayLocation(candidate, matching);
                }
                return new StateReplayLocation(null, Collections.emptySet());
            }
        }
        return new StateReplayLocation(null, Collections.emptySet());
    }

    private void emitCompiletimeGenericScalarState(ImFunction replayFunction, ImVar var,
                                                    ProgramState.ScalarState state) {
        List<ImTypeVar> typeVars = new ArrayList<>();
        for (int i = 0; i < state.getTypeArguments().size(); i++) {
            typeVars.add(JassIm.ImTypeVar("T" + i));
        }
        ImFunction replay = JassIm.ImFunction(var.getTrace(),
            "initCompiletimeScalarState_" + genericScalarStateInitCounter++,
            JassIm.ImTypeVars(typeVars), JassIm.ImVars(), JassIm.ImVoid(), JassIm.ImVars(),
            JassIm.ImStmts(JassIm.ImSet(var.getTrace(), JassIm.ImVarAccess(var),
                constantToExpr(var.getTrace(), state.getValue(), var.getType(), statePath))), Collections.emptyList());
        imProg.getFunctions().add(replay);
        scalarStateSplitTargets.add(replay);
        replayFunction.getBody().add(JassIm.ImFunctionCall(
            var.getTrace(), replay, JassIm.ImTypeArguments(state.getTypeArguments()), JassIm.ImExprs(), true, CallType.NORMAL));
    }

    private void emitCompiletimeGenericArrayState(ImFunction replayFunction, ImVar var,
                                                   ProgramState.ArrayState state, ImType entryType,
                                                  Set<RuntimeArrayWrite> runtimeArrayWrites,
                                                  UnsupportedArrayEntries unsupportedEntries) {
        List<ImTypeVar> typeVars = new ArrayList<>();
        for (int i = 0; i < state.getTypeArguments().size(); i++) {
            typeVars.add(JassIm.ImTypeVar("T" + i));
        }
        ImFunction replay = JassIm.ImFunction(var.getTrace(),
            "initCompiletimeArrayState_" + genericArrayStateInitCounter++,
            JassIm.ImTypeVars(typeVars), JassIm.ImVars(), JassIm.ImVoid(), JassIm.ImVars(),
            JassIm.ImStmts(), Collections.emptyList());
        imProg.getFunctions().add(replay);
        arrayStateSplitTargets.add(replay);
        emitCompiletimeArrayEntries(replay, var, state.getValue(), new ArrayList<>(), entryType,
            runtimeArrayWrites, state.getModifiedIndexes(), unsupportedEntries);
        if (!replay.getBody().isEmpty()) {
            replayFunction.getBody().add(JassIm.ImFunctionCall(
                var.getTrace(), replay, JassIm.ImTypeArguments(state.getTypeArguments()), JassIm.ImExprs(), true, CallType.NORMAL));
        }
    }

    private void emitCompiletimeArrayEntries(ImFunction target, ImVar var, ILconstArray values, List<Integer> indexes,
                                             ImType entryType, Set<RuntimeArrayWrite> runtimeArrayWrites,
                                             Set<List<Integer>> modifiedIndexes,
                                             UnsupportedArrayEntries unsupportedEntries) {
        for (it.unimi.dsi.fastutil.ints.Int2ObjectMap.Entry<ILconst> entry : values.entries()) {
            List<Integer> nextIndexes = new ArrayList<>(indexes);
            nextIndexes.add(entry.getIntKey());
            if (entry.getValue() instanceof ILconstArray && entryType instanceof ImArrayLikeType imArrayLikeType) {
                emitCompiletimeArrayEntries(target, var, (ILconstArray) entry.getValue(), nextIndexes,
                    imArrayLikeType.getEntryType(), runtimeArrayWrites, modifiedIndexes,
                    unsupportedEntries);
            } else if (!modifiedIndexes.contains(nextIndexes)) {
                continue;
            } else if (isPersistableCompiletimeValue(entry.getValue())) {
                if (!translator.isLuaTarget() && var.getType() instanceof ImArrayType
                    && entry.getIntKey() >= translator.jassArraySize()) {
                    throw new CompileError(var.getTrace(), "Cannot migrate array " + var.getName()
                        + nextIndexes + " with JASS_MAX_ARRAY_SIZE = " + translator.jassArraySize()
                        + ". The highest usable index is " + (translator.jassArraySize() - 1) + ".");
                }
                ImExprs indexExpressions = JassIm.ImExprs();
                for (Integer index : nextIndexes) {
                    indexExpressions.add(JassIm.ImIntVal(index));
                }
                target.getBody().add(JassIm.ImSet(var.getTrace(),
                    JassIm.ImVarArrayAccess(var.getTrace(), var, indexExpressions),
                    constantToExpr(var.getTrace(), entry.getValue(), entryType, statePath + nextIndexes)));
            } else {
                String message = "Unsupported compiletime array entry at index " + entry.getIntKey()
                    + " (" + entry.getValue() + ")";
                List<ImExpr> indexExpressions = nextIndexes.stream()
                    .map(JassIm::ImIntVal)
                    .collect(Collectors.toList());
                RuntimeArrayWrite runtimeWrite = runtimeArrayWrite(var, indexExpressions);
                if (runtimeWrite != null && runtimeArrayWrites.stream().anyMatch(runtimeWrite::matches)) {
                    unsupportedEntries.add(nextIndexes, entry.getValue());
                } else {
                    throw new InterpreterException(var.getTrace(), message);
                }
            }
        }
    }

    private static final class UnsupportedArrayEntries {
        private int count;
        private List<Integer> firstIndexes;
        private String firstValueType;

        private void add(List<Integer> indexes, ILconst value) {
            count++;
            if (firstIndexes == null) {
                firstIndexes = new ArrayList<>(indexes);
                firstValueType = value.getClass().getSimpleName();
            }
        }

        private boolean isEmpty() {
            return count == 0;
        }
    }

    private Set<RuntimeArrayWrite> findRuntimeWrites(Set<ImVar> runtimeScalarWrites) {
        Set<RuntimeArrayWrite> runtimeArrayWrites = new HashSet<>();
        Set<ImFunction> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<ImFunction> pending = new ArrayDeque<>(translator.initFuncMap.values());
        pending.add(translator.getMainFunc());
        while (!pending.isEmpty()) {
            ImFunction function = pending.removeFirst();
            if (!visited.add(function)) {
                continue;
            }
            function.accept(new ImFunction.DefaultVisitor() {
                @Override
                public void visit(ImSet set) {
                    super.visit(set);
                    if (set.getLeft() instanceof ImVarAccess) {
                        runtimeScalarWrites.add(((ImVarAccess) set.getLeft()).getVar());
                    } else if (set.getLeft() instanceof ImVarArrayAccess) {
                        ImVarArrayAccess access = (ImVarArrayAccess) set.getLeft();
                        List<Integer> indexes = new ArrayList<>();
                        for (ImExpr index : access.getIndexes()) {
                            indexes.add(index instanceof ImIntVal imIntVal ? imIntVal.getValI() : null);
                        }
                        runtimeArrayWrites.add(new RuntimeArrayWrite(access.getVar(), indexes));
                    }
                }
            });
            pending.addAll(UsedFunctions.calculate(function));
        }
        return runtimeArrayWrites;
    }

    private static final class RuntimeArrayWrite {
        private final ImVar var;
        private final List<Integer> indexes;

        private RuntimeArrayWrite(ImVar var, List<Integer> indexes) {
            this.var = var;
            this.indexes = new ArrayList<>(indexes);
        }

        private boolean matches(RuntimeArrayWrite other) {
            if (var != other.var || indexes.size() != other.indexes.size()) {
                return false;
            }
            for (int i = 0; i < indexes.size(); i++) {
                Integer expected = indexes.get(i);
                Integer actual = other.indexes.get(i);
                if (expected != null && actual != null && !expected.equals(actual)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof RuntimeArrayWrite that)) return false;
            return var == that.var && indexes.equals(that.indexes);
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(var) + indexes.hashCode();
        }
    }

    private static RuntimeArrayWrite runtimeArrayWrite(ImVar var, List<ImExpr> indexes) {
        List<Integer> constantIndexes = new ArrayList<>();
        for (ImExpr index : indexes) {
            constantIndexes.add(index instanceof ImIntVal imIntVal ? imIntVal.getValI() : null);
        }
        return new RuntimeArrayWrite(var, constantIndexes);
    }

    private boolean isPersistableCompiletimeValue(ILconst value) {
        if (value instanceof ILconstBool || value instanceof ILconstInt || value instanceof ILconstReal
            || value instanceof ILconstString || value instanceof ILconstNull || value instanceof ILconstObject) {
            return true;
        }
        if (value instanceof ILconstTuple iLconstTuple) {
            for (ILconst element : iLconstTuple.values()) {
                if (!isPersistableCompiletimeValue(element)) return false;
            }
            return true;
        }
        if (value instanceof IlConstHandle ilConstHandle) {
            Object obj = ilConstHandle.getObj();
            return obj instanceof HashtableProvider.WurstHashtable || obj instanceof GamecacheProvider.Cache;
        }
        return false;
    }

    private ImExpr gameCacheKey(Element trace, ILconstString key, String path) {
        ILconstInt id = key.objectId();
        if (id == null) {
            return JassIm.ImStringVal(literalText(key, trace));
        }
        ImExpr ref = constantToExpr(trace, id, TypesHelper.imInt(), path);
        return JassIm.ImFunctionCall(trace, findNative("I2S", trace.attrErrorPos()), JassIm.ImTypeArguments(),
            JassIm.ImExprs(ref), false, CallType.NORMAL);
    }

    /** The pre-1.24 library implements tables on gamecache. Replay only the final typed slots. */
    private ImExpr constantToExprGameCache(Element trace, ImVar global, String path, GamecacheProvider.Cache cache) {
        WPos pos = trace.attrErrorPos();
        delayedActions.add(() -> {
            for (var entry : cache.entries()) {
                String nativeName = switch (entry.value()) {
                    case ILconstInt ignored -> "StoreInteger";
                    case ILconstReal ignored -> "StoreReal";
                    case ILconstBool ignored -> "StoreBoolean";
                    case ILconstString ignored -> "StoreString";
                    case ILconstNull ignored -> "StoreString";
                    default -> throw new CompileError(pos, "Cannot migrate gamecache entry of type "
                        + entry.value().getClass().getSimpleName());
                };
                String mission = literalText(entry.mission(), trace);
                String key = literalText(entry.key(), trace);
                String slot = path + "/" + nativeName + "/" + mission.length() + ":" + mission + "/" + key;
                ImExpr value = constantToExpr(trace, entry.value(),
                    entry.value() instanceof ILconstNull ? TypesHelper.imString() : null, slot);
                addCompiletimeStateInit(JassIm.ImFunctionCall(trace, findNative(nativeName, pos),
                    JassIm.ImTypeArguments(), JassIm.ImExprs(JassIm.ImVarAccess(global),
                        gameCacheKey(trace, entry.mission(), slot + "/mission"),
                        gameCacheKey(trace, entry.key(), slot + "/key"), value), false, CallType.NORMAL));
            }
        });
        return JassIm.ImFunctionCall(trace, findNative("InitGameCache", pos), JassIm.ImTypeArguments(),
            JassIm.ImExprs(JassIm.ImStringVal(literalText(cache.name(), trace))), false, CallType.NORMAL);
    }

    private final Map<String, ImFunction> nativeCache = new HashMap<>();

    /**
     * Stores a hashtable value in a compiletime expression
     * by generating the respective native calls
     */
    private ImExpr constantToExprHashtable(Element trace, ImVar htVar, String path, HashtableProvider.WurstHashtable map) {
        WPos errorPos = trace.attrErrorPos();
        // we have to collect all values after all compiletime functions have run, so use delayedActions
        delayedActions.add(() -> {
            ImFunction saveInteger = null;
            ImFunction saveReal = null;
            ImFunction saveStr = null;
            ImFunction saveBoolean = null;
            List<HashtableProvider.WurstHashtable.Entry> entries = map.entries();
            List<ImStmt> batch = new ArrayList<>(entries.size());
            for (HashtableProvider.WurstHashtable.Entry entry : entries) {
                String slot = path + "[" + entry.parentKey().getVal() + "," + entry.childKey().getVal() + "]";
                Object v = entry.value();
                // Each value type has its own slot even for the same pair of numbers.
                String keyPath = slot + "/" + v.getClass().getSimpleName();
                ImExpr parent = constantToExpr(trace, entry.parentKey(), TypesHelper.imInt(), keyPath + "/parent");
                ImExpr child = constantToExpr(trace, entry.childKey(), TypesHelper.imInt(), keyPath + "/child");
                if (v instanceof ILconstInt iv) {
                    if (saveInteger == null) {
                        saveInteger = findNative("SaveInteger", errorPos);
                    }
                    ImExpr saved = constantToExpr(trace, iv, TypesHelper.imInt(), slot);
                    batch.add(JassIm.ImFunctionCall(trace, saveInteger, JassIm.ImTypeArguments(), JassIm.ImExprs(
                            JassIm.ImVarAccess(htVar),
                            parent,
                            child,
                            saved
                    ), false, CallType.NORMAL));
                } else if (v instanceof ILconstReal iv) {
                    if (saveReal == null) {
                        saveReal = findNative("SaveReal", errorPos);
                    }
                    batch.add(JassIm.ImFunctionCall(trace, saveReal, JassIm.ImTypeArguments(), JassIm.ImExprs(
                            JassIm.ImVarAccess(htVar),
                            parent,
                            child,
                            JassIm.ImRealVal(realLiteral(trace, iv.getVal()))
                    ), false, CallType.NORMAL));
                } else if (v instanceof ILconstString || v instanceof ILconstNull) {
                    if (saveStr == null) {
                        saveStr = findNative("SaveStr", errorPos);
                    }
                    batch.add(JassIm.ImFunctionCall(trace, saveStr, JassIm.ImTypeArguments(), JassIm.ImExprs(
                            JassIm.ImVarAccess(htVar),
                            parent,
                            child,
                            constantToExpr(trace, (ILconst) v, TypesHelper.imString(), slot)
                    ), false, CallType.NORMAL));
                } else if (v instanceof ILconstBool iv) {
                    if (saveBoolean == null) {
                        saveBoolean = findNative("SaveBoolean", errorPos);
                    }
                    batch.add(JassIm.ImFunctionCall(trace, saveBoolean, JassIm.ImTypeArguments(), JassIm.ImExprs(
                        JassIm.ImVarAccess(htVar),
                        parent,
                        child,
                        JassIm.ImBoolVal(iv.getVal())
                    ), false, CallType.NORMAL));
                } else {
                    throw new CompileError(errorPos, "Unsupported value stored in HashMap: " + v + " // " + v.getClass().getSimpleName());
                }
            }
            if (map.isDestroyed()) {
                // FlushParentHashtable destroyed it at compile time, so it is destroyed when the map starts too
                batch.add(JassIm.ImFunctionCall(trace, findNative("FlushParentHashtable", errorPos), JassIm.ImTypeArguments(),
                    JassIm.ImExprs(JassIm.ImVarAccess(htVar)), false, CallType.NORMAL));
            }
            if (!batch.isEmpty()) {
                getCompiletimeStateInitFunction().getBody().addAll(batch);
            }
        });

        // we already return the expr and fill out stmts in delayedActions (see above)
        ImFunction initHashtable = findNative("InitHashtable", errorPos);
        return JassIm.ImFunctionCall(trace, initHashtable, JassIm.ImTypeArguments(), JassIm.ImExprs(), false, CallType.NORMAL);
    }

    @NotNull
    private ImFunction findNative(String funcName, WPos trace) {
        ImFunction cached = nativeCache.get(funcName);
        if (cached != null) {
            return cached;
        }
        for (ImFunction func : imProg.getFunctions()) {
            if (func.isNative() && func.getName().equals(funcName)) {
                nativeCache.put(funcName, func);
                return func;
            }
        }
        throw new CompileError(trace, "Could not find native '" + funcName + "'");
    }


    private void executeCompiletimeFunction(ImFunction f) {
        if (functionFlag.matches(f)) {
            long t0 = System.nanoTime();
            try {
                if (!f.getBody().isEmpty()) {
                    interpreter.getGlobalState().setLastStatement(f.getBody().get(0));
                }
                WLogger.trace(() -> "running " + functionFlag + " function " + f.getName());
                interpreter.runVoidFunc(f, null);
            } catch (TestSuccessException e) {
                // testSuccess() ended the function early
            } catch (TestFailException e) {
                failTests.put(f, Pair.create(interpreter.getLastStatement(), e.toString()));
            } catch (CancellationException e) {
                throw e;
            } catch (Throwable e) {
                failTests.put(f, Pair.create(interpreter.getLastStatement(), e.toString()));
                throw e;
            } finally {
                compiletimeFunctionNanos.merge(f.getName(), System.nanoTime() - t0, Long::sum);
            }
        }
    }


    public Map<ImFunction, Pair<de.peeeq.wurstscript.jassIm.Element, String>> getFailTests() {
        return failTests;
    }


    public boolean isInjectObjects() {
        return injectObjects;
    }


    public void setInjectObjects(boolean injectObjects) {
        this.injectObjects = injectObjects;
    }


    public void setOutputStream(PrintStream printStream) {
        interpreter.getGlobalState().setOutStream(printStream);
    }

    /**
     * Releases any resources held by the interpreter or global state (such as open SQLite connections and statements)
     * created during compiletime function execution.
     */
    @Override
    public void close() {
        if (interpreter != null) {
            interpreter.close();
        } else if (globalState != null) {
            globalState.close();
        }
    }

}
