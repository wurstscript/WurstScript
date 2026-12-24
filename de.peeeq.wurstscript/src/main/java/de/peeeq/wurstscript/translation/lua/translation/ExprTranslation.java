package de.peeeq.wurstscript.translation.lua.translation;

import de.peeeq.wurstscript.WurstOperator;
import de.peeeq.wurstscript.ast.FuncDef;
import de.peeeq.wurstscript.ast.WPackage;
import de.peeeq.wurstscript.attributes.CompileError;
import de.peeeq.wurstscript.jassIm.*;
import de.peeeq.wurstscript.luaAst.*;
import de.peeeq.wurstscript.translation.imtranslation.LuaStaleDestroy;
import de.peeeq.wurstscript.translation.imtranslation.EliminateLocalTypes;
import de.peeeq.wurstscript.translation.imtranslation.ImTranslator;
import de.peeeq.wurstscript.translation.imtranslation.LuaHashtable;
import de.peeeq.wurstscript.translation.imtranslation.LuaKeyedMap;
import de.peeeq.wurstscript.translation.imtranslation.LuaMethodCallLowering;
import de.peeeq.wurstscript.translation.imtranslation.LuaMultipleResults;
import de.peeeq.wurstscript.translation.imtranslation.LuaNativeLowering;
import de.peeeq.wurstscript.translation.imtranslation.LuaOldGenericsCasts;
import de.peeeq.wurstscript.translation.imtranslation.StackTraceInjector2;
import de.peeeq.wurstscript.types.TypesHelper;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public class ExprTranslation {

    public static final String TYPE_ID = "__typeId__";
    public static final String WURST_SUPERTYPES = "__wurst_supertypes";
    /** The class name on a class table, which the error of a stale destroy reports. */
    public static final String WURST_CLASS_NAME = "__wurst_className";
    static final String WURST_ABORT_THREAD_SENTINEL = "__wurst_abort_thread";
    private static final Set<String> LUA_HANDLE_TO_INDEX = Set.of(
        "widgetToIndex", "unitToIndex", "destructableToIndex", "itemToIndex", "abilityToIndex",
        "forceToIndex", "groupToIndex", "triggerToIndex", "triggeractionToIndex", "triggerconditionToIndex",
        "timerToIndex", "locationToIndex", "regionToIndex", "rectToIndex", "soundToIndex",
        "effectToIndex", "dialogToIndex", "buttonToIndex", "questToIndex", "questitemToIndex",
        "leaderboardToIndex", "multiboardToIndex", "trackableToIndex", "lightningToIndex",
        "ubersplatToIndex", "framehandleToIndex", "oskeytypeToIndex"
    );
    private static final Set<String> LUA_HANDLE_FROM_INDEX = Set.of(
        "widgetFromIndex", "unitFromIndex", "destructableFromIndex", "itemFromIndex", "abilityFromIndex",
        "forceFromIndex", "groupFromIndex", "triggerFromIndex", "triggeractionFromIndex", "triggerconditionFromIndex",
        "timerFromIndex", "locationFromIndex", "regionFromIndex", "rectFromIndex", "soundFromIndex",
        "effectFromIndex", "dialogFromIndex", "buttonFromIndex", "questFromIndex", "questitemFromIndex",
        "leaderboardFromIndex", "multiboardFromIndex", "trackableFromIndex", "lightningFromIndex",
        "ubersplatFromIndex", "framehandleFromIndex", "oskeytypeFromIndex"
    );

    public static LuaExpr translate(ImAlloc e, LuaTranslator tr) {
        ImClass c = e.getClazz().getClassDef();
        LuaVariable classVar = tr.luaClassVar.getFor(c);
        if (tr.allocatesOnly(c)) {
            return LuaAst.LuaExprFunctionCall(tr.objectAlloc(),
                LuaAst.LuaExprlist(LuaAst.LuaExprVarAccess(classVar)));
        }
        return LuaAst.LuaExprFunctionCall(tr.luaClassAllocator.getFor(c), LuaAst.LuaExprlist());
    }

    public static LuaExpr translate(ImBoolVal e, LuaTranslator tr) {
        return LuaAst.LuaExprBoolVal(e.getValB());
    }

    public static LuaExpr translate(ImDealloc e, LuaTranslator tr) {
        return LuaAst.LuaExprFunctionCall(tr.deallocFor(e.getClazz().getClassDef()),
            LuaAst.LuaExprlist(e.getObj().translateToLua(tr)));
    }

    public static LuaExpr translate(ImFuncRef e, LuaTranslator tr) {
        if (LuaReflection.isReflectionNative(e.getFunc())) {
            // It has no definition (LuaReflection), as on Jass, where the class elimination replaces only its calls.
            throw new CompileError(e.attrTrace().attrSource(),
                "Lua backend: " + e.getFunc().getName() + " can only be called, not used as a function reference.");
        }
        return LuaAst.LuaExprFuncRef(tr.callbackAdapterFor(e.getFunc()));
    }

    static String callErrorFunc(LuaTranslator tr, String msg) {
        return callErrorFunc(tr, msg, "<lua error>");
    }

    static String callErrorFunc(LuaTranslator tr, String msg, String stackPos) {
        LuaFunction ef = tr.getErrorFunc();
        if (ef != null) {
            if (ef.getParams().size() == 2) {
                return ef.getName() + "(" + msg + ", \"" + stackPos + "\")";
            }
            return ef.getName() + "(" + msg + ")";
        }
        return "BJDebugMsg(" + msg + ")";
    }

    public static LuaExpr translate(ImFunctionCall e, LuaTranslator tr) {
        if (LuaStaleDestroy.NATIVE_CHECK.equals(e.getFunc().getName()) && e.getFunc().isNative()) {
            return staleDestroyCheck(e, tr);
        }
        // String concatenation is lowered to imTr.stringConcatFunc at the IM level
        // (see EliminateLocalTypes). It is a plain, portable, uniquely-named IM
        // function now (see LuaEnsureFunctions), so it needs no special-casing
        // here - the generic function-call translation below handles it, the same
        // way it handles any other Wurst-internal function.
        if (LuaReflection.isReflectionNative(e.getFunc())) {
            LuaReflection reflection = tr.reflection();
            if (reflection == null) {
                throw new IllegalStateException("A call of " + e.getFunc().getName()
                    + " was not seen before the translation: " + e);
            }
            return reflection.translateCall(e);
        }
        String tcFunc = LuaTranslator.getTypeCastingFunctionName(e.getFunc());
        if (tcFunc != null && !e.getArguments().isEmpty()) {
            LuaExpr arg = e.getArguments().get(0).translateToLua(tr);
            ImType argumentType = e.getArguments().get(0).attrTyp();
            ImType resultType = e.attrTyp();
            if (argumentType instanceof ImClassType && TypesHelper.isIntType(resultType)) {
                return classToIndex(arg);
            } else if (TypesHelper.isIntType(argumentType) && resultType instanceof ImClassType) {
                return classFromIndex(arg, tr);
            } else if (tcFunc.equals("objectToIndex")) {
                return LuaAst.LuaExprFunctionCall(tr.toIndexFunction, LuaAst.LuaExprlist(arg));
            } else if (tcFunc.equals("stringToIndex")) {
                return LuaAst.LuaExprFunctionCall(tr.stringToIndexFunction, LuaAst.LuaExprlist(arg));
            } else if (tcFunc.equals("stringFromIndex")) {
                return LuaAst.LuaExprFunctionCall(tr.stringFromIndexFunction, LuaAst.LuaExprlist(arg));
            } else if (LUA_HANDLE_TO_INDEX.contains(tcFunc)) {
                return LuaAst.LuaExprFunctionCall(tr.toIndexFunction, LuaAst.LuaExprlist(arg));
            } else if (isObjectFromIndexName(tcFunc)) {
                return LuaAst.LuaExprFunctionCall(tr.fromIndexFunction, LuaAst.LuaExprlist(arg));
            }
        }

        // Use the immutable ImFunction name rather than f.getName(), because f is a cached
        // LuaFunction object shared across all call sites of this native. The setName() calls
        // below mutate it, so f.getName() changes after the first translation and can no longer
        // be relied upon for sentinel checks.
        String imFuncName = e.getFunc().getName();
        String unaryIntrinsic = unaryIntrinsicName(e.getFunc(), tr);
        if (unaryIntrinsic != null && e.getArguments().size() == 1) {
            LuaExprlist argument = LuaAst.LuaExprlist(e.getArguments().get(0).translateToLua(tr));
            int dot = unaryIntrinsic.indexOf('.');
            if (dot < 0) {
                return LuaAst.LuaExprFunctionCallByName(unaryIntrinsic, argument);
            }
            // A library function: a field of the library table, which is a plain identifier.
            return LuaAst.LuaExprFunctionCallE(LuaAst.LuaExprFieldAccess(
                LuaAst.LuaExprVarAccess(tr.luaLibrary(unaryIntrinsic.substring(0, dot))),
                unaryIntrinsic.substring(dot + 1)), argument);
        }
        if (e.getFunc() == tr.imTr.luaRawOrEmptyFunc && e.getArguments().size() == 1) {
            ImExpr operand = e.getArguments().get(0);
            LuaExpr translated = operand.translateToLua(tr);
            // The guard was placed before inlining; the operand it finally holds may be one that
            // cannot be nil (a literal, I2S, a concatenation), which then needs no guard.
            if (LuaNativeLowering.neverNil(operand, tr.imTr)) {
                return translated;
            }
            return LuaAst.LuaExprBinary(translated, LuaAst.LuaOpOr(), LuaAst.LuaExprStringVal(""));
        }
        if (e.getFunc() == tr.imTr.luaRawR2IFunc && e.getArguments().size() == 1) {
            LuaExpr x = e.getArguments().get(0).translateToLua(tr);
            // The expression reads x three times, so only a variable or a literal is printed in place.
            // Anything else calls the emitted function, which has the same body.
            if (x instanceof LuaExprVarAccess || x instanceof LuaExprRealVal || x instanceof LuaExprIntVal) {
                return realToInt(x);
            }
            return LuaAst.LuaExprFunctionCall(tr.luaFunc.getFor(e.getFunc()), LuaAst.LuaExprlist(x));
        }
        String keyedRead = LuaKeyedMap.readStubName(tr.imTr, e.getFunc());
        if (keyedRead != null && e.getArguments().size() == 2) {
            return keyedMapRead(keyedRead, e.getArguments().get(0).translateToLua(tr),
                e.getArguments().get(1).translateToLua(tr));
        }
        if (LuaKeyedMap.writeStubName(tr.imTr, e.getFunc()) != null) {
            // A store returns nothing, so it is always a statement of a flat program; see
            // StmtTranslation#translateKeyedMapWrite. Its stub has no definition to call.
            throw new CompileError(e.attrTrace().attrSource(),
                "Lua backend: " + imFuncName + " used as an expression; a keyed-map store must be a statement.");
        }
        if (e.getFunc() == tr.imTr.luaResumeObjectIdsFunc) {
            // Two assignments, so a statement; see StmtTranslation#translateResumeObjectIds.
            throw new CompileError(e.attrTrace().attrSource(),
                "Lua backend: " + imFuncName + " used as an expression; it must be a statement.");
        }
        LuaHashtable.Op hashtableOp = LuaHashtable.op(tr.imTr, e.getFunc());
        if (hashtableOp != null) {
            return LuaHashtableTranslation.expression(e, hashtableOp, tr);
        }
        if (isBackendIntrinsic(e.getFunc(), tr)) {
            if (e.getArguments().size() != 2) {
                throw new CompileError(e.attrTrace().attrSource(),
                    imFuncName + " expects exactly two arguments");
            }
            LuaExpr left = e.getArguments().get(0).translateToLua(tr);
            LuaExpr right = e.getArguments().get(1).translateToLua(tr);
            if (e.getFunc() == tr.imTr.luaRawFloorDivIntFunc) {
                return LuaAst.LuaExprBinary(left, LuaAst.LuaOpFloorDiv(), right);
            }
            if (e.getFunc() == tr.imTr.luaRawFloorModIntFunc) {
                return LuaAst.LuaExprBinary(left, LuaAst.LuaOpMod(), right);
            }
            if (e.getFunc() == tr.imTr.luaRawConcatFunc) {
                return LuaAst.LuaExprBinary(left, LuaAst.LuaOpConcatString(), right);
            }
            return LuaAst.LuaExprFunctionCallByName("math.fmod", LuaAst.LuaExprlist(left, right));
        }
        LuaFunction f = tr.luaFunc.getFor(e.getFunc());
        if ("I2S".equals(imFuncName) && isIntentionalThreadAbortCall(e)) {
            return LuaAst.LuaExprFunctionCallByName("error", LuaAst.LuaExprlist(
                LuaAst.LuaExprStringVal(WURST_ABORT_THREAD_SENTINEL),
                LuaAst.LuaExprIntVal("0")
            ));
        }
        if (ImTranslator.$DEBUG_PRINT.equals(imFuncName)) {
            f.setName("BJDebugMsg");
        } else if ("I2S".equals(imFuncName)) {
            f.setName("tostring");
        }
        return LuaAst.LuaExprFunctionCall(f, tr.translateExprList(e.getArguments()));
    }

    private static boolean isObjectFromIndexName(String typeCastingFunction) {
        return "objectFromIndex".equals(typeCastingFunction) || LUA_HANDLE_FROM_INDEX.contains(typeCastingFunction);
    }

    /**
     * Whether a call of {@code fromIndex}, an old-generics conversion back to a handle, is printed as
     * {@code __wurst_objectFromIndex}. That helper answers nil for nil, for 0 and for every number it
     * never handed out, and indexes its table with the number it is given (Lua reads 3.0 as the key 3),
     * so it needs no int normalisation in front of it: an old-generics slot holds nil or the index the
     * matching toIndex gave.
     */
    public static boolean printsAsObjectFromIndex(FuncDef fromIndex) {
        return fromIndex.attrNearestPackage() instanceof WPackage p && "TypeCasting".equals(p.getName())
            && isObjectFromIndexName(fromIndex.getName());
    }

    /**
     * Compiler-synthesised natives which the backend prints as an operator or a table store instead
     * of a call, so they have no definition. Recognised by node identity: an ordinary function of the
     * same name keeps its definition.
     */
    static boolean isBackendIntrinsic(ImFunction function, LuaTranslator tr) {
        return unaryIntrinsicName(function, tr) != null
            || function == tr.imTr.luaRawFloorDivIntFunc
            || function == tr.imTr.luaRawFmodIntFunc
            || function == tr.imTr.luaRawFloorModIntFunc
            || function == tr.imTr.luaRawConcatFunc
            || function == tr.imTr.luaRawOrEmptyFunc
            || function == tr.imTr.luaResumeObjectIdsFunc
            || LuaKeyedMap.readStubName(tr.imTr, function) != null
            || LuaKeyedMap.writeStubName(tr.imTr, function) != null;
    }

    /**
     * A keyed-map read as the table index its stub stands for. A typed read answers the Wurst
     * default for a missing key; {@code t} and {@code k} are each evaluated once, in that order, as
     * they are as call arguments.
     */
    static LuaExpr keyedMapRead(String stub, LuaExpr table, LuaExpr key) {
        LuaExpr read = LuaAst.LuaExprArrayAccess(table, LuaAst.LuaExprlist(key));
        switch (stub) {
            case LuaKeyedMap.NATIVE_GET_INT:
                return LuaAst.LuaExprBinary(read, LuaAst.LuaOpOr(), LuaAst.LuaExprIntVal("0"));
            case LuaKeyedMap.NATIVE_GET_REAL:
                return LuaAst.LuaExprBinary(read, LuaAst.LuaOpOr(), LuaAst.LuaExprRealVal("0."));
            case LuaKeyedMap.NATIVE_GET_BOOL:
                return LuaAst.LuaExprBinary(read, LuaAst.LuaOpEquals(), LuaAst.LuaExprBoolVal(true));
            case LuaKeyedMap.NATIVE_GET_STR:
                return LuaAst.LuaExprBinary(read, LuaAst.LuaOpOr(), LuaAst.LuaExprStringVal(""));
            case LuaKeyedMap.NATIVE_HAS:
                return LuaAst.LuaExprBinary(read, LuaAst.LuaOpUnequals(), LuaAst.LuaExprNull());
            default:
                return read;
        }
    }

    /**
     * R2I of x without a call inside the 32-bit range: floor division of a float gives an integral
     * float, and {@code | 0} turns it into an integer, which it can because the range was checked; a
     * negative real is truncated as the negated floor of its negation. Both middle values are integers,
     * which Lua counts as true even when they are 0, so {@code and}/{@code or} pick the right branch.
     * Outside the range R2I saturates, in Jass and in the game's Lua alike (measured on the 3.0.0 client: a computed
     * 5000000320 is 2147483647), so the bound is answered in place, and NaN is 0 as in the interpreter.
     */
    static LuaExpr realToInt(LuaExpr x) {
        LuaExpr nonNegative = LuaAst.LuaExprBinary(
            LuaAst.LuaExprBinary(x.copy(), LuaAst.LuaOpGreaterEq(), LuaAst.LuaExprRealVal("0.0")),
            LuaAst.LuaOpAnd(),
            LuaAst.LuaExprBinary(x.copy(), LuaAst.LuaOpLess(), LuaAst.LuaExprRealVal("2147483648.0")));
        LuaExpr negative = LuaAst.LuaExprBinary(
            LuaAst.LuaExprBinary(x.copy(), LuaAst.LuaOpLess(), LuaAst.LuaExprRealVal("0.0")),
            LuaAst.LuaOpAnd(),
            LuaAst.LuaExprBinary(x.copy(), LuaAst.LuaOpGreater(), LuaAst.LuaExprRealVal("-2147483649.0")));
        LuaExpr truncated = floorToInt(x.copy());
        LuaExpr negatedTruncated = LuaAst.LuaExprUnary(LuaAst.LuaOpMinus(),
            floorToInt(LuaAst.LuaExprUnary(LuaAst.LuaOpMinus(), x.copy())));
        LuaExpr saturated = LuaAst.LuaExprBinary(
            LuaAst.LuaExprBinary(LuaAst.LuaExprBinary(x.copy(), LuaAst.LuaOpGreater(), LuaAst.LuaExprRealVal("0.0")),
                LuaAst.LuaOpAnd(), LuaAst.LuaExprIntVal("2147483647")),
            LuaAst.LuaOpOr(),
            LuaAst.LuaExprBinary(
                LuaAst.LuaExprBinary(LuaAst.LuaExprBinary(x.copy(), LuaAst.LuaOpLess(), LuaAst.LuaExprRealVal("0.0")),
                    LuaAst.LuaOpAnd(), LuaAst.LuaExprIntVal("-2147483648")),
                LuaAst.LuaOpOr(), LuaAst.LuaExprIntVal("0")));
        return LuaAst.LuaExprBinary(
            LuaAst.LuaExprBinary(nonNegative, LuaAst.LuaOpAnd(), truncated),
            LuaAst.LuaOpOr(),
            LuaAst.LuaExprBinary(
                LuaAst.LuaExprBinary(negative, LuaAst.LuaOpAnd(), negatedTruncated),
                LuaAst.LuaOpOr(), saturated));
    }

    private static LuaExpr floorToInt(LuaExpr x) {
        return LuaAst.LuaExprBinary(LuaAst.LuaExprBinary(x, LuaAst.LuaOpFloorDiv(), LuaAst.LuaExprIntVal("1")),
            LuaAst.LuaOpBitOr(), LuaAst.LuaExprIntVal("0"));
    }

    /**
     * The Lua builtin a one-argument conversion native is printed as, or null. The ensure helpers
     * call these on every erased-generic read; a wrapper function around each would cost a Lua
     * call on top of the builtin.
     */
    static @org.eclipse.jdt.annotation.Nullable String unaryIntrinsicName(ImFunction function, LuaTranslator tr) {
        if (function == tr.imTr.luaRawToNumberIntFunc || function == tr.imTr.luaRawToNumberRealFunc) {
            return "tonumber";
        }
        if (function == tr.imTr.luaRawToIntegerFunc) {
            return "math.tointeger";
        }
        if (function == tr.imTr.luaRawToStringFunc) {
            return "tostring";
        }
        return null;
    }

    /** {@code classToIndex}: nil is 0, an instance id stays itself; evaluates x once. */
    static LuaExpr classToIndex(LuaExpr x) {
        return LuaAst.LuaExprBinary(x, LuaAst.LuaOpOr(), LuaAst.LuaExprIntVal("0"));
    }

    /** {@code classFromIndex}: 0 is nil. Inline for a variable, else the helper evaluates it once. */
    static LuaExpr classFromIndex(LuaExpr i, LuaTranslator tr) {
        if (!(i instanceof LuaExprVarAccess)) {
            return LuaAst.LuaExprFunctionCall(tr.classFromIndex, LuaAst.LuaExprlist(i));
        }
        return LuaAst.LuaExprBinary(
            LuaAst.LuaExprBinary(
                LuaAst.LuaExprBinary(i, LuaAst.LuaOpUnequals(), LuaAst.LuaExprIntVal("0")),
                LuaAst.LuaOpAnd(), i.copy()),
            LuaAst.LuaOpOr(), LuaAst.LuaExprNull());
    }

    private static boolean isIntentionalThreadAbortCall(ImFunctionCall e) {
        if (e.getArguments().size() != 1) {
            return false;
        }
        ImExpr arg = e.getArguments().get(0);
        if (!(arg instanceof ImOperatorCall op)) {
            return false;
        }
        if (op.getOp() != WurstOperator.DIV_INT) {
            return false;
        }
        if (op.getArguments().size() != 2) {
            return false;
        }
        ImExpr left = op.getArguments().get(0);
        ImExpr right = op.getArguments().get(1);
        return (left instanceof ImIntVal leftInt && leftInt.getValI() == 1)
            && (right instanceof ImIntVal rightInt && rightInt.getValI() == 0);
    }

    public static LuaExpr translate(ImInstanceof e, LuaTranslator tr) {
        return
            LuaAst.LuaExprFunctionCall(tr.instanceOfFunction, LuaAst.LuaExprlist(
                e.getObj().translateToLua(tr),
                LuaAst.LuaExprVarAccess(tr.luaClassVar.getFor(e.getClazz().getClassDef()))));
    }

    public static LuaExpr translate(ImIntVal e, LuaTranslator tr) {
        return LuaAst.LuaExprIntVal("" + e.getValI());
    }

    public static LuaExpr translate(ImMemberAccess e, LuaTranslator tr) {
        LuaExpr res = LuaAst.LuaExprArrayAccess(
            LuaAst.LuaExprVarAccess(tr.fieldStorage(e.getVar())),
            LuaAst.LuaExprlist(e.getReceiver().translateToLua(tr)));
        if (!e.getIndexes().isEmpty()) {
            LuaExprlist indexes = LuaAst.LuaExprlist();
            for (ImExpr index : e.getIndexes()) {
                indexes.add(index.translateToLua(tr));
            }
            res = LuaAst.LuaExprArrayAccess(res, indexes);
        }
        return res;
    }

    public static LuaExpr translate(ImMethodCall e, LuaTranslator tr) {
        ImMethod method = e.getMethod();
        if (LuaMethodCallLowering.canLowerDirectly(method)) {
            LuaExprlist args = LuaAst.LuaExprlist();
            args.add(e.getReceiver().translateToLua(tr));
            for (ImExpr arg : e.getArguments()) {
                args.add(arg.translateToLua(tr));
            }
            return LuaAst.LuaExprFunctionCall(tr.luaFunc.getFor(method.getImplementation()), args);
        }
        LuaExpr receiver = e.getReceiver().translateToLua(tr);
        LuaExprlist args = LuaAst.LuaExprlist(receiver);
        args.addAll(tr.translateExprList(e.getArguments()).removeAll());
        if (isRepeatableRead(receiver)) {
            // Evaluating the receiver twice has no side effect and costs less than a stub call
            // which forwards varargs, so the descriptor lookup can sit at the call site.
            return tr.inlineDispatchCall(method, receiver, args);
        }
        return LuaAst.LuaExprFunctionCall(tr.luaDispatchFunc.getFor(method), args);
    }

    /** A variable, a literal, or a table read / arithmetic built from those: safe and cheap to evaluate twice. */
    private static boolean isRepeatableRead(LuaExpr e) {
        if (e instanceof LuaExprVarAccess || e instanceof LuaExprIntVal) {
            return true;
        }
        if (e instanceof LuaExprArrayAccess access) {
            if (!(access.getLeft() instanceof LuaExprVarAccess)) {
                return false;
            }
            for (LuaExpr index : access.getIndexes()) {
                if (!isRepeatableRead(index)) {
                    return false;
                }
            }
            return true;
        }
        if (e instanceof LuaExprBinary binary) {
            LuaOpBinary op = binary.getOp();
            return (op instanceof LuaOpPlus || op instanceof LuaOpMinus || op instanceof LuaOpMult)
                && isRepeatableRead(binary.getLeftExpr()) && isRepeatableRead(binary.getRight());
        }
        return false;
    }

    public static LuaExpr translate(ImNull e, LuaTranslator tr) {
        return LuaAst.LuaExprNull();
    }

    public static LuaExpr translate(ImOperatorCall e, LuaTranslator tr) {
        if (e.getArguments().size() == 2) {
            ImExpr left = e.getArguments().get(0);
            ImExpr right = e.getArguments().get(1);
            if (e.getOp() == WurstOperator.EQ) {
                return translateEquals(left, right, tr);
            } else if (e.getOp() == WurstOperator.NOTEQ) {
                return LuaAst.LuaExprUnary(LuaAst.LuaOpNot(), translateEquals(left, right, tr));
            }
            if (e.getOp() == WurstOperator.MOD_INT || e.getOp() == WurstOperator.MOD_REAL
                || e.getOp() == WurstOperator.JASS_MOD_INT || e.getOp() == WurstOperator.DIV_INT) {
                // LuaNativeLowering.lowerDivMod rewrites every DIV_INT/MOD_INT/MOD_REAL/JASS_MOD_INT
                // into a call against a portable IM function before the optimizer runs
                // (so it can be inlined/constant-folded there). It should never survive
                // to here - falling through to the default binary-op path below would
                // silently use Lua's floored // and % instead of the truncating/
                // Blizzard.j semantics Jass requires.
                throw new Error("unexpected " + e.getOp() + " in Lua backend - should have been lowered by LuaNativeLowering.lowerDivMod");
            }
            LuaExpr leftExpr = left.translateToLua(tr);
            LuaExpr rightExpr = right.translateToLua(tr);
            LuaOpBinary op = e.getOp().luaTranslateBinary();
            return LuaAst.LuaExprBinary(leftExpr, op, rightExpr);
        } else if (e.getArguments().size() == 1) {
            ImExpr arg = e.getArguments().get(0);
            LuaExpr argT = arg.translateToLua(tr);
            LuaOpUnary op;
            switch (e.getOp()) {
                case NOT:
                    op = LuaAst.LuaOpNot();
                    break;
                case UNARY_MINUS:
                    op = LuaAst.LuaOpMinus();
                    break;
                default:
                    throw new Error("not implemented: unary operator " + e.getOp());
            }
            return LuaAst.LuaExprUnary(op, argT);

        }
        throw new Error("not implemented: " + e);
    }

    static class TupleFunc {
        final ImTupleType tupleType;
        final LuaFunction func;

        public TupleFunc(ImTupleType tupleType, LuaFunction func) {
            this.tupleType = tupleType;
            this.func = func;
        }
    }


    private static LuaFunction getTupleEqualsFunc(ImTupleType t, LuaTranslator tr) {
        Optional<TupleFunc> tfo = Optional.empty();
        for (TupleFunc f : tr.tupleEqualsFuncs) {
            if (f.tupleType.equalsType(t)) {
                tfo = Optional.of(f);
                break;
            }
        }
        TupleFunc tf;
        if (tfo.isPresent()) {
            tf = tfo.get();
        } else {
            LuaVariable t1 = LuaAst.LuaVariable("t1", LuaAst.LuaNoExpr());
            LuaVariable t2 = LuaAst.LuaVariable("t2", LuaAst.LuaNoExpr());
            LuaStatements body = LuaAst.LuaStatements();
            LuaFunction func = LuaAst.LuaFunction(tr.uniqueName("tupleEquals"), LuaAst.LuaParams(t1, t2), body);
            LuaExpr result = LuaAst.LuaExprBoolVal(true);

            for (int i = 0; i < t.getNames().size(); i++) {
                result = conjunction(result, translateEquals(
                    LuaAst.LuaExprArrayAccess(LuaAst.LuaExprVarAccess(t1),
                        LuaAst.LuaExprlist(LuaAst.LuaExprIntVal("" + i))),
                    LuaAst.LuaExprArrayAccess(LuaAst.LuaExprVarAccess(t2),
                        LuaAst.LuaExprlist(LuaAst.LuaExprIntVal("" + i))),
                    t.getTypes().get(i),
                    tr));
            }

            body.add(LuaAst.LuaReturn(result));
            tr.luaModel.add(func);
            tf = new TupleFunc(t, func);
            tr.tupleEqualsFuncs.add(tf);
        }
        return tf.func;
    }


    private static LuaExpr conjunction(LuaExpr left, LuaExpr right) {
        if (left instanceof LuaExprBoolVal luaExprBoolVal && luaExprBoolVal.getValB()) {
            return right;
        } else if (right instanceof LuaExprBoolVal luaExprBoolVal && luaExprBoolVal.getValB()) {
            return left;
        }
        return LuaAst.LuaExprBinary(left, LuaAst.LuaOpAnd(), right);
    }

    private static LuaExpr translateEquals(ImExpr left, ImExpr right, LuaTranslator tr) {
        LuaExpr leftExpr = left.translateToLua(tr);
        LuaExpr rightExpr = right.translateToLua(tr);
        ImType t = left.attrTyp();
        return translateEquals(leftExpr, rightExpr, t, tr);
    }

    /** {@code nil -> 0, 0 -> sentinel, n -> n}; see {@link #translate(ImCast, LuaTranslator)}. */
    private static LuaExpr oldGenericsToInt(LuaExpr x, LuaTranslator tr) {
        if (!(x instanceof LuaExprVarAccess)) {
            // LuaOldGenericsCasts gives every such cast a variable operand; this is a fallback.
            return LuaAst.LuaExprFunctionCall(tr.oldGenericsHelpers().toInt(), LuaAst.LuaExprlist(x));
        }
        // (x == 0 and sentinel or (x or 0))
        return LuaAst.LuaExprBinary(
            LuaAst.LuaExprBinary(
                LuaAst.LuaExprBinary(x, LuaAst.LuaOpEquals(), LuaAst.LuaExprIntVal("0")),
                LuaAst.LuaOpAnd(), LuaAst.LuaExprVarAccess(tr.oldGenericsZero())),
            LuaAst.LuaOpOr(),
            LuaAst.LuaExprBinary(x.copy(), LuaAst.LuaOpOr(), LuaAst.LuaExprIntVal("0")));
    }

    /** {@code 0 -> nil, sentinel -> 0, n -> n}; the inverse of {@link #oldGenericsToInt}. */
    private static LuaExpr oldGenericsFromInt(LuaExpr i, LuaTranslator tr) {
        if (!(i instanceof LuaExprVarAccess)) {
            return LuaAst.LuaExprFunctionCall(tr.oldGenericsHelpers().fromInt(), LuaAst.LuaExprlist(i));
        }
        // (i == sentinel and 0 or (i ~= 0 and i or nil))
        return LuaAst.LuaExprBinary(
            LuaAst.LuaExprBinary(
                LuaAst.LuaExprBinary(i, LuaAst.LuaOpEquals(), LuaAst.LuaExprVarAccess(tr.oldGenericsZero())),
                LuaAst.LuaOpAnd(), LuaAst.LuaExprIntVal("0")),
            LuaAst.LuaOpOr(),
            LuaAst.LuaExprBinary(
                LuaAst.LuaExprBinary(
                    LuaAst.LuaExprBinary(i.copy(), LuaAst.LuaOpUnequals(), LuaAst.LuaExprIntVal("0")),
                    LuaAst.LuaOpAnd(), i.copy()),
                LuaAst.LuaOpOr(), LuaAst.LuaExprNull()));
    }

    private static LuaExpr translateEquals(LuaExpr leftExpr, LuaExpr rightExpr, ImType t, LuaTranslator tr) {
        if (t instanceof ImTupleType tt) {
            LuaFunction ef = getTupleEqualsFunc(tt, tr);
            return LuaAst.LuaExprFunctionCall(ef, LuaAst.LuaExprlist(leftExpr, rightExpr));
        }
        return LuaAst.LuaExprBinary(leftExpr, LuaAst.LuaOpEquals(), rightExpr);
    }

    public static LuaExpr translate(ImRealVal e, LuaTranslator tr) {
        return LuaAst.LuaExprRealVal(e.getValR());
    }

    public static LuaExpr translate(ImStatementExpr e, LuaTranslator tr) {
        // The statement-expr becomes an immediately-invoked closure. An exitwhen
        // that targets a loop OUTSIDE the statement-expr would emit 'break' inside
        // the closure, which is invalid Lua; fail loudly instead of emitting it.
        // (flatten() normally hoists statement-exprs so this should not occur.)
        e.getStatements().accept(new de.peeeq.wurstscript.jassIm.Element.DefaultVisitor() {
            @Override
            public void visit(ImLoop loop) {
                // breaks inside a nested loop are fine; do not descend
            }

            @Override
            public void visit(ImVarargLoop loop) {
                // breaks inside a nested loop are fine; do not descend
            }

            @Override
            public void visit(ImExitwhen exitwhen) {
                throw new de.peeeq.wurstscript.attributes.CompileError(e.attrTrace().attrSource(),
                    "Lua backend: cannot translate a loop exit inside a statement-expression "
                        + "(it would produce a 'break' inside a closure).");
            }
        });
        LuaStatements body = tr.translateStatements(e.getStatements());
        body.add(LuaAst.LuaReturn(e.getExpr().translateToLua(tr)));
        return LuaAst.LuaExprFunctionCallE(
            LuaAst.LuaExprFunctionAbstraction(LuaAst.LuaParams(), body),
            LuaAst.LuaExprlist());
    }

    /** The check of a destroy (LuaStaleDestroy), given its site here, from the call's current trace. */
    private static LuaExpr staleDestroyCheck(ImFunctionCall e, LuaTranslator tr) {
        LuaExpr object = e.getArguments().get(0).translateToLua(tr);
        ImStringVal expected = (ImStringVal) e.getArguments().get(1);
        LuaExprStringVal site = LuaAst.LuaExprStringVal(LuaStaleDestroy.site(e.attrTrace()));
        if (tr.isHotReload()) {
            tr.stackPositions.add(site);
        }
        return LuaAst.LuaExprFunctionCall(tr.luaFunc.getFor(e.getFunc()),
            LuaAst.LuaExprlist(object, LuaAst.LuaExprStringVal(expected.getValS()), site));
    }

    public static LuaExpr translate(ImStringVal e, LuaTranslator tr) {
        LuaExprStringVal result = LuaAst.LuaExprStringVal(e.getValS());
        if (tr.isHotReload() && isStackPosition(e)) {
            tr.stackPositions.add(result);
        }
        return result;
    }

    /** Whether {@code e} is the source position a call passes for -stacktraces (StackTraceInjector2). */
    private static boolean isStackPosition(ImStringVal e) {
        if (!(e.getParent() instanceof ImExprs args)) {
            return false;
        }
        int index = args.indexOf(e);
        List<ImVar> parameters;
        if (args.getParent() instanceof ImFunctionCall call) {
            parameters = call.getFunc().getParameters();
        } else if (args.getParent() instanceof ImMethodCall call && call.getMethod().getImplementation() != null) {
            // The implementation's first parameter is the receiver, which a method call passes apart.
            parameters = call.getMethod().getImplementation().getParameters();
            index++;
        } else {
            return false;
        }
        return index < parameters.size() && StackTraceInjector2.isStackPositionParameter(parameters.get(index));
    }

    /** Only the results of a return are a tuple (StmtTranslation): see {@link LuaMultipleResults}. */
    public static LuaExpr translate(ImTupleExpr e, LuaTranslator tr) {
        throw new CompileError(e.attrTrace().attrSource(),
            "Lua backend: a tuple which is not the results of a return: " + e);
    }

    /** A component of a call's results is the local it was received in. */
    public static LuaExpr translate(ImTupleSelection e, LuaTranslator tr) {
        if (e.getTupleExpr() instanceof ImVarAccess access && LuaMultipleResults.isResultsLocal(access.getVar())) {
            return LuaAst.LuaExprVarAccess(tr.resultVars(access.getVar()).get(e.getTupleIndex()));
        }
        throw new CompileError(e.attrTrace().attrSource(),
            "Lua backend: a tuple selection which is not of a call's results: " + e);
    }

    public static LuaExpr translate(ImTypeIdOfClass e, LuaTranslator tr) {
        int i = tr.getTypeId(e.getClazz().getClassDef());
        return LuaAst.LuaExprIntVal("" + i);
    }

    public static LuaExpr translate(ImTypeIdOfObj e, LuaTranslator tr) {
        return LuaAst.LuaExprFieldAccess(
            LuaAst.LuaExprArrayAccess(LuaAst.LuaExprVarAccess(tr.objectClass),
                LuaAst.LuaExprlist(e.getObj().translateToLua(tr))),
            TYPE_ID);
    }

    public static LuaExpr translate(ImVarAccess e, LuaTranslator tr) {
        if (LuaMultipleResults.isResultsLocal(e.getVar())) {
            throw new CompileError(e.attrTrace().attrSource(),
                "Lua backend: the results of a call read other than by a component: " + e);
        }
        return LuaAst.LuaExprVarAccess(tr.luaVar.getFor(e.getVar()));
    }

    /** Primitive-typed arrays carry their Wurst defaults through metatables, so every read is raw. */
    public static LuaExpr translate(ImVarArrayAccess e, LuaTranslator tr) {
        return translateArrayAccessRaw(e, tr);
    }

    public static LuaExpr translateArrayAccessRaw(ImVarArrayAccess e, LuaTranslator tr) {
        LuaExprlist indexes = LuaAst.LuaExprlist();
        for (ImExpr ie : e.getIndexes()) {
            indexes.add(ie.translateToLua(tr));
        }
        return LuaAst.LuaExprArrayAccess(LuaAst.LuaExprVarAccess(tr.luaVar.getFor(e.getVar())), indexes);
    }

    public static LuaExpr translate(ImGetStackTrace e, LuaTranslator tr) {
        // With instrumentation enabled StackTraceInjector2 has already replaced this expression.
        // Otherwise match Jass: requesting a disabled stacktrace yields an empty string.
        return LuaAst.LuaLiteral("\"\"");
    }

    public static LuaExpr translate(ImCompiletimeExpr imCompiletimeExpr, LuaTranslator tr) {
        throw new Error("not implemented");
    }

    public static LuaExpr translate(ImTypeVarDispatch imTypeVarDispatch, LuaTranslator tr) {
        // Reaching the backend means specialization never supplied a concrete type for this
        // dispatch and the code is reachable, since unreachable functions have been removed by now.
        throw new CompileError(imTypeVarDispatch.attrTrace().attrSource(),
            "Type class dispatch of " + imTypeVarDispatch.getTypeClassFunc().getName()
                + " could not be resolved for the Lua target: the concrete type is not available"
                + " where it is used.");
    }

    /**
     * Casts between {@code int} and an old-generics type parameter ({@code ImAnyType}). Such a value
     * is already an int or nil when it enters generic code, because the call site converts it
     * (handles to their object index, strings, reals and booleans through their TypeCasting
     * functions; class instances are ids). The general object index helpers are for erased
     * new-generics values, which are raw; applied to an int they box it into a wrapper table and an
     * index entry that are never freed, so every distinct key or value a HashMap, HashList or
     * HashSet ever saw stayed in memory.
     *
     * <p>What the boxing also did has to be kept. Null is nil in generic code and 0 as an int, and a
     * class-typed caller uses the result as is, so 0 must come back as nil. An int value 0 is not
     * null in generic code, so it must not become 0: it maps to one reserved sentinel, the smallest
     * Lua integer, which truncates to 0 if it ever reaches a 32-bit native. Every other int passes
     * through unchanged.
     */
    public static LuaExpr translate(ImCast imCast, LuaTranslator tr) {
        if (LuaOldGenericsCasts.isErasedZero(imCast)) {
            return LuaAst.LuaExprVarAccess(tr.oldGenericsZero());
        }
        LuaExpr translated = imCast.getExpr().translateToLua(tr);
        ImType fromType = imCast.getFromType();
        if (TypesHelper.isIntType(imCast.getToType())) {
            if (TypesHelper.isStringType(fromType)) {
                return LuaAst.LuaExprFunctionCall(tr.stringToIndexFunction, LuaAst.LuaExprlist(translated));
            }
            if (fromType instanceof ImClassType) {
                return classToIndex(translated);
            }
            if (fromType instanceof ImAnyType) {
                return oldGenericsToInt(translated, tr);
            }
            return LuaAst.LuaExprFunctionCall(tr.toIndexFunction, LuaAst.LuaExprlist(translated));
        } else if (imCast.getToType() instanceof ImClassType) {
            if (fromType instanceof ImClassType) {
                // Both sides are integer ids (or nil); nothing to normalise.
                return translated;
            }
            return classFromIndex(translated, tr);
        } else if (imCast.getToType() instanceof ImAnyType) {
            if (fromType instanceof ImAnyType) {
                return translated;
            }
            if (EliminateLocalTypes.isIntegerOrLocalInteger(fromType) || fromType instanceof ImClassType) {
                return oldGenericsFromInt(translated, tr);
            }
            return LuaAst.LuaExprFunctionCall(tr.fromIndexFunction, LuaAst.LuaExprlist(translated));
        } else {
            return translated;
        }
    }
}
