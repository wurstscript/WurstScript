package de.peeeq.wurstscript.attributes;

import de.peeeq.wurstscript.ast.*;
import de.peeeq.wurstscript.attributes.names.FuncLink;
import de.peeeq.wurstscript.attributes.names.NameLink;
import de.peeeq.wurstscript.attributes.names.OtherLink;
import de.peeeq.wurstscript.types.WurstType;
import de.peeeq.wurstscript.types.WurstTypeTypeParam;
import org.eclipse.jdt.annotation.Nullable;
import de.peeeq.wurstscript.types.WurstTypeBoundTypeParam;

public class AttrImplicitParameter {

    public static OptExpr getImplicitParameter(ExprMemberVar e) {
        return variableReceiver(e);
    }

    public static OptExpr getImplicitParameter(ExprMemberArrayVar e) {
        return variableReceiver(e);
    }

    public static OptExpr getImplicitParameter(ExprVarAccess e) {
        return variableReceiver(e);
    }

    public static OptExpr getImplicitParameter(ExprVarArrayAccess e) {
        return variableReceiver(e);
    }

    public static OptExpr getImplicitParameter(ExprFunctionCall e) {
        return getFunctionCallImplicitParameter(e, e.attrFuncLink(), true);
    }

    public static OptExpr getImplicitParameter(ExprMemberMethod e) {
        return getFunctionCallImplicitParameter(e, e.attrFuncLink(), true);
    }

    private static @Nullable Expr getImplicitParameterUsingLeft(HasReceiver e, boolean requiresReceiver) {
        if (e.getLeft().attrTyp().isStaticRef()) {
            // Module-instance qualifiers are static references, but a final dynamic member in an
            // access such as object.Module.member still uses object as its receiver.
            if (requiresReceiver && e.getLeft() instanceof HasReceiver qualifiedLeft) {
                return getImplicitParameterUsingLeft(qualifiedLeft, true);
            }
            return null;
        }
        return e.getLeft();
    }

    /**
     * True for a call whose receiver is a bounded type parameter standing for itself, as in
     * {@code T.toIndex(x)}. Such a call resolves through the type class instance chosen for T and
     * therefore takes no implicit {@code this}.
     */
    public static boolean isTypeClassDispatch(Element e) {
        if (!(e instanceof HasReceiver hasReceiver)) {
            return false;
        }
        Expr left = hasReceiver.getLeft();
        if (left == null) {
            return false;
        }
        WurstType leftType = left.attrTyp();
        if (leftType instanceof WurstTypeTypeParam tp) {
            return tp.isStaticRef();
        }
        // A parameter of a module instantiation denotes the argument bound to it, so the receiver is
        // a binding rather than the parameter itself. It still names a type parameter, which is what
        // makes this a dispatch.
        return leftType instanceof WurstTypeBoundTypeParam bound && bound.isStaticRef();
    }

    static OptExpr getFunctionCallImplicitParameter(FunctionCall e, @Nullable FuncLink calledFunc, boolean showError) {
        if (e instanceof HasReceiver hasReceiver) {
            boolean requiresReceiver = calledFunc != null
                && (calledFunc.getDef().attrIsDynamicClassMember()
                    || calledFunc.getDef() instanceof ExtensionFuncDef);
            Expr res = getImplicitParameterUsingLeft(hasReceiver, requiresReceiver);
            if (res != null) {
                if (showError && calledFunc != null && !requiresReceiver) {
                    e.addError("Cannot call static method " + e.getFuncName() + " on an object.");
                }
                return res;
            }
        }
        if (calledFunc == null || isTypeClassDispatch(e) || !calledFunc.getDef().attrIsDynamicClassMember()) {
            return Ast.NoExpr();
        }
        if (!e.attrIsDynamicContext()) {
            if (showError) {
                e.addError("Cannot call dynamic function " + e.getFuncName() + " from static context.");
            }
            return Ast.NoExpr();
        }
        ExprThis receiver = implicitThis(e);
        if (showError && !receiver.attrTyp().isSubtypeOf(calledFunc.getReceiverType(), e)) {
            e.addError("Cannot access dynamic function " + e.getFuncName() + " from context of type " +
                    receiver.attrTyp() + ".");
        }
        return receiver;
    }

    private static OptExpr variableReceiver(NameRef e) {
        NameLink link = e.attrNameLink();
        if (e instanceof HasReceiver member) {
            boolean dynamic = link != null && link.getDef() instanceof VarDef variable
                    && variable.attrIsDynamicClassMember();
            Expr explicit = getImplicitParameterUsingLeft(member, dynamic);
            if (explicit != null) {
                return explicit;
            }
        }
        if (link == null || link instanceof OtherLink || !(link.getDef() instanceof VarDef variable)
                || !variable.attrIsDynamicClassMember()) {
            return Ast.NoExpr();
        }
        if (!e.attrIsDynamicContext()) {
            e.addError("Cannot access dynamic variable " + variable.getName() + " from static context.");
            return Ast.NoExpr();
        }
        ExprThis receiver = implicitThis(e);
        WurstType thisType = receiver.attrTyp();
        if (!link.receiverCompatibleWith(thisType, e)) {
            e.addError("Cannot access dynamic variable " + variable.getName() + " from context of type " +
                    thisType + ".");
        }
        return receiver;
    }

    private static ExprThis implicitThis(Expr e) {
        ExprThis receiver = Ast.ExprThis(e.getSource());
        receiver.setParent(e);
        return receiver;
    }
}
