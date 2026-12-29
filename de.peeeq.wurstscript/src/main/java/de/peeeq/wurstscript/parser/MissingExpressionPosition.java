package de.peeeq.wurstscript.parser;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.eclipse.jdt.annotation.Nullable;

public final class MissingExpressionPosition {
    private MissingExpressionPosition() {
    }

    /** Span the gap between adjacent tokens, keeping the original bounds at either end of the input. */
    public static WPos betweenNeighbors(@Nullable ParserRuleContext context, WPos source) {
        ParseTree left = neighbor(context, -1);
        if (left != null) {
            // ANTLR's stop index is inclusive, WPos uses a half-open range.
            source = source.withLeftPos(stopIndex(left) + 1);
        }
        ParseTree right = neighbor(context, 1);
        if (right != null) {
            source = source.withRightPos(startIndex(right));
        }
        return source;
    }

    private static @Nullable ParseTree neighbor(@Nullable ParserRuleContext context, int step) {
        if (context == null || context.getParent() == null) {
            return null;
        }
        ParserRuleContext parent = context.getParent();
        for (int i = 0; i < parent.getChildCount(); i++) {
            if (parent.getChild(i) == context) {
                int next = i + step;
                if (next >= 0 && next < parent.getChildCount()) {
                    return parent.getChild(next);
                }
                // At the edge of a rule the adjacent token belongs to an enclosing rule.
                return neighbor(parent, step);
            }
        }
        return null;
    }

    private static int startIndex(ParseTree tree) {
        if (tree instanceof ParserRuleContext rule) {
            return rule.getStart().getStartIndex();
        } else if (tree instanceof TerminalNode token) {
            return token.getSymbol().getStartIndex();
        }
        throw new Error("unhandled case: " + tree.getClass() + "  // " + tree);
    }

    private static int stopIndex(ParseTree tree) {
        if (tree instanceof ParserRuleContext rule) {
            return rule.getStop().getStopIndex();
        } else if (tree instanceof TerminalNode token) {
            return token.getSymbol().getStopIndex();
        }
        throw new Error("unhandled case: " + tree.getClass() + "  // " + tree);
    }
}
