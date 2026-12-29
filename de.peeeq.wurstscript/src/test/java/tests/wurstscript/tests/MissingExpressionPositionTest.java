package tests.wurstscript.tests;

import de.peeeq.wurstscript.parser.MissingExpressionPosition;
import de.peeeq.wurstscript.parser.WPos;
import org.antlr.v4.runtime.CommonToken;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.TerminalNodeImpl;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

public class MissingExpressionPositionTest {
    private static final WPos SOURCE = new WPos("input", null, 0, 20);

    @Test
    public void findsTokensOutsideTheEmptyRule() {
        ParserRuleContext root = new ParserRuleContext();
        CommonToken left = new CommonToken(0);
        left.setStopIndex(4);
        root.addChild(new TerminalNodeImpl(left));
        ParserRuleContext wrapper = child(root);
        ParserRuleContext missing = child(wrapper);
        ParserRuleContext right = child(root);
        CommonToken next = new CommonToken(0);
        next.setStartIndex(10);
        right.start = next;

        WPos position = MissingExpressionPosition.betweenNeighbors(missing, SOURCE);
        assertEquals(position.getLeftPos(), 5);
        assertEquals(position.getRightPos(), 10);
    }

    @Test
    public void keepsOriginalBoundsWhereThereIsNoNeighbor() {
        ParserRuleContext root = new ParserRuleContext();
        ParserRuleContext first = child(root);
        CommonToken middle = new CommonToken(0);
        middle.setStartIndex(6);
        middle.setStopIndex(8);
        root.addChild(new TerminalNodeImpl(middle));
        ParserRuleContext last = child(root);

        WPos before = MissingExpressionPosition.betweenNeighbors(first, SOURCE);
        assertEquals(before.getLeftPos(), 0);
        assertEquals(before.getRightPos(), 6);
        WPos after = MissingExpressionPosition.betweenNeighbors(last, SOURCE);
        assertEquals(after.getLeftPos(), 9);
        assertEquals(after.getRightPos(), 20);
    }

    private static ParserRuleContext child(ParserRuleContext parent) {
        ParserRuleContext child = new ParserRuleContext(parent, -1);
        parent.addChild(child);
        return child;
    }
}
