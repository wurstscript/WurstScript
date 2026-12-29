package de.peeeq.wurstscript.frotty.jassAttributes;

import de.peeeq.wurstscript.frotty.jassValidator.JassErrors;
import de.peeeq.wurstscript.jassAst.Element;
import de.peeeq.wurstscript.jassAst.JassExprFuncRef;
import de.peeeq.wurstscript.jassAst.JassFuncRef;
import de.peeeq.wurstscript.jassAst.JassFunction;
import de.peeeq.wurstscript.jassAst.JassProgs;
import org.eclipse.jdt.annotation.Nullable;

public class FunctionReference {

    public static @Nullable JassFunction get(JassExprFuncRef ref) {
        return resolve(ref);
    }

    static @Nullable JassFunction resolve(JassFuncRef ref) {
        String name = ref.getFuncName();
        for (Element node = ref.getParent(); node != null; node = node.getParent()) {
            if (node instanceof JassProgs programs) {
                JassFunction function = programs.getFunction(name);
                if (function != null) {
                    return function;
                }
            }
        }
        JassErrors.addError("Could not find function '" + name + "'.", ref.getLine());
        return null;
    }
}
