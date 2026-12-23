package de.peeeq.wurstscript.jassprinter;

import com.google.common.base.Preconditions;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import de.peeeq.wurstio.gui.AboutDialog;
import de.peeeq.wurstscript.jassAst.*;
import de.peeeq.wurstscript.parser.WPos;
import de.peeeq.wurstscript.utils.Utils;
import org.eclipse.jdt.annotation.Nullable;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

public class JassPrinter {

    public Map<Integer, WPos> getSourceMap() {
        Map<Integer, WPos> result = new LinkedHashMap<>();
        for (var entry : prog.attrLineMap().entrySet()) {
            WPos source = prog.attrSourceMap().get(entry.getKey());
            if (source != null) {
                result.put(entry.getValue(), source);
            }
        }
        return result;
    }

    public static final String WURST_COMMENT_RAW = "// this script was compiled with wurst ";
    public static final String WURST_COMMENT = WURST_COMMENT_RAW + AboutDialog.version;
    private final boolean withSpace;
    private final JassProg prog;


    public JassPrinter(boolean withSpace, JassProg prog) {
        this.withSpace = withSpace;
        this.prog = prog;
    }

    public void printProg(StringBuilder sb) {
        printProg(sb, null);
    }

    /** Text-only output. Append previously emitted functions and capture newly printed ones. */
    public String printWithFragments(Map<JassFunction, String> fragments) {
        StringBuilder sb = new StringBuilder();
        printProg(sb, fragments);
        return sb.toString();
    }

    private void printProg(StringBuilder sb, @Nullable Map<JassFunction, String> fragments) {
        Preconditions.checkNotNull(sb);
        Preconditions.checkNotNull(prog);
        prog.attrLineMap().clear();

        sb.append(WURST_COMMENT + "\n");
        printTypes(sb, prog.getDefs());
        printGlobals(sb, prog.getGlobals());
        printNatives(sb, prog.getNatives());
        for (JassFunction f : prog.getFunctions()) {
            String saved = fragments == null ? null : fragments.get(f);
            if (saved != null) {
                sb.append(saved);
            } else {
                int start = sb.length();
                printFunction(sb, f);
                if (fragments != null) fragments.put(f, sb.substring(start));
            }
        }
        // The printer records character offsets in emission order, then converts them in one
        // forward scan. Recounting the whole buffer for each statement would be quadratic.
        int offset = 0;
        int line = 1;
        for (var entry : prog.attrLineMap().entrySet()) {
            while (offset < entry.getValue()) {
                if (sb.charAt(offset++) == '\n') line++;
            }
            entry.setValue(line);
        }
    }

    static void recordElement(StringBuilder sb, Element element) {
        Element root = element;
        while (root != null && !(root instanceof JassProg)) root = root.getParent();
        if (root instanceof JassProg prog) {
            prog.attrLineMap().put(element, sb.length());
        }
    }

    private String additionalNewline() {
        return withSpace ? "\n" : "";
    }

    static void printIndent(StringBuilder sb, int i, boolean withSpace) {
        if (withSpace) {
            Utils.printIndent(sb, i);
        }
    }

    static String comma(boolean withSpace) {
        return withSpace ? ", " : ",";
    }

    static String assign(boolean withSpace) {
        return withSpace ? " = " : "=";
    }


    private void printGlobals(StringBuilder sb, JassVars globals) {
        sb.append("globals\n");
        for (JassVar g : globals) {
            printJassGlobalVar(sb, g);
        }
        sb.append("endglobals\n");
    }

    private void printTypes(StringBuilder sb, JassTypeDefs defs) {
        for (JassTypeDef d : defs) {
            recordElement(sb, d);
            printTypeDef(d, sb, false);
        }
    }

    private void printNatives(StringBuilder sb, JassNatives natives) {
        for (JassNative n : natives) {
            recordElement(sb, n);
            printNative(n, sb, false);
        }
    }

    private void printJassGlobalVar(final StringBuilder sb, JassVar g) {
        if (prog.attrIgnoredVariables().contains(g)) {
            return;
        }
        recordElement(sb, g);
        g.match(new JassVar.MatcherVoid() {

            @Override
            public void case_JassSimpleVar(@SuppressWarnings("null") JassSimpleVar v) {
                sb.append(v.getType()).append(" ").append(v.getName()).append("\n");
            }

            @Override
            public void case_JassArrayVar(@SuppressWarnings("null") JassArrayVar v) {
                sb.append(v.getType()).append(" array ").append(v.getName()).append("\n");
            }

            @Override
            public void case_JassInitializedVar(@SuppressWarnings("null") JassInitializedVar jassInitializedVar) {
                if (jassInitializedVar.getIsBj()) {
                    // already defined in blizzard.j --> just put as comment
                    if (!withSpace) {
                        return;
                    }
                    sb.append("// ");
                }
                sb.append(jassInitializedVar.getType()).append(" ").append(jassInitializedVar.getName()).append("=");
                jassInitializedVar.getVal().print(sb, withSpace);
                sb.append("\n");
                // TODO check if right
            }
        });
    }


    private void printFunction(StringBuilder sb, JassFunction f) {
        if (prog.attrIgnoredFunctions().contains(f)) {
            return;
        }
        printComment(sb, f, 0);
        recordElement(sb, f);
        sb.append("function ");
        sb.append(f.getName());
        sb.append(" takes ");
        if (f.getParams().size() == 0) {
            sb.append("nothing");
        } else {
            sb.append(printParams(f.getParams(), withSpace));
        }
        sb.append(" returns ");
        sb.append(f.getReturnType());
        sb.append("\n");

        List<JassStatement> body = Lists.newLinkedList(f.getBody());
        Set<JassVar> locals = Sets.newLinkedHashSet();


        // first print all the initalized vars:
        for (JassVar v : f.getLocals()) {
            if (v instanceof JassInitializedVar ji) {
                recordElement(sb, v);
                printIndent(sb, 1, withSpace);
                sb.append("local ");
                sb.append(v.getType());
                sb.append(" ");
                sb.append(v.getName());

                sb.append(assign(withSpace));
                ji.getVal().print(sb, withSpace);
                sb.append("\n");
            } else {
                // if var is not initialized, remember for next step:
                locals.add(v);
            }
        }


        // set statements at the beginning are merged with local variable declarations...
        while (body.size() > 0 && body.get(0) instanceof JassStmtSet) {
            // get first set statement
            JassStmtSet set = (JassStmtSet) body.get(0);
            JassVar localVar = null;
            // look if there is an uninitialized local var
            for (JassVar v : locals) {
                if (set.getLeft().equals(v.getName())) {
                    localVar = v;
                    break;
                }
            }
            if (localVar == null) {
                break;
            }
            // there is a local var ==> merge
            recordElement(sb, set);
            printIndent(sb, 1, withSpace);
            sb.append("local ");
            sb.append(localVar.getType());
            sb.append(" ");
            sb.append(localVar.getName());
            sb.append(assign(withSpace));
            set.getRight().print(sb, withSpace);
            sb.append("\n");

            locals.remove(localVar);
            body.remove(0);
        }

        // print the remaining locals
        for (JassVar v : locals) {
            recordElement(sb, v);
            printIndent(sb, 1, withSpace);
            sb.append("local ");
            sb.append(v.getType());
            if (v instanceof JassArrayVar) {
                sb.append(" array");
            }
            sb.append(" ");
            sb.append(v.getName());
            sb.append("\n");
        }
        printStatements(sb, 1, body, withSpace);
        sb.append("endfunction\n").append(additionalNewline());
    }

    private static String printParams(JassSimpleVars params, boolean withSpace) {
        StringJoiner joiner = new StringJoiner(comma(withSpace));
        for (JassSimpleVar v : params) {
            String s = v.getType() + " " + v.getName();
            joiner.add(s);
        }
        return joiner.toString();
    }

    private void printComment(StringBuilder sb, Element f, int indent) {
        if (withSpace) {
            if (prog.attrComments().containsKey(f)) {
                printIndent(sb, indent, withSpace);
                sb.append("// ").append(prog.attrComments().get(f)).append("\n");
            }
        }
    }


    static void printStatements(StringBuilder sb, int indent, List<JassStatement> statements, boolean withSpace) {
        for (JassStatement s : statements) {
            recordElement(sb, s);
            printIndent(sb, indent, withSpace);
            s.print(sb, indent, withSpace);
            sb.append("\n");
        }
    }


    public static int precedence(JassOp op) {
        // 5 not
        // 4 * /
        // 3 + -
        // 2 <= >= > < == !=
        // 1 or
        // 0 and
        return op.match(new JassOp.Matcher<Integer>() {

            @Override
            public Integer case_JassOpDiv(@SuppressWarnings("null") JassOpDiv jassOpDiv) {
                return 4;
            }

            @Override
            public Integer case_JassOpMod(@SuppressWarnings("null") JassOpMod jassOpMod) {
                return 4;
            }

            @Override
            public Integer case_JassOpLess(@SuppressWarnings("null") JassOpLess jassOpLess) {
                return 2;
            }

            @Override
            public Integer case_JassOpAnd(@SuppressWarnings("null") JassOpAnd jassOpAnd) {
                return 0;
            }

            @Override
            public Integer case_JassOpUnequals(@SuppressWarnings("null") JassOpUnequals jassOpUnequals) {
                return 2;
            }

            @Override
            public Integer case_JassOpGreaterEq(@SuppressWarnings("null") JassOpGreaterEq jassOpGreaterEq) {
                return 2;
            }

            @Override
            public Integer case_JassOpMinus(@SuppressWarnings("null") JassOpMinus jassOpMinus) {
                return 3;
            }

            @Override
            public Integer case_JassOpMult(@SuppressWarnings("null") JassOpMult jassOpMult) {
                return 4;
            }

            @Override
            public Integer case_JassOpGreater(@SuppressWarnings("null") JassOpGreater jassOpGreater) {
                return 2;
            }

            @Override
            public Integer case_JassOpPlus(@SuppressWarnings("null") JassOpPlus jassOpPlus) {
                return 3;
            }

            @Override
            public Integer case_JassOpLessEq(@SuppressWarnings("null") JassOpLessEq jassOpLessEq) {
                return 2;
            }

            @Override
            public Integer case_JassOpOr(@SuppressWarnings("null") JassOpOr jassOpOr) {
                return 1;
            }

            @Override
            public Integer case_JassOpEquals(@SuppressWarnings("null") JassOpEquals jassOpEquals) {
                return 2;
            }

            @Override
            public Integer case_JassOpNot(@SuppressWarnings("null") JassOpNot jassOpNot) {
                return 5;
            }
        });
    }


    public String printProg() {
        StringBuilder sb = new StringBuilder();
        printProg(sb);
        return sb.toString();
    }

    public static void printTypeDef(JassTypeDef jassTypeDef,
                                    StringBuilder sb, boolean withSpace2) {
        sb.append("type ");
        sb.append(jassTypeDef.getName());
        sb.append(" extends ");
        sb.append(jassTypeDef.getExt());
        sb.append("\n");
    }

    public static void printNative(JassNative jassNative,
                                   StringBuilder sb, boolean withSpace) {
        sb.append("native ");
        sb.append(jassNative.getName());
        sb.append(" takes ");
        if (jassNative.getParams().size() == 0) {
            sb.append("nothing");
        } else {
            sb.append(printParams(jassNative.getParams(), withSpace));
        }
        sb.append(" returns ");
        sb.append(jassNative.getReturnType());
        sb.append("\n");

    }

}
