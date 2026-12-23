package de.peeeq.wurstscript.translation.imtranslation;

import com.google.common.base.Preconditions;
import de.peeeq.wurstscript.WurstOperator;
import de.peeeq.wurstscript.jassIm.*;
import de.peeeq.wurstscript.translation.imtranslation.purity.Pure;
import de.peeeq.wurstscript.types.WurstTypeBool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static de.peeeq.wurstscript.jassIm.JassIm.*;

/**
 * flattening expressions and statements
 * after flattening there will be no more StatementExprs
 * for expressions there might be a StatementExpr on the top level
 */
public class Flatten {

    // Configuration flag - set this to control parallel execution
    public static boolean USE_PARALLEL_EXECUTION = false;

    // Threshold for parallel execution (only if USE_PARALLEL_EXECUTION is true)
    public static int PARALLEL_THRESHOLD = 10000;

    /*
     * The names of the temporaries the flatten makes. They are the same in every function, as other locals the
     * translation makes are ("temp", "receiver", "cond_result"), and each backend tells apart the locals of one
     * function which share a name (ImToJassTranslator.getUniqueLocalName, LuaTranslator.localName). A number counted
     * across the program made the name depend on every function flattened before, so a temporary added to one
     * function renamed the temporaries of the functions after it, and a hot-reload payload carried them all.
     */
    private static final String TEMP_VAR_NAME = "temp";
    private static final String AND_LEFT_VAR_NAME = "andLeft";
    private static final String TUPLE_TEMP_VAR_NAME = "tuple_temp";

    /**
     * A type class dispatch behaves like a call: only its arguments need flattening. The dispatch
     * itself survives until generic elimination replaces it with a direct call.
     */
    public static Result flatten(ImTypeVarDispatch e, ImTranslator t, ImFunction f) {
        MultiResult r = flattenExprs(t, f, e.getArguments());
        return new Result(r.stmts,
            ImTypeVarDispatch(e.getTrace(), e.getTypeClassFunc(), ImExprs(r.exprs), e.getTypeVariable()));
    }

    public static Result flatten(ImCast imCast, ImTranslator translator, ImFunction f) {
        Result res = imCast.getExpr().flatten(translator, f);
        return new Result(res.stmts, ImCast(res.expr, imCast.getFromType(), imCast.getToType()));
    }

    public static Result flatten(ImTypeIdOfObj e, ImTranslator translator, ImFunction f) {
        Result o = e.getObj().flatten(translator, f);
        return new Result(o.stmts, ImTypeIdOfObj(o.expr, e.getClazz()));
    }

    public static Result flatten(ImTypeIdOfClass e, ImTranslator translator, ImFunction f) {
        e.setParent(null);
        return new Result(e);
    }

    public static Result flatten(ImDealloc d, ImTranslator translator, ImFunction f) {
        Result o = d.getObj().flatten(translator, f);
        return new Result(o.stmts, ImDealloc(d.getTrace(), d.getClazz(), o.expr));
    }

    public static Result flatten(ImInstanceof e, ImTranslator translator, ImFunction f) {
        Result res = e.getObj().flatten(translator, f);
        return new Result(res.stmts, ImInstanceof(res.expr, e.getClazz()));
    }

    public static Result flatten(ImAlloc e, ImTranslator translator, ImFunction f) {
        e.setParent(null);
        return new Result(e);
    }


    public static class Result {

        List<ImStmt> stmts;
        final ImExpr expr;

        public Result(List<ImStmt> stmts, ImExpr expr) {
            Preconditions.checkArgument(expr.getParent() == null, "expression must not have a parent");
            boolean b = true;
            for (int i = 0; i < stmts.size(); i++) {
                ImStmt s = stmts.get(i);
                if (s.getParent() != null) {
                    b = false;
                    break;
                }
            }
            Preconditions.checkArgument(b, "statement must not have a parent");
            this.stmts = stmts;
            this.expr = expr;
        }

        public Result(ImExpr expr) {
            this(Collections.emptyList(), expr);
        }

        public Result(List<ImStmt> stmts) {
            this(stmts, ImHelper.nullExpr());
        }

        public void intoStatements(List<ImStmt> result, ImTranslator t, ImFunction f) {
            result.addAll(stmts);
            exprToStatements(result, expr, t, f);
        }

        public List<ImStmt> getStmts() {
            return stmts;
        }

        public ImExpr getExpr() {
            return expr;
        }

        public void addStmts(List<ImStmt> stmts) {
            if (stmts.isEmpty()) {
                return;
            }
            this.stmts = new ArrayList<>(this.stmts);
            this.stmts.addAll(stmts);
        }
    }

    public static class ResultL extends Result {
        public ResultL(List<ImStmt> stmts, ImLExpr expr) {
            super(stmts, expr);
        }

        public ResultL(ImLExpr expr) {
            super(expr);
        }

        @Override
        public ImLExpr getExpr() {
            return (ImLExpr) super.getExpr();
        }
    }

    public static class MultiResult {

        final List<ImStmt> stmts;
        final List<ImExpr> exprs;

        public MultiResult(List<ImStmt> stmts, List<ImExpr> exprs) {
            this.stmts = stmts;
            this.exprs = exprs;
        }


        public ImExpr expr(int i) {
            return exprs.get(i);
        }

    }

    public static class MultiResultL extends MultiResult {

        public MultiResultL(List<ImStmt> stmts, List<ImLExpr> exprs) {
            // Reuse list directly to avoid extra copy on this hot path.
            //noinspection unchecked,rawtypes
            super(stmts, (List) exprs);
        }

        public ImLExpr expr(int i) {
            return (ImLExpr) super.expr(i);
        }

        public List<ImLExpr> getLExprs() {
            //noinspection unchecked,rawtypes
            return (List) exprs;
        }

    }

    /**
     * Whether evaluating {@code e} itself can stop the thread: an integer division or modulo by a divisor which is not a
     * nonzero constant. A division by zero stops the thread on Jass ({@code I2S(1 div 0)} is the deliberate abort) and
     * raises an error on Lua, so such an operator is evaluated where nothing uses its value. As a statement it is the
     * assignment of its value to a local which nothing reads ({@link #exprToStatements}), and the removals of
     * assignments to unread variables keep an assignment of it to a local: no smaller statement evaluates it.
     */
    public static boolean mayStopTheThread(ImExpr e) {
        if (!(e instanceof ImOperatorCall opCall)) {
            return false;
        }
        WurstOperator op = opCall.getOp();
        if ((op != WurstOperator.DIV_INT && op != WurstOperator.MOD_INT && op != WurstOperator.JASS_MOD_INT)
            || opCall.getArguments().size() < 2) {
            return false;
        }
        ImExpr divisor = opCall.getArguments().get(1);
        return !(divisor instanceof ImIntVal value) || value.getValI() == 0;
    }

    /** These effects have no statement form on both backends, so retain an assignment even if unread. */
    public static boolean requiresDiscardAssignment(ImExpr expr) {
        return expr instanceof ImAlloc || mayStopTheThread(expr);
    }

    /**
     * Puts the effects of evaluating {@code e} into {@code result} as statements: the calls, deallocations and method
     * calls, an and/or whose right side has statements as an if, and an allocation or trapping operator as an
     * assignment. The rest of an expression only produces a value, and it goes.
     */
    private static void exprToStatements(List<ImStmt> result, Element e, ImTranslator t, ImFunction f) {
        if (e instanceof ImFunctionCall imFunctionCall) {
            Result res = flatten(imFunctionCall, t, f);
            result.addAll(res.stmts);
            result.add(res.expr);
        } else if (e instanceof ImDealloc imDealloc) {
            Result res = flatten(imDealloc, t, f);
            result.addAll(res.stmts);
            result.add(res.expr);
        } else if (e instanceof ImMethodCall imMethodCall) {
            Result res = flatten(imMethodCall, t, f);
            result.addAll(res.stmts);
            result.add(res.expr);
        } else if (e instanceof ImStatementExpr e2) {
            flattenStatementsInto(result, e2.getStatements(), t, f);
            exprToStatements(result, e2, t, f);
        } else if (e instanceof ImExpr expr && requiresDiscardAssignment(expr)) {
            // Jass and Lua have no expression statement, so the value goes in a local which nothing reads.
            ImType type = expr.attrTyp();
            de.peeeq.wurstscript.ast.Element trace = expr.attrTrace();
            Result res = expr.flatten(t, f);
            result.addAll(res.stmts);
            ImVar tempVar = JassIm.ImVar(trace, type, TEMP_VAR_NAME, false);
            f.getLocals().add(tempVar);
            result.add(ImSet(trace, ImVarAccess(tempVar), res.expr));
        } else if (e instanceof ImOperatorCall oc &&
            (oc.getOp() == WurstOperator.AND
                || oc.getOp() == WurstOperator.OR)) {
            // short circuiting operators have to be handled in a special way:
            // we translate them to if statements when necessary
            ImStmts rightStmts = JassIm.ImStmts();
            ImExpr right = oc.getArguments().get(1);
            ImExpr left = oc.getArguments().get(0);
            exprToStatements(rightStmts, right, t, f);
            if (rightStmts.isEmpty()) {
                // if no statements for righthand side, then just use left hand side as result
                exprToStatements(result, left, t, f);
            } else {
                // if righthandside contains some statements, transform the whole thing to an if statement:
                if (oc.getOp() == WurstOperator.AND) {
                    result.add(JassIm.ImIf(e.attrTrace(), left.copy(), rightStmts, JassIm.ImStmts()));
                } else { // WurstOperator.OR
                    result.add(JassIm.ImIf(e.attrTrace(), left.copy(), JassIm.ImStmts(), rightStmts));
                }
            }
        } else {
            // visit children:
            for (int i = 0; i < e.size(); i++) {
                exprToStatements(result, e.get(i), t, f);
            }
        }
    }


    private static ImStmts flattenStatements(ImStmts statements, ImTranslator t, ImFunction f) {
        ImStmts result = ImStmts();
        flattenStatementsInto(result, statements, t, f);
        return result;
    }

    private static void flattenStatementsInto(List<ImStmt> result, ImStmts statements, ImTranslator t, ImFunction f) {
        for (int i = 0; i < statements.size(); i++) {
            statements.get(i).flatten(t, f).intoStatements(result, t, f);
        }
    }

    public static Result flatten(ImExitwhen s, ImTranslator t, ImFunction f) {
        Result cond = s.getCondition().flatten(t, f);
        List<ImStmt> stmts = new ArrayList<>(cond.stmts.size() + 1);
        stmts.addAll(cond.stmts);
        stmts.add(ImExitwhen(s.getTrace(), cond.expr));
        return new Result(stmts);
    }


    public static Result flatten(ImIf s, ImTranslator t, ImFunction f) {
        Result cond = s.getCondition().flatten(t, f);
        List<ImStmt> stmts = new ArrayList<>(cond.stmts.size() + 1);
        stmts.addAll(cond.stmts);
        stmts.add(
            JassIm.ImIf(s.getTrace(), cond.expr,
                flattenStatements(s.getThenBlock(), t, f),
                flattenStatements(s.getElseBlock(), t, f)));
        return new Result(stmts);
    }


    public static Result flatten(ImLoop s, ImTranslator t, ImFunction f) {
        return new Result(Collections.singletonList(
            JassIm.ImLoop(s.getTrace(), flattenStatements(s.getBody(), t, f))));
    }

    public static Result flatten(ImReturn s, ImTranslator t, ImFunction f) {
        if (s.getReturnValue() instanceof ImExpr) {
            ImExpr ret = (ImExpr) s.getReturnValue();
            Result result = ret.flatten(t, f);
            List<ImStmt> stmts = new ArrayList<>(result.stmts.size() + 1);
            stmts.addAll(result.stmts);
            stmts.add(ImReturn(s.getTrace(), result.expr));
            return new Result(stmts);
        } else {
            s.setParent(null);
            return new Result(Collections.singletonList(s));
        }
    }


    public static Result flatten(ImSet s, ImTranslator t, ImFunction f) {
        // Keep a complete lazy initializer before lowering moves its operands. Sharing the replacement
        // lets later inlining replace its arguments with locals, which do not exist during a lazy read.
        ImVar variable = s.getLeft() instanceof ImVarAccess access ? access.getVar()
            : s.getLeft() instanceof ImVarArrayAccess access ? access.getVar() : null;
        List<ImSet> initializers = variable == null ? null : t.imProg().getGlobalInits().get(variable);
        if (initializers != null) {
            for (int i = 0; i < initializers.size(); i++) {
                if (initializers.get(i) != s) continue;
                if (!(initializers instanceof ArrayList<?>)) {
                    initializers = new ArrayList<>(initializers);
                    t.imProg().getGlobalInits().put(variable, initializers);
                }
                initializers.set(i, s.copy());
            }
        }
        Result l = s.getLeft().flatten(t, f);
        Result r = s.getRight().flatten(t, f);
        List<ImStmt> stmts = new ArrayList<>(l.stmts.size() + r.stmts.size() + 1);
        stmts.addAll(l.stmts);
        stmts.addAll(r.stmts);
        ImSet replacement = JassIm.ImSet(s.getTrace(), (ImLExpr) l.expr, r.expr);
        stmts.add(replacement);
        return new Result(stmts);
    }


    public static Result flatten(ImFunctionCall e, ImTranslator t, ImFunction f) {
        MultiResult r = flattenExprs(t, f, e.getArguments());
        return new Result(r.stmts, ImFunctionCall(e.getTrace(), e.getFunc(), e.getTypeArguments().copy(), ImExprs(r.exprs), e.getTuplesEliminated(), e.getCallType()));
    }

    public static Result flatten(ImMethodCall e, ImTranslator t, ImFunction f) {
        Result recR = e.getReceiver().flatten(t, f);
        MultiResult argsR = flattenExprs(t, f, e.getArguments());
        Result res = new Result(recR.stmts, ImMethodCall(e.getTrace(), e.getMethod(), e.getTypeArguments().copy(), recR.expr, ImExprs(argsR.exprs), e.getTuplesEliminated()));
        res.addStmts(argsR.stmts);
        return res;
    }

    public static Result flatten(ImOperatorCall e, ImTranslator t, ImFunction f) {
        de.peeeq.wurstscript.ast.Element trace = e.attrTrace();
        switch (e.getOp()) {
            case AND: {
                Result left = e.getArguments().get(0).flatten(t, f);
                Result right = e.getArguments().get(1).flatten(t, f);

                if (right.stmts.isEmpty()) {
                    return new Result(left.stmts, JassIm.ImOperatorCall(WurstOperator.AND, ImExprs(left.expr, right.expr)));
                } else {
                    ArrayList<ImStmt> stmts = new ArrayList<>(left.stmts.size() + 1);
                    stmts.addAll(left.stmts);
                    ImVar tempVar = JassIm.ImVar(e.attrTrace(), WurstTypeBool.instance().imTranslateType(t), AND_LEFT_VAR_NAME, false);
                    f.getLocals().add(tempVar);
                    ImStmts thenBlock = JassIm.ImStmts();
                    // if left is true then check right
                    thenBlock.addAll(right.stmts);
                    thenBlock.add(ImSet(trace, ImVarAccess(tempVar), right.expr));
                    // else the result is false
                    ImStmts elseBlock = JassIm.ImStmts(ImSet(trace, ImVarAccess(tempVar), JassIm.ImBoolVal(false)));
                    stmts.add(ImIf(trace, left.expr, thenBlock, elseBlock));
                    return new Result(stmts, JassIm.ImVarAccess(tempVar));
                }
            }
            case OR: {
                Result left = e.getArguments().get(0).flatten(t, f);
                Result right = e.getArguments().get(1).flatten(t, f);

                if (right.stmts.isEmpty()) {
                    return new Result(left.stmts, JassIm.ImOperatorCall(WurstOperator.OR, ImExprs(left.expr, right.expr)));
                } else {
                    ArrayList<ImStmt> stmts = new ArrayList<>(left.stmts.size() + 1);
                    stmts.addAll(left.stmts);
                    ImVar tempVar = JassIm.ImVar(trace, WurstTypeBool.instance().imTranslateType(t), AND_LEFT_VAR_NAME, false);
                    f.getLocals().add(tempVar);
                    // if left is true then result is true
                    ImStmts thenBlock = JassIm.ImStmts(ImSet(trace, ImVarAccess(tempVar), JassIm.ImBoolVal(true)));
                    // else check right
                    ImStmts elseBlock = JassIm.ImStmts();
                    elseBlock.addAll(right.stmts);
                    elseBlock.add(ImSet(trace, ImVarAccess(tempVar), right.expr));
                    stmts.add(ImIf(trace, left.expr, thenBlock, elseBlock));
                    return new Result(stmts, JassIm.ImVarAccess(tempVar));
                }
            }
            default:
                MultiResult r = flattenExprs(t, f, e.getArguments());
                return new Result(r.stmts, JassIm.ImOperatorCall(e.getOp(), ImExprs(r.exprs)));
        }
    }


    public static Result flatten(ImConst e, ImTranslator t, ImFunction f) {
        e.setParent(null);
        return new Result(e);
    }


    public static Result flatten(ImStatementExpr e, ImTranslator t, ImFunction f) {
        List<ImStmt> stmts = new ArrayList<>();
        flattenStatementsInto(stmts, e.getStatements(), t, f);
        Result r = e.getExpr().flatten(t, f);
        stmts.addAll(r.stmts);
        return new Result(stmts, r.expr);
    }

    public static ResultL flattenL(ImStatementExpr e, ImTranslator t, ImFunction f) {
        List<ImStmt> stmts = new ArrayList<>();
        flattenStatementsInto(stmts, e.getStatements(), t, f);
        ResultL r = ((ImLExpr) e.getExpr()).flattenL(t, f);
        stmts.addAll(r.stmts);
        return new ResultL(stmts, r.getExpr());
    }


    public static Result flatten(ImTupleExpr e, ImTranslator t, ImFunction f) {
        MultiResult r = flattenExprs(t, f, e.getExprs());
        return new Result(r.stmts, JassIm.ImTupleExpr(ImExprs(r.exprs)));
    }

    public static ResultL flattenL(ImTupleExpr e, ImTranslator t, ImFunction f) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        List<ImLExpr> exprs = (List) e.getExprs();
        MultiResultL r = flattenExprsL(t, f, exprs);
        ImExprs newExprs = ImExprs();
        newExprs.addAll(r.getLExprs());
        return new ResultL(r.stmts, JassIm.ImTupleExpr(newExprs));
    }


    public static Result flatten(ImTupleSelection e, ImTranslator t, ImFunction f) {
        return flattenL(e, t, f);
    }

    public static ResultL flattenL(ImTupleSelection e, ImTranslator t, ImFunction f) {
        Result r = e.getTupleExpr().flatten(t, f);
        ImLExpr tupleExpr;
        List<ImStmt> stmts;
        if (r.expr instanceof ImLExpr imLExpr) {
            tupleExpr = imLExpr;
            stmts = r.stmts;
        } else {
            // in the unlikely event that this is not an l-value (e.g. foo().x)
            // we create a temporary variable and store the result there
            ImVar v = JassIm.ImVar(e.attrTrace(), r.expr.attrTyp(), TUPLE_TEMP_VAR_NAME, false);
            f.getLocals().add(v);
            stmts = new ArrayList<>(r.stmts);
            stmts.add(JassIm.ImSet(e.attrTrace(), ImVarAccess(v), r.expr));
            tupleExpr = JassIm.ImVarAccess(v);
        }
        return new ResultL(stmts, JassIm.ImTupleSelection(tupleExpr, e.getTupleIndex()));
    }

    public static ResultL flattenL(ImVarAccess e, ImTranslator t, ImFunction f) {
        e.setParent(null);
        return new ResultL(e);
    }


    public static ResultL flatten(ImLExpr e, ImTranslator t, ImFunction f) {
        return e.flattenL(t, f);
    }

    public static ResultL flattenL(ImVarArrayAccess e, ImTranslator t, ImFunction f) {
        MultiResult indexes = flattenExprs(t, f, e.getIndexes());
        return new ResultL(indexes.stmts, ImVarArrayAccess(e.getTrace(), e.getVar(), ImExprs(indexes.exprs)));
    }


    /**
     * Flattens the body of the function, unless nothing in the function has been modified since a flatten left it:
     * what a flatten leaves is flat, so another one would rebuild the same body.
     */
    public static void flattenFunc(ImFunction f, ImTranslator translator) {
        if (translator.isUnmodifiedSinceFlatten(f)) {
            if (translator.isUnitTestMode()) {
                assertStillFlat(f, translator);
            }
            return;
        }
        if (!translator.isLuaTarget() && !needsFlatten(f.getBody(), translator)) {
            translator.flattened(f);
            return;
        }
        de.peeeq.wurstscript.translation.BackendWork.lowered(f);
        ImStmts newBody = flattenStatements(f.getBody(), translator, f);
        f.setBody(newBody);
        translator.flattened(f);
    }

    // A changed function can already have exactly the shape flatten would build. Besides lifting
    // statements, flatten materialises tuple receivers, discards unused values in statement position
    // and detaches lazy initializers before later passes can rewrite them.
    private static boolean needsFlatten(Element element, ImTranslator translator) {
        if (element instanceof ImStatementExpr || element instanceof ImTupleSelection) {
            return true;
        }
        if (element instanceof ImSet set) {
            ImVar variable = set.getLeft() instanceof ImVarAccess access ? access.getVar()
                : set.getLeft() instanceof ImVarArrayAccess access ? access.getVar() : null;
            if (variable != null && translator.imProg().getGlobalInits().containsKey(variable)) {
                return true;
            }
        }
        for (int i = 0; i < element.size(); i++) {
            Element child = element.get(i);
            if (element instanceof ImStmts && child instanceof ImExpr && !(child instanceof ImFunctionCall)) {
                return true;
            }
            if (needsFlatten(child, translator)) {
                return true;
            }
        }
        return false;
    }

    /**
     * In a unit test: a function which was not modified since it was flattened is flat, and a flatten of a sample of
     * them (a sixteenth, by name) leaves them as they are.
     */
    private static void assertStillFlat(ImFunction f, ImTranslator translator) {
        if (!ImTranslator.isFlat(f.getBody())) {
            throw new AssertionError("The function " + f.getName() + " was not modified since it was flattened, "
                + "and it is not flat");
        }
        if ((f.getName().hashCode() & 15) == 0) {
            ImStmts again = flattenStatements(f.getBody().copy(), translator, f);
            if (!again.structuralEquals(f.getBody())) {
                throw new AssertionError("The function " + f.getName() + " was not modified since it was flattened, "
                    + "and a flatten changes it");
            }
        }
    }

    public static void flattenProg(ImProg imProg, ImTranslator translator) {
        // Choose execution strategy based on flags and size
        List<ImClass> classes = imProg.getClasses();
        if (USE_PARALLEL_EXECUTION) {
            int total = imProg.getFunctions().size();
            for (int i = 0; i < classes.size(); i++) {
                total += classes.get(i).getFunctions().size();
            }
            if (total >= PARALLEL_THRESHOLD) {
                // Collect once for parallel traversal.
                List<ImFunction> allFunctions = new ArrayList<>(total);
                List<ImFunction> functions = imProg.getFunctions();
                for (int i = 0; i < functions.size(); i++) {
                    allFunctions.add(functions.get(i));
                }
                for (int i = 0; i < classes.size(); i++) {
                    List<ImFunction> classFunctions = classes.get(i).getFunctions();
                    for (int j = 0; j < classFunctions.size(); j++) {
                        allFunctions.add(classFunctions.get(j));
                    }
                }
                allFunctions.parallelStream().forEach(f -> f.flatten(translator));
            } else {
                List<ImFunction> functions = imProg.getFunctions();
                for (int i = 0; i < functions.size(); i++) {
                    ImFunction function = functions.get(i);
                    function.flatten(translator);
                }
                for (int i = 0; i < classes.size(); i++) {
                    ImClass c = classes.get(i);
                    List<ImFunction> classFunctions = c.getFunctions();
                    for (int j = 0; j < classFunctions.size(); j++) {
                        ImFunction function = classFunctions.get(j);
                        function.flatten(translator);
                    }
                }
            }
        } else {
            // Sequential processing avoids intermediate list/lambda overhead.
            List<ImFunction> functions = imProg.getFunctions();
            for (int i = 0; i < functions.size(); i++) {
                ImFunction function = functions.get(i);
                function.flatten(translator);
            }
            for (int i = 0; i < classes.size(); i++) {
                ImClass c = classes.get(i);
                List<ImFunction> classFunctions = c.getFunctions();
                for (int j = 0; j < classFunctions.size(); j++) {
                    ImFunction function = classFunctions.get(j);
                    function.flatten(translator);
                }
            }
        }

        translator.assertProperties(AssertProperty.FLAT);
    }

    public static Result flatten(ImCompiletimeExpr e, ImTranslator translator, ImFunction f) {
        e.setParent(null);
        return new Result(e);
    }


    private static MultiResult flattenExprs(ImTranslator t, ImFunction f, List<ImExpr> exprs) {
        int n = exprs.size();
        if (n == 0) {
            return new MultiResult(Collections.emptyList(), Collections.emptyList());
        }
        List<ImStmt> stmts = new ArrayList<>(n * 2);
        List<ImExpr> newExprs = new ArrayList<>(n);
        Result[] results = new Result[n];
        int withStmts = -1;
        for (int i = 0; i < n; i++) {
            Result r = flattenExprFast(exprs.get(i), t, f);
            results[i] = r;
            if (!r.stmts.isEmpty()) {
                withStmts = i;
            }
        }
        for (int i = 0; i < n; i++) {
            ImExpr e = exprs.get(i);
            Result r = results[i];

            stmts.addAll(r.stmts);
            // Check index first to avoid expensive purity attribute lookups on tail args.
            if (i >= withStmts || r.expr.attrPurity() instanceof Pure) {
                newExprs.add(r.expr);
            } else {
                ImVar tempVar = JassIm.ImVar(e.attrTrace(), r.expr.attrTyp(), TEMP_VAR_NAME, false);
                f.getLocals().add(tempVar);
                stmts.add(ImSet(e.attrTrace(), ImVarAccess(tempVar), r.expr));
                newExprs.add(JassIm.ImVarAccess(tempVar));
            }
        }
        return new MultiResult(stmts, newExprs);
    }

    private static MultiResultL flattenExprsL(ImTranslator t, ImFunction f, List<ImLExpr> exprs) {
        int n = exprs.size();
        if (n == 0) {
            return new MultiResultL(Collections.emptyList(), Collections.emptyList());
        }
        List<ImStmt> stmts = new ArrayList<>(n * 2);
        List<ImLExpr> newExprs = new ArrayList<>(n);
        ResultL[] results = new ResultL[n];
        int withStmts = -1;
        for (int i = 0; i < n; i++) {
            ResultL r = flattenExprLFast(exprs.get(i), t, f);
            results[i] = r;
            if (!r.stmts.isEmpty()) {
                withStmts = i;
            }
        }
        for (int i = 0; i < n; i++) {
            ImExpr e = exprs.get(i);
            ResultL r = results[i];

            stmts.addAll(r.stmts);
            // Check index first to avoid expensive purity attribute lookups on tail args.
            if (i >= withStmts || r.expr.attrPurity() instanceof Pure) {
                newExprs.add(r.getExpr());
            } else {
                ImVar tempVar = JassIm.ImVar(e.attrTrace(), r.expr.attrTyp(), TEMP_VAR_NAME, false);
                f.getLocals().add(tempVar);
                stmts.add(ImSet(e.attrTrace(), ImVarAccess(tempVar), r.expr));
                newExprs.add(JassIm.ImVarAccess(tempVar));
            }
        }
        return new MultiResultL(stmts, newExprs);
    }

    private static Result flattenExprFast(ImExpr e, ImTranslator t, ImFunction f) {
        // Fast-path trivial nodes that flatten to themselves without extra statements.
        if (e instanceof ImConst
            || e instanceof ImVarAccess
            || e instanceof ImAlloc
            || e instanceof ImTypeIdOfClass
            || e instanceof ImGetStackTrace
            || e instanceof ImCompiletimeExpr) {
            e.setParent(null);
            return new Result(e);
        }
        return e.flatten(t, f);
    }

    private static ResultL flattenExprLFast(ImLExpr e, ImTranslator t, ImFunction f) {
        // Most common LExpr fast-path.
        if (e instanceof ImVarAccess) {
            e.setParent(null);
            return new ResultL(e);
        }
        return e.flattenL(t, f);
    }


    public static Result flatten(ImMemberAccess e,
                                 ImTranslator t, ImFunction f) {
        Result rr = e.getReceiver().flatten(t, f);
        MultiResult ir = flattenExprs(t, f, e.getIndexes());
        Result res = new Result(rr.stmts, ImMemberAccess(e.getTrace(), rr.expr, e.getTypeArguments().copy(), e.getVar(), ImExprs(ir.exprs)));
        res.addStmts(ir.stmts);
        return res;
    }

    public static ResultL flattenL(ImMemberAccess e,
                                   ImTranslator t, ImFunction f) {
        Result rr = e.getReceiver().flatten(t, f);
        MultiResult ir = flattenExprs(t, f, e.getIndexes());
        ResultL res = new ResultL(rr.stmts, ImMemberAccess(e.getTrace(), rr.expr, e.getTypeArguments(), e.getVar(), ImExprs(ir.exprs)));
        res.addStmts(ir.stmts);
        return res;
    }


    public static Result flatten(ImGetStackTrace e, ImTranslator translator,
                                 ImFunction f) {
        e.setParent(null);
        return new Result(e);
    }


    public static Result flatten(ImVarargLoop s, ImTranslator translator, ImFunction f) {
        return new Result(Collections.singletonList(
            JassIm.ImVarargLoop(s.getTrace(), flattenStatements(s.getBody(), translator, f),
                copyVarargLoopVars(s.getLoopVars()))));
    }

    private static ImVarargLoopVars copyVarargLoopVars(ImVarargLoopVars loopVars) {
        int n = loopVars.size();
        List<ImVarargLoopVar> copiedVars = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            copiedVars.add(JassIm.ImVarargLoopVar(loopVars.get(i).getVar()));
        }
        return JassIm.ImVarargLoopVars(copiedVars);
    }


}
