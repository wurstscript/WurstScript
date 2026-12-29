package de.peeeq.wurstscript.frotty.jassAttributes;

import de.peeeq.wurstscript.jassAst.JassExprFunctionCall;
import de.peeeq.wurstscript.jassAst.JassFunction;
import de.peeeq.wurstscript.jassAst.JassStmtCall;
import org.eclipse.jdt.annotation.Nullable;

public class FunctionCall {

    public static @Nullable JassFunction get(JassExprFunctionCall f) {
        return FunctionReference.resolve(f);
    }

    public static @Nullable JassFunction get(JassStmtCall f) {
        return FunctionReference.resolve(f);
    }
}
