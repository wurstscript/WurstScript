package de.peeeq.wurstscript.translation.imtranslation;

import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.WurstOperator;
import de.peeeq.wurstscript.ast.Ast;
import de.peeeq.wurstscript.jassIm.*;
import org.testng.annotations.Test;

import java.util.List;

import static de.peeeq.wurstscript.jassIm.JassIm.*;
import static org.testng.Assert.*;

public class FlattenTests {
    @Test
    public void flatBodyKeepsItsNodesUntilAnEditNeedsLowering() {
        var tr = new ImTranslator(Ast.WurstModel(), false, RunArgs.defaults());
        var trace = Ast.NoExpr();
        var sum = ImOperatorCall(WurstOperator.PLUS, ImExprs(ImIntVal(1), ImIntVal(2)));
        var body = ImStmts(ImReturn(trace, sum));
        var f = ImFunction(trace, "sum", ImTypeVars(), ImVars(), ImSimpleType("integer"), ImVars(), body, List.of());
        tr.imProg().getFunctions().add(f);
        f.flatten(tr);
        assertSame(f.getBody(), body);
        assertTrue(tr.isUnmodifiedSinceFlatten(f));

        sum.getArguments().set(1, ImStatementExpr(ImStmts(), ImIntVal(3)));
        assertFalse(tr.isUnmodifiedSinceFlatten(f));
        f.flatten(tr);
        assertTrue(ImTranslator.isFlat(f.getBody()));
        assertTrue(f.getBody().structuralEquals(ImStmts(ImReturn(trace,
            ImOperatorCall(WurstOperator.PLUS, ImExprs(ImIntVal(1), ImIntVal(3)))))));
    }

    @Test
    public void expressionStatementsStillLowerInsideControlFlow() {
        var tr = new ImTranslator(Ast.WurstModel(), false, RunArgs.defaults());
        var trace = Ast.NoExpr();
        var trap = ImOperatorCall(WurstOperator.DIV_INT, ImExprs(ImIntVal(1), ImIntVal(0)));
        var body = ImStmts(ImIf(trace, ImBoolVal(true), ImStmts(trap), ImStmts(ImIntVal(0))));
        var f = ImFunction(trace, "trap", ImTypeVars(), ImVars(), ImVoid(), ImVars(), body, List.of());
        tr.imProg().getFunctions().add(f);
        f.flatten(tr);
        var branch = (ImIf) f.getBody().getFirst();
        assertTrue(branch.getThenBlock().getFirst() instanceof ImSet);
        assertTrue(branch.getElseBlock().isEmpty());
    }
}
