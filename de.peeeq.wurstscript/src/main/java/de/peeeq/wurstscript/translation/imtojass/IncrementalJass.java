package de.peeeq.wurstscript.translation.imtojass;

import de.peeeq.wurstscript.jassAst.JassFunction;
import de.peeeq.wurstscript.jassAst.JassProg;
import de.peeeq.wurstscript.jassAst.JassVar;
import de.peeeq.wurstscript.jassIm.*;
import de.peeeq.wurstscript.jassprinter.JassPrinter;

import java.util.*;

/**
 * Last successful typecheck's function text. The daemon runs compile-time code and lowering afresh.
 * At this boundary all that can affect a function's text is its final signature, locals, body and
 * the Jass names assigned to its references. No AST, IM, source position or Jass node survives here.
 */
public final class IncrementalJass {
    private record Fragment(List<Object> inputs, String text) {}

    private Map<String, Fragment> previous = Map.of();
    private int reused;

    public int reusedFunctions() { return reused; }

    public void clear() {
        previous = Map.of();
        reused = 0;
    }

    /** Request-only state. A hit is valid for text output only, never for a consumer of a Jass AST. */
    final class Request {
        private final Map<String, Fragment> next = new HashMap<>();
        private final Map<JassFunction, List<Object>> pending = new IdentityHashMap<>();
        private final Map<JassFunction, String> text = new IdentityHashMap<>();
        private final List<Object> inputs = new ArrayList<>();
        private final boolean withSpace;

        Request(boolean withSpace) {
            this.withSpace = withSpace;
        }

        boolean reuse(ImFunction source, JassFunction target, ImToJassTranslator translator) {
            inputs.clear();
            inputs.add(withSpace);
            inputs.add(target.getName());
            inputs.add(target.getReturnType());
            variables(target.getParams());
            variables(target.getLocals());
            if (!record(source.getBody(), translator)) return false;

            Fragment old = previous.get(target.getName());
            if (old != null && inputs.equals(old.inputs)) {
                next.put(target.getName(), old);
                text.put(target, old.text);
                return true;
            }
            pending.put(target, List.copyOf(inputs));
            return false;
        }

        private void variables(List<? extends JassVar> variables) {
            inputs.add(variables.size());
            for (JassVar v : variables) {
                inputs.add(v.getClass());
                inputs.add(v.getName());
                inputs.add(v.getType());
            }
        }

        // Prefix order with explicit list lengths gives an exact comparison, without relying on hashes.
        // Resolve names in the same order as ExprTranslation, including ExecuteFunc targets. A hit
        // must still reserve names and place declarations for the functions that follow it.
        private boolean record(Element node, ImToJassTranslator translator) {
            inputs.add(node.getClass());
            switch (node) {
                case ImStmts s -> inputs.add(s.size());
                case ImExprs e -> inputs.add(e.size());
                case ImFunctionCall call -> {
                    inputs.add(translator.getJassFuncFor(call.getFunc()).getName());
                    inputs.add(call.getCallType());
                    return record(call.getArguments(), translator);
                }
                case ImFuncRef ref -> inputs.add(translator.getJassFuncFor(ref.getFunc()).getName());
                case ImVarAccess access -> inputs.add(translator.getJassVarFor(access.getVar()).getName());
                case ImVarArrayAccess access -> inputs.add(translator.getJassVarFor(access.getVar()).getName());
                case ImOperatorCall call -> inputs.add(call.getOp());
                case ImIntVal value -> inputs.add(value.getValI());
                case ImRealVal value -> inputs.add(value.getValR());
                case ImBoolVal value -> inputs.add(value.getValB());
                case ImStringVal value -> inputs.add(value.getValS());
                case ImNull value -> {
                    ImType type = value.getType();
                    if (type instanceof ImSimpleType simple) inputs.add(simple.getTypename());
                    else if (type instanceof ImAnyType || type instanceof ImClassType) inputs.add(type.getClass());
                    else return false;
                }
                case ImIf ignored -> {}
                case ImLoop ignored -> {}
                case ImExitwhen ignored -> {}
                case ImReturn ignored -> {}
                case ImNoExpr ignored -> {}
                case ImSet ignored -> {}
                case ImGetStackTrace ignored -> {}
                case ImCast ignored -> {}
                default -> { return false; }
            }
            for (int i = 0; i < node.size(); i++) {
                if (!record(node.get(i), translator)) return false;
            }
            return true;
        }

        String print(JassProg prog) {
            reused = text.size();
            String script = new JassPrinter(withSpace, prog).printWithFragments(text);
            for (JassFunction f : prog.getFunctions()) {
                List<Object> key = pending.get(f);
                if (key != null) next.put(f.getName(), new Fragment(key, text.get(f)));
            }
            previous = next;
            return script;
        }
    }
}
