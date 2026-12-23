package de.peeeq.wurstscript.validation.controlflow;

import de.peeeq.datastructures.GraphInterpreter;
import de.peeeq.wurstscript.ast.AstElementWithBody;
import de.peeeq.wurstscript.ast.WStatement;
import de.peeeq.wurstscript.utils.Utils;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

import java.util.*;

/**
 * An optimized forward execution driver for dataflow analysis that uses
 * Strongly Connected Components (SCCs) to structure the analysis.
 *
 * The algorithm works as follows:
 * 1.  The control flow graph (CFG) of the function is built.
 * 2.  The CFG is decomposed into its Strongly Connected Components.
 * 3.  The graph of the SCCs (a Directed Acyclic Graph) is topologically sorted.
 * 4.  The analysis is performed on each SCC in topological order.
 * 5.  For each SCC, a local worklist algorithm iterates until a fixed-point is reached for all statements *within that component*.
 *
 * This approach is highly efficient because it "contains" the iterative analysis within loops (which form SCCs).
 * State changes only propagate within the current SCC until it stabilizes, before moving to the next component.
 * This dramatically reduces the number of redundant merge operations that plague a simple worklist algorithm on large functions.
 */
public class SccForwardExecution<T, Target extends AstElementWithBody> {

    private final ForwardMethod<T, Target> method;
    private final Target f;
    private final Map<WStatement, T> finalValues;

    public SccForwardExecution(Target f, ForwardMethod<T, Target> method) {
        this.f = f;
        this.method = method;
        this.method.setFuncDef(f);
        this.finalValues = new Object2ObjectOpenHashMap<>();
    }

    public void execute() {
        if (f.getBody().isEmpty()) {
            return;
        }
        if (isStraightLine()) {
            T value = method.startValue();
            for (WStatement statement : f.getBody()) {
                value = method.calculate(statement, method.merge(Collections.singleton(value)));
            }
            method.checkFinal(method.merge(Collections.singleton(value)));
            return;
        }

        // 1. Collect all statements (nodes) in the control flow graph
        List<WStatement> allNodes = getAllStatements();
        if (allNodes.isEmpty()) {
            return;
        }

        // 2. Decompose the CFG into Strongly Connected Components
        GraphInterpreter<WStatement> graphInterpreter = new GraphInterpreter<>() {
            @Override
            protected Collection<WStatement> getIncidentNodes(WStatement t) {
                return t.attrNextStatements();
            }
        };
        List<List<WStatement>> sccs = graphInterpreter.findStronglyConnectedComponents(allNodes);

        // 3. The SCC algorithm outputs components in reverse topological order, so we need to reverse them
        Collections.reverse(sccs);

        // 4. Analyze each SCC in topological order
        for (List<WStatement> scc : sccs) {
            // Nodes are popped from the SCC stack in reverse discovery order.
            // Restore forward CFG order so facts propagate through the component
            // without requiring a separate pass for nearly every statement.
            Collections.reverse(scc);
            if (!analyzeComponent(scc)) {
                return;
            }
        }


        // 5. Run the final check on the state of the last statement(s)
        List<WStatement> finalStmts = findFinalStatements(allNodes);
        T finalState = method.merge(get(finalStmts));
        method.checkFinal(finalState);
    }

    /** Check the actual edges before calculating any facts. A return can jump over statements,
     * and a loop with one successor can still have a back edge. */
    private boolean isStraightLine() {
        var body = f.getBody();
        if (!body.get(0).attrPreviousStatements().isEmpty()) {
            return false;
        }
        for (int i = 1; i < body.size(); i++) {
            WStatement from = body.get(i - 1);
            WStatement to = body.get(i);
            List<WStatement> next = from.attrNextStatements();
            if (next.size() != 1 || next.get(0) != to) {
                return false;
            }
            List<WStatement> previous = to.attrPreviousStatements();
            if (previous.size() != 1 || previous.get(0) != from) {
                return false;
            }
        }
        return body.get(body.size() - 1).attrNextStatements().isEmpty();
    }

    private boolean analyzeComponent(List<WStatement> scc) {
        if (scc.size() == 1) {
            WStatement s = scc.get(0);
            if (!s.attrNextStatements().contains(s)) {
                finalValues.put(s, method.calculate(s, method.merge(get(s.attrPreviousStatements()))));
                return true;
            }
        }
        Queue<WStatement> worklist = new ArrayDeque<>(scc);
        Set<WStatement> queued = new ObjectOpenHashSet<>(scc);
        Set<WStatement> componentMembers = new ObjectOpenHashSet<>(scc);

        int iterations = 0;
        int maxIterations = scc.size() * scc.size() + 100; // Heuristic limit to prevent infinite loops

        while (!worklist.isEmpty()) {
            if (iterations++ > maxIterations) {
                f.addError("Internal compiler error: " + method.getClass().getSimpleName()
                    + " did not converge while analyzing " + Utils.printElement(f)
                    + " (component size " + scc.size() + ", " + iterations
                    + " worklist iterations). Further dataflow checks for this body were skipped.");
                return false;
            }

            WStatement s = worklist.poll();
            queued.remove(s);

            // Merge states from all predecessors
            Collection<T> predecessorStates = get(s.attrPreviousStatements());
            T incoming = method.merge(predecessorStates);

            T oldVal = finalValues.get(s);
            T newVal = method.calculate(s, incoming);

            if (oldVal == null || !method.equality(oldVal, newVal)) {
                finalValues.put(s, newVal);

                // If the value changed, add successors within the same SCC to the worklist
                for (WStatement succ : s.attrNextStatements()) {
                    if (componentMembers.contains(succ) && queued.add(succ)) {
                        worklist.add(succ);
                    }
                }
            }
        }
        return true;
    }

    private List<WStatement> getAllStatements() {
        List<WStatement> allNodes = new ArrayList<>();
        Queue<WStatement> todo = new ArrayDeque<>();
        Set<WStatement> visited = new ObjectOpenHashSet<>();

        if (!f.getBody().isEmpty()) {
            todo.add(f.getBody().get(0));
            visited.add(f.getBody().get(0));
        }

        while (!todo.isEmpty()) {
            WStatement s = todo.poll();
            allNodes.add(s);
            for (WStatement next : s.attrNextStatements()) {
                if (visited.add(next)) {
                    todo.add(next);
                }
            }
        }
        return allNodes;
    }

    private List<WStatement> findFinalStatements(List<WStatement> allNodes) {
        List<WStatement> result = new ArrayList<>();
        for (WStatement s : allNodes) {
            if (s.attrNextStatements().isEmpty()) {
                result.add(s);
            }
        }
        return result;
    }

    private Collection<T> get(List<WStatement> statements) {
        if (statements.isEmpty()) {
            // If there are no predecessors (e.g., the first statement), start with the initial value.
            return Collections.singleton(method.startValue());
        }
        Collection<T> result = new ArrayList<>(statements.size());
        for (WStatement s : statements) {
            result.add(get(s));
        }
        return result;
    }

    private T get(WStatement s) {
        T t = finalValues.get(s);
        if (t == null) {
            // If a statement hasn't been processed yet, use the initial value
            return method.startValue();
        }
        return t;
    }
}
