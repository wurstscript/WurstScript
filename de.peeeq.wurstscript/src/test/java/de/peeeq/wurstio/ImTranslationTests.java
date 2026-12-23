package de.peeeq.wurstio;

import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.ast.*;
import de.peeeq.wurstscript.gui.WurstGuiCliImpl;
import de.peeeq.wurstscript.translation.imtranslation.ImTranslator;
import org.testng.annotations.Test;

import java.io.StringReader;
import java.util.ArrayList;

import static org.testng.Assert.*;

public class ImTranslationTests {
    @Test
    public void classClosureIsOwnedByItsClassOnFirstRequest() {
        var gui = new WurstGuiCliImpl();
        var compiler = new WurstCompilerJassImpl(null, gui, null, RunArgs.defaults());
        var unit = compiler.parse("Callback.wurst", new StringReader("""
            package Callback
            interface Action
                function apply(int i) returns int
            native consume(int i)
            init
                Action callback = i -> i + 1
                consume(callback.apply(1))
            """));
        var model = Ast.WurstModel(unit);
        compiler.checkProg(model);
        assertEquals(gui.getErrorCount(), 0, gui.getErrors());
        var closures = new ArrayList<ExprClosure>();
        unit.accept(new Element.DefaultVisitor() {
            @Override
            public void visit(ExprClosure closure) {
                closures.add(closure);
            }
        });
        var tr = new ImTranslator(model, true, RunArgs.defaults());
        var closure = closures.getFirst();
        var impl = tr.getFuncFor(closure);
        assertSame(impl.getParent(), tr.getClassForClosure(closure).getFunctions());
        assertFalse(tr.imProg().getFunctions().contains(impl));
        assertSame(tr.getFuncFor(closure), impl);
    }
}
