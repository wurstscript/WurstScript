package de.peeeq.wurstscript.validation;

import com.google.common.collect.*;
import de.peeeq.wurstscript.CompilerIntrinsics;
import de.peeeq.wurstscript.HotReloadHooks;
import de.peeeq.wurstscript.WLogger;
import de.peeeq.wurstscript.WurstOperator;
import de.peeeq.wurstscript.ast.*;
import de.peeeq.wurstscript.attributes.AttrFuncDef;
import de.peeeq.wurstscript.attributes.CofigOverridePackages;
import de.peeeq.wurstscript.attributes.CompileError;
import de.peeeq.wurstscript.attributes.ConfigFunctionMatcher;
import de.peeeq.wurstscript.attributes.ImplicitFuncs;
import de.peeeq.wurstscript.attributes.OverloadingResolver;
import de.peeeq.wurstscript.attributes.names.DefLink;
import de.peeeq.wurstscript.attributes.names.FuncLink;
import de.peeeq.wurstscript.attributes.names.NameLink;
import de.peeeq.wurstscript.attributes.names.NameResolution;
import de.peeeq.wurstscript.attributes.names.OtherLink;
import de.peeeq.wurstscript.attributes.names.VarLink;
import de.peeeq.wurstscript.types.*;
import de.peeeq.wurstscript.utils.Utils;
import de.peeeq.wurstscript.validation.controlflow.DataflowAnomalyAnalysis;
import de.peeeq.wurstscript.validation.controlflow.ReturnsAnalysis;
import io.vavr.Tuple2;
import org.eclipse.jdt.annotation.Nullable;

import java.util.*;

import static de.peeeq.wurstscript.attributes.SmallHelpers.superArgs;

/**
 * this class validates a wurstscript program
 * <p>
 * it has visit methods for different elements in the AST and checks whether
 * these are correct
 * <p>
 * the validation phase might not find all errors, code transformation and
 * optimization phases might detect other errors because they do a more
 * sophisticated analysis of the program
 * <p>
 * also note that many cases are already caught by the calculation of the
 * attributes
 */
public class WurstValidator {
    private enum Phase { LIGHT, HEAVY }
    private Phase phase = Phase.LIGHT;
    private boolean isHeavy() { return phase == Phase.HEAVY; }


    private final ArrayList<FunctionLike> heavyFunctions = new ArrayList<>();
    private final ArrayList<ExprStatementsBlock> heavyBlocks = new ArrayList<>();

    private final WurstModel prog;
    private final Multimap<WScope, WScope> calledFunctions = HashMultimap.create();
    private @Nullable Element lastElement = null;
    private final HashSet<String> trveWrapperFuncs = new HashSet<>();
    private final HashMap<String, HashSet<FunctionCall>> wrapperCalls = new HashMap<>();
    private final Map<ClassDef, Map<GlobalVarDef, Integer>> classVarInitOrderCache = new HashMap<>();
    private final Map<GlobalVarDef, Boolean> guaranteedClassFieldInitCache = new IdentityHashMap<>();
    private final Map<GlobalVarDef, List<GlobalVarDef>> moduleFieldCopiesCache = new IdentityHashMap<>();
    private NamePreservation.@Nullable RuntimeNameIndex runtimeNameIndex;
    private boolean moduleFieldCopiesIndexed;

    /**
     * When true, the build targets a legacy patch (pre-1.24) whose Blizzard-provided
     * Jass contains return-type mismatches the Jass VM tolerates. Such mismatches in
     * input Jass are reported as warnings instead of errors.
     */
    private final boolean legacyJassTypeChecks;
    private final Collection<CompilationUnit> compilationUnits;

    public WurstValidator(WurstModel root) {
        this(root, false);
    }

    public WurstValidator(WurstModel root, boolean legacyJassTypeChecks) {
        this(root, legacyJassTypeChecks, root);
    }

    public WurstValidator(WurstModel root, boolean legacyJassTypeChecks, Collection<CompilationUnit> compilationUnits) {
        this.prog = root;
        this.legacyJassTypeChecks = legacyJassTypeChecks;
        this.compilationUnits = compilationUnits;
    }

    public void validate(Collection<CompilationUnit> toCheck) {
        try {
            heavyFunctions.clear();
            heavyBlocks.clear();
            guaranteedClassFieldInitCache.clear();
            moduleFieldCopiesCache.clear();
            moduleFieldCopiesIndexed = false;
            wrapperCalls.clear();
            prepareNamePreservation();

            lightValidation(toCheck);

            heavyValidation();

            prog.getErrorHandler().setProgress("Post checks");
            postChecks(toCheck);

        } catch (RuntimeException e) {
            WLogger.severe(e);
            Element le = lastElement;
            if (le != null) {
                le.addError("Encountered compiler bug near element " + Utils.printElement(le) + ":\n"
                    + Utils.printException(e));
            } else {
                throw e;
            }
        }
    }

    private void heavyValidation() {
        // ===== Phase 2: HEAVY (process only collected targets) =====
        phase = Phase.HEAVY;
        prog.getErrorHandler().setProgress("Validation (control-flow + dataflow)");

        // functions: returns + DFA + reachability walk inside the function body
        for (FunctionLike f : heavyFunctions) {
            // returns + DFA
            checkUninitializedVars(f);

            // reachability: walk only the function body statements
            Element body = (f instanceof FunctionImplementation functionImplementation)
                ? functionImplementation.getBody()
                : f; // closures use ExprStatementsBlock path below
            walkReachability(body);
        }

        // closure blocks collected for DFA
        for (ExprStatementsBlock b : heavyBlocks) {
            new DataflowAnomalyAnalysis(false).execute(b);
            walkReachability(b);
        }
    }

    private void lightValidation(Collection<CompilationUnit> toCheck) {
        // ===== Phase 1: LIGHT (all regular checks, collect heavy targets) =====
        phase = Phase.LIGHT;
        prog.getErrorHandler().setProgress("Validation (light)");

        for (CompilationUnit cu : toCheck) {
            walkTree(cu);
        }
    }

    /** Visit only statements under root and run checkReachability where applicable. */
    private void walkReachability(Element root) {
        // fast local traversal; no other checks
        Deque<Element> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Element e = stack.pop();
            if (e instanceof WStatement wStatement) {
                checkReachability(wStatement);
            }
            for (int i = e.size() - 1; i >= 0; i--) {
                stack.push(e.get(i));
            }
        }
    }



    /**
     * checks done after walking the tree
     */
    private void postChecks(Collection<CompilationUnit> toCheck) {
        checkUnusedImports(toCheck);
        ValidateGlobalsUsage.checkGlobalsUsage(toCheck);
        ValidateClassMemberUsage.checkClassMembers(toCheck);
        ValidateLocalUsage.checkLocalsUsage(toCheck);

        for (String wrapper : trveWrapperFuncs) {
            if (wrapperCalls.containsKey(wrapper)) {
                for (FunctionCall call : wrapperCalls.get(wrapper)) {
                    if (call.getArgs().size() > 1 && call.getArgs().get(1) instanceof ExprStringVal) {
                        ExprStringVal varName = (ExprStringVal) call.getArgs().get(1);
                        preserveVariableName(varName.getValS());
                        WLogger.info("keep: " + varName.getValS());
                    } else {
                        call.addError("Map contains TriggerRegisterVariableEvent with non-constant arguments. Can't be optimized.");
                    }
                }
            }
        }
    }

    private void checkUnusedImports(Collection<CompilationUnit> toCheck) {
        for (CompilationUnit cu : toCheck) {
            for (WPackage p : cu.getPackages()) {
                checkUnusedImports(p);
            }
        }
    }

    private void checkUnusedImports(WPackage p) {
        Set<PackageOrGlobal> used = Sets.newLinkedHashSet();

        collectUsedPackages(used, p.getElements());


        // contributed packages for each import
        Map<WImport, Set<WPackage>> contributions = new HashMap<>();
        for (WImport imp : p.getImports()) {
            Set<WPackage> contributedPackages = contributedPackages(imp.attrImportedPackage(), used, new HashSet<>());
            contributions.put(imp, contributedPackages);
        }

        // check for imports, which only contribute a subset of some other
        // import
        for (WImport imp : p.getImports()) {
            if (imp.attrImportedPackage() == null || imp.getIsPublic() || imp.getPackagename().equals("Wurst")) {
                continue;
            }
            Set<WPackage> impContributions = contributions.get(imp);
            if (impContributions.isEmpty()) {
                imp.addWarning("The import " + imp.getPackagename() + " is never used");
            } else {
                for (WImport imp2 : p.getImports()) {
                    if (imp == imp2) {
                        continue;
                    }
                    if (contributions.get(imp2).containsAll(impContributions)) {
                        imp.addWarning("The import " + imp.getPackagename()
                                + " can be removed, because it is already included in " + imp2.getPackagename() + ".");
                        break;
                    }

                }
            }
        }
    }

    private Set<WPackage> contributedPackages(WPackage p, Set<PackageOrGlobal> used, Set<WPackage> visited) {
        if (p == null) {
            return Collections.emptySet();
        }
        visited.add(p);
        Set<WPackage> result = new HashSet<>();
        if (used.contains(p)) {
            result.add(p);
        }
        for (WImport imp : p.getImports()) {
            WPackage imported = imp.attrImportedPackage();
            if (imp.getPackagename().equals("Wurst") || visited.contains(imported)) {
                continue;
            }
            if (imp.getIsPublic()) {
                result.addAll(contributedPackages(imported, used, visited));
            }
        }
        return result;
    }

    private WPackage getConfiguredPackage(Element e) {
        PackageOrGlobal p = e.attrNearestPackage();
        if(p instanceof WPackage) {
            if (p.getModel().attrConfigOverridePackages().containsValue(p)) {
                for(WPackage k : p.getModel().attrConfigOverridePackages().keySet()) {
                    if(p.getModel().attrConfigOverridePackages().get(k).equals(p)) {
                        return k;
                    }
                }
            }
        }
        return null;
    }

    private void collectUsedPackages(Set<PackageOrGlobal> used, Element root) {
        ArrayDeque<Object> stack = new ArrayDeque<>();
        // Push (element, visited=false). Boolean marks "post" processing.
        stack.push(Boolean.FALSE);
        stack.push(root);

        while (!stack.isEmpty()) {
            Element e = (Element) stack.pop();
            boolean visited = (Boolean) stack.pop();

            if (!visited) {
                // schedule post-visit
                stack.push(Boolean.TRUE);
                stack.push(e);

                // push children for pre-visit (so they’re processed before e)
                for (int i = e.size() - 1; i >= 0; i--) {
                    Element c = e.get(i);
                    stack.push(Boolean.FALSE);
                    stack.push(c);
                }
                continue;
            }

            // === post-order node work (same as your original) ===
            if (e instanceof FuncRef fr) {
                FuncLink link = fr.attrFuncLink();
                if (link != null) {
                    used.add(link.getDef().attrNearestPackage());
                    if (link.getDef().attrHasAnnotation("@config")) {
                        WPackage configPackage = getConfiguredPackage(link.getDef());
                        if (configPackage != null) {
                            used.add(configPackage);
                        }
                    }
                }
            }

            if (e instanceof NameRef nr) {
                NameLink def = nr.attrNameLink();
                if (def != null && !(def instanceof OtherLink)) {
                    used.add(def.getDef().attrNearestPackage());
                    if (def.getDef().attrHasAnnotation("@config")) {
                        WPackage configPackage = getConfiguredPackage(def.getDef());
                        if (configPackage != null) {
                            used.add(configPackage);
                        }
                    }
                }
            }

            if (e instanceof TypeRef t) {
                TypeDef def = t.attrTypeDef();
                if (def != null) {
                    used.add(def.attrNearestPackage());
                }
            }

            if (e instanceof ExprBinary binop) {
                FuncLink def = binop.attrFuncLink();
                if (def != null) {
                    used.add(def.getDef().attrNearestPackage());
                }
                if (def == null) {
                    FuncLink leftConversion = AttrFuncDef.implicitToStringForConcatOperand(binop, binop.getLeft());
                    if (leftConversion != null) {
                        used.add(leftConversion.getDef().attrNearestPackage());
                    }
                    FuncLink rightConversion = AttrFuncDef.implicitToStringForConcatOperand(binop, binop.getRight());
                    if (rightConversion != null) {
                        used.add(rightConversion.getDef().attrNearestPackage());
                    }
                }
            }

            if (e instanceof Expr expr) {
                WurstType typ = expr.attrTyp();
                if (typ instanceof WurstTypeNamedScope ns) {
                    NamedScope def = ns.getDef();
                    if (def != null) {
                        used.add(def.attrNearestPackage());
                    }
                } else if (typ instanceof WurstTypeTuple wurstTypeTuple) {
                    TupleDef def = wurstTypeTuple.getTupleDef();
                    used.add(def.attrNearestPackage());
                }
            }

            if (e instanceof ModuleUse mu) {
                @Nullable ModuleDef def = mu.attrModuleDef();
                if (def != null) {
                    used.add(def.attrNearestPackage());
                }
            }
        }
    }


    private void walkTree(Element root) {
        ArrayDeque<Element> stack = new ArrayDeque<>();
        stack.push(root);

        while (!stack.isEmpty()) {
            Element e = stack.pop();
            lastElement = e;
            check(e);
            lastElement = null;

            // left→right order: push in reverse
            for (int i = e.size() - 1; i >= 0; i--) {
                stack.push(e.get(i));
            }
        }
    }

    private void check(Element e) {
        try {
            if (e instanceof Annotation annotation)
                checkAnnotation(annotation);
            if (e instanceof AstElementWithTypeParameters astElementWithTypeParameters)
                checkTypeParameters(astElementWithTypeParameters);
            if (e instanceof AstElementWithNameId astElementWithNameId)
                checkName(astElementWithNameId);
            if (e instanceof ClassDef classDef) {
                checkAbstractMethods(classDef);
                checkSubInterfaceDefaultConflicts(classDef);
                visit(classDef);
            }
            if (e instanceof ClassOrModule classOrModule)
                checkConstructorsUnique(classOrModule);
            if (e instanceof InstanceDecl instanceDecl)
                checkInstanceDecl(instanceDecl);
            if (e instanceof TypeParamDef typeParamDef)
                checkTypeParamBounds(typeParamDef);
            if (e instanceof StmtCall stmtCall)
                checkCallBounds(stmtCall);
            if (e instanceof CompilationUnit compilationUnit)
                checkPackageName(compilationUnit);
            if (e instanceof ConstructorDef constructorDef) {
                checkConstructor(constructorDef);
                checkThisConstructorCall(constructorDef);
                checkConstructorSuperCall(constructorDef);
            }
            if (e instanceof ExprBinary exprBinary)
                visit(exprBinary);
            if (e instanceof ExprClosure exprClosure)
                checkClosure(exprClosure);
            if (e instanceof ExprEmpty exprEmpty)
                checkExprEmpty(exprEmpty);
            if (e instanceof ExprIntVal exprIntVal)
                checkIntVal(exprIntVal);
            if (e instanceof ExprFuncRef exprFuncRef)
                checkFuncRef(exprFuncRef);
            if (e instanceof ExprFunctionCall exprFunctionCall) {
                checkBannedFunctions(exprFunctionCall);
                visit(exprFunctionCall);
            }
            if (e instanceof ExprMemberMethod exprMemberMethod)
                visit(exprMemberMethod);
            if (e instanceof ExprMemberMethodQuestionDot exprMemberMethodQuestionDot)
                checkNullSafeAccess(exprMemberMethodQuestionDot);
            if (e instanceof ExprMemberVarQuestionDot exprMemberVarQuestionDot)
                checkNullSafeAccess(exprMemberVarQuestionDot);
            if (e instanceof ExprMemberVar exprMemberVar)
                checkMemberVar(exprMemberVar);
            if (e instanceof ExprMemberArrayVar exprMemberArrayVar)
                checkMemberArrayVar(exprMemberArrayVar);
            if (e instanceof ExprNewObject exprNewObject) {
                checkNewObj(exprNewObject);
                visit(exprNewObject);
            }
            if (e instanceof ExprNull exprNull)
                checkExprNull(exprNull);
            if (e instanceof ExprVarAccess exprVarAccess)
                visit(exprVarAccess);
            if (e instanceof ExprVarArrayAccess exprVarArrayAccess)
                checkArrayAccess(exprVarArrayAccess);
            if (e instanceof ExtensionFuncDef extensionFuncDef)
                visit(extensionFuncDef);
            if (e instanceof FuncDef funcDef)
                visit(funcDef);
            if (e instanceof FuncRef funcRef)
                checkFuncRef(funcRef);
            if (e instanceof FunctionLike functionLike)
                checkUninitializedVars(functionLike);
            if (e instanceof GlobalVarDef globalVarDef)
                visit(globalVarDef);
            if (e instanceof HasModifier hasModifier)
                checkModifiers(hasModifier);
            if (e instanceof HasTypeArgs hasTypeArgs)
                checkTypeBinding(hasTypeArgs);
            if (e instanceof InterfaceDef interfaceDef)
                checkInterfaceDef(interfaceDef);
            if (e instanceof LocalVarDef localVarDef) {
                checkLocalShadowing(localVarDef);
                visit(localVarDef);
            }
            if (e instanceof Modifiers modifiers)
                visit(modifiers);
            if (e instanceof ModuleDef moduleDef)
                visit(moduleDef);
            if (e instanceof NameDef nameDef) {
                nameDefsMustNotBeNamedAfterJassNativeTypes(nameDef);
                checkConfigOverride(nameDef);
            }
            if (e instanceof NameRef nameRef) {
                checkImplicitParameter(nameRef);
                checkNameRef(nameRef);
            }
            if (e instanceof StmtCall stmtCall)
                checkCall(stmtCall);
            if (e instanceof ExprDestroy exprDestroy)
                visit(exprDestroy);
            if (e instanceof StmtForRange stmtForRange)
                checkForRange(stmtForRange);
            if (e instanceof StmtIf stmtIf)
                visit(stmtIf);
            if (e instanceof StmtReturn stmtReturn)
                visit(stmtReturn);
            if (e instanceof StmtSet stmtSet)
                checkStmtSet(stmtSet);
            if (e instanceof StmtWhile stmtWhile)
                visit(stmtWhile);
            if (e instanceof SwitchStmt switchStmt)
                checkSwitch(switchStmt);
            if (e instanceof TypeExpr typeExpr)
                checkTypeExpr(typeExpr);
            if (e instanceof TypeExprArray typeExprArray)
                checkCodeArrays(typeExprArray);
            if (e instanceof TupleDef tupleDef)
                checkTupleDef(tupleDef);
            if (e instanceof VarDef varDef)
                checkVarDef(varDef);
            if (e instanceof WImport wImport)
                visit(wImport);
            if (e instanceof WPackage wPackage)
                checkPackage(wPackage);
            if (e instanceof WParameter wParameter) {
                checkParameter(wParameter);
                visit(wParameter);
            }
            if (e instanceof WScope wScope)
                checkForDuplicateNames(wScope);
            if (isHeavy() && e instanceof WStatement wStatement)
                checkReachability(wStatement);
            if (e instanceof WurstModel wurstModel)
                checkForDuplicatePackages(wurstModel);
            if (e instanceof WStatements wStatements) {
                checkForInvalidStmts(wStatements);
                checkForEmptyBlocks(wStatements);
            }
            if (e instanceof StmtExitwhen stmtExitwhen)
                visit(stmtExitwhen);
            if (e instanceof StmtContinue stmtContinue)
                visit(stmtContinue);
        } catch (CyclicDependencyError cde) {
            cde.printStackTrace();
            Element element = cde.getElement();
            String attr = cde.getAttributeName().replaceFirst("^attr", "");
            WLogger.info(Utils.printElementWithSource(Optional.of(element))
                + " depends on itself when evaluating attribute "
                + attr);
            WLogger.info(cde);
            throw new CompileError(element.attrSource(),
                    Utils.printElement(element) + " depends on itself when evaluating attribute " + attr);
        }
    }

    private void checkAbstractMethods(ClassDef c) {
        ImmutableMultimap<String, DefLink> nameLinks = c.attrNameLinks();
        if (!c.attrIsAbstract()) {
            StringBuilder toImplement = new StringBuilder();
            // should have no abstract methods
            for (DefLink link : nameLinks.values()) {
                NameDef f = link.getDef();
                if (f.attrIsAbstract()) {
                    if (f.attrNearestStructureDef() == c) {
                        Element loc = f;
                        for (Modifier m : f.getModifiers()) {
                            if (m instanceof ModAbstract) {
                                Element x = m;
                                loc = x;
                                break;
                            }
                        }
                        loc.addError("Non-abstract class " + c.getName() + " cannot have abstract functions like " + f.getName());
                    } else if (link instanceof FuncLink abstractLink) {
                        if (!hasImplementationInHierarchy(c, abstractLink)) {
                            toImplement.append("\n    ");
                            toImplement.append(abstractLink.printFunctionTemplate());
                        }
                    }
                }
            }
            if (toImplement.length() > 0) {
                c.addError("Non-abstract class " + c.getName() + " must implement the following functions:" + toImplement);
            }
        }
    }

    private boolean hasImplementationInHierarchy(ClassDef c, FuncLink abstractFunc) {
        return findImplementationLink(c, abstractFunc) != null;
    }

    /**
     * The non-abstract implementation of {@code abstractFunc} which {@code c} runs, if any. For a method of an interface
     * which {@code c}'s superclass implements too, the superclass has settled it and {@code c} inherits that choice,
     * unless {@code c} declares the method itself. Otherwise it is a method of {@code c} or of a superclass, else the
     * default of a sub-interface ({@link #subInterfaceDefaults}). Where several sub-interface defaults compete, the
     * validator reports it ({@link #checkSubInterfaceDefaultConflicts}) and this is the first of them.
     */
    public static @Nullable FuncLink findImplementationLink(ClassDef c, FuncLink abstractFunc) {
        FuncLink best = findClassImplementationLink(c, abstractFunc);
        if (best != null && best.getDef().attrNearestClassDef() == c) {
            return best;
        }
        FuncLink inherited = settledBySuperclass(c, abstractFunc);
        if (inherited != null) {
            return inherited;
        }
        if (best == null) {
            List<FuncLink> defaults = subInterfaceDefaults(abstractFunc, interfaceMethods(c, abstractFunc.getName()));
            if (!defaults.isEmpty()) {
                best = defaults.get(0);
            }
        }
        return best;
    }

    /** The nearest non-abstract implementation of {@code abstractFunc} in {@code c} or one of its superclasses. */
    private static @Nullable FuncLink findClassImplementationLink(ClassDef c, FuncLink abstractFunc) {
        FuncLink best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (NameLink nameLink : c.attrNameLinks().get(abstractFunc.getName())) {
            if (!(nameLink instanceof FuncLink candidate)) {
                continue;
            }
            if (!WurstValidator.canOverride(candidate, abstractFunc, false)) {
                continue;
            }
            FunctionDefinition candidateDef = candidate.getDef();
            if (!(candidateDef instanceof FuncDef)) {
                continue;
            }
            if (candidateDef.attrIsAbstract()) {
                continue;
            }
            ClassDef owner = candidateDef.attrNearestClassDef();
            if (owner == null) {
                continue;
            }
            int distance = distanceToOwner(c, owner);
            if (distance == Integer.MAX_VALUE) {
                continue;
            }
            if (best == null || distance < bestDistance) {
                best = candidate;
                bestDistance = distance;
            }
        }
        return best;
    }

    /**
     * The implementation {@code c}'s superclass runs for {@code abstractFunc}, a method of an interface which the
     * superclass implements as well, or null when it does not implement the interface or has no implementation.
     */
    private static @Nullable FuncLink settledBySuperclass(ClassDef c, FuncLink abstractFunc) {
        WurstTypeClass superclass = c.attrTypC().extendedClass();
        if (superclass == null
            || !(abstractFunc.getDef().attrNearestStructureDef() instanceof InterfaceDef declaring)
            || supertypeDistance(superclass, declaring) == Integer.MAX_VALUE) {
            return null;
        }
        FunctionDefinition def = abstractFunc.getDef();
        DefLink bound = NameResolution.matchDefLinkReceiver(
            FuncLink.create(def, def.getParent().attrNearestScope()).withConfigDef(), superclass, def, false);
        return bound instanceof FuncLink superLink ? findImplementationLink(superclass.getClassDef(), superLink) : null;
    }

    /**
     * The default of a sub-interface which the class {@code c} takes for the interface method {@code f} in place of a
     * method it inherits from a class outside the interface, or null; the first one where several compete, which the
     * validator reports. Used by the translation ({@code InterfaceTranslator}), which lets such a default beat the
     * inherited method.
     */
    public static @Nullable FuncDef subInterfaceDefaultOf(ClassDef c, FuncDef f) {
        DefLink bound = NameResolution.matchDefLinkReceiver(
            FuncLink.create(f, f.getParent().attrNearestScope()).withConfigDef(), c.attrTypC(), f, false);
        if (!(bound instanceof FuncLink abstractFunc)) {
            return null;
        }
        List<FuncLink> defaults = subInterfaceDefaults(abstractFunc, interfaceMethods(c, f.getName()));
        return defaults.isEmpty() ? null : (FuncDef) defaults.get(0).getDef();
    }

    /**
     * The defaults which interfaces extending the interface of {@code abstractFunc} give it ({@code interface Shower
     * extends Showable} with a body for Showable's {@code show}, which overrides Showable's default if it has one),
     * among {@code links} and in their order. A default whose interface another candidate's interface extends is
     * overridden by that one and left out. More than one left is a conflict the class must resolve by overriding the
     * method, however far from the class each interface is. A default of an unrelated interface with the same
     * signature is not one.
     */
    private static List<FuncLink> subInterfaceDefaults(FuncLink abstractFunc, Iterable<? extends NameLink> links) {
        if (!(abstractFunc.getDef().attrNearestStructureDef() instanceof InterfaceDef declaring)) {
            return Collections.emptyList();
        }
        Map<InterfaceDef, FuncLink> candidates = new LinkedHashMap<>();
        for (NameLink nameLink : links) {
            if (!(nameLink instanceof FuncLink candidate)
                || !(candidate.getDef() instanceof FuncDef candidateDef)
                || candidateDef.attrIsAbstract()
                || !(candidateDef.attrNearestStructureDef() instanceof InterfaceDef owner)
                || owner == declaring
                || !WurstValidator.canOverride(candidate, abstractFunc, false)) {
                continue;
            }
            if (supertypeDistance(owner.attrTypI(), declaring) != Integer.MAX_VALUE) {
                candidates.putIfAbsent(owner, candidate);
            }
        }
        List<FuncLink> mostSpecific = new ArrayList<>();
        for (Map.Entry<InterfaceDef, FuncLink> candidate : candidates.entrySet()) {
            boolean overridden = false;
            for (InterfaceDef other : candidates.keySet()) {
                if (other != candidate.getKey()
                    && supertypeDistance(other.attrTypI(), candidate.getKey()) != Integer.MAX_VALUE) {
                    overridden = true;
                    break;
                }
            }
            if (!overridden) {
                mostSpecific.add(candidate.getValue());
            }
        }
        return mostSpecific;
    }

    /**
     * A class which takes a method of an interface from the defaults of several sub-interfaces, none of which extends
     * another, has no single implementation of it and must override it. A method the class inherits from a superclass
     * outside the interface does not settle it, because a default beats an inherited method
     * ({@code InterfaceTranslator}); a superclass which implements the interface itself does, whatever it runs.
     */
    private void checkSubInterfaceDefaultConflicts(ClassDef c) {
        if (c.attrIsAbstract()) {
            return;
        }
        WurstTypeClass classType = c.attrTypC();
        Set<String> reported = new HashSet<>();
        Set<InterfaceDef> visited = new HashSet<>();
        for (WurstTypeInterface superInterface : classType.transitiveSuperInterfaces()) {
            InterfaceDef interfaceDef = superInterface.getInterfaceDef();
            if (!visited.add(interfaceDef)) {
                continue;
            }
            for (FuncDef f : interfaceDef.getMethods()) {
                if (f.attrIsStatic() || f.attrIsPrivate()) {
                    continue;
                }
                FuncLink declaration = FuncLink.create(f, f.getParent().attrNearestScope()).withConfigDef();
                if (!(NameResolution.matchDefLinkReceiver(declaration, classType, f, false) instanceof FuncLink bound)) {
                    continue;
                }
                FuncLink implementation = findClassImplementationLink(c, bound);
                if ((implementation != null && implementation.getDef().attrNearestClassDef() == c)
                    || settledBySuperclass(c, bound) != null) {
                    continue;
                }
                // The interfaces' own methods, not the class's name links: an inherited class method hides the
                // defaults there.
                List<FuncLink> defaults = subInterfaceDefaults(bound, interfaceMethods(c, f.getName()));
                if (defaults.size() < 2) {
                    continue;
                }
                List<String> interfaces = new ArrayList<>();
                for (FuncLink d : defaults) {
                    interfaces.add(((InterfaceDef) d.getDef().attrNearestStructureDef()).getName());
                }
                if (reported.add(f.getName() + interfaces)) {
                    c.addError("Class " + c.getName() + " must override function " + f.getName()
                        + ", because it inherits a default implementation of it from each of the interfaces "
                        + String.join(", ", interfaces) + ".");
                }
            }
        }
    }

    /** The methods named {@code name} of the interfaces of {@code c}, each bound to {@code c}. */
    private static List<FuncLink> interfaceMethods(ClassDef c, String name) {
        WurstTypeClass classType = c.attrTypC();
        List<FuncLink> result = new ArrayList<>();
        Set<InterfaceDef> visited = new HashSet<>();
        for (WurstTypeInterface superInterface : classType.transitiveSuperInterfaces()) {
            if (!visited.add(superInterface.getInterfaceDef())) {
                continue;
            }
            for (FuncDef g : superInterface.getInterfaceDef().getMethods()) {
                if (g.getName().equals(name) && !g.attrIsStatic() && !g.attrIsPrivate()
                    && NameResolution.matchDefLinkReceiver(FuncLink.create(g, g.getParent().attrNearestScope())
                        .withConfigDef(), classType, g, false) instanceof FuncLink bound) {
                    result.add(bound);
                }
            }
        }
        return result;
    }

    /** The fewest supertype steps from {@code start} to {@code target}, or {@link Integer#MAX_VALUE}. */
    private static int supertypeDistance(WurstTypeClassOrInterface start, ClassOrInterface target) {
        Set<ClassOrInterface> visited = new HashSet<>();
        List<WurstTypeClassOrInterface> level = List.of(start);
        for (int distance = 0; !level.isEmpty(); distance++) {
            List<WurstTypeClassOrInterface> next = new ArrayList<>();
            for (WurstTypeClassOrInterface type : level) {
                if (type.getDef() == target) {
                    return distance;
                }
                if (visited.add(type.getDef())) {
                    next.addAll(type.directSupertypes());
                }
            }
            level = next;
        }
        return Integer.MAX_VALUE;
    }

    private static int distanceToOwner(ClassDef start, ClassDef owner) {
        int distance = 0;
        ClassDef current = start;
        Set<ClassDef> visited = new HashSet<>();
        while (current != null && visited.add(current)) {
            if (current == owner) {
                return distance;
            }
            WurstTypeClass currentType = current.attrTypC();
            if (currentType == null) {
                break;
            }
            WurstTypeClass superType = currentType.extendedClass();
            if (superType == null) {
                break;
            }
            current = superType.getClassDef();
            distance++;
        }
        return Integer.MAX_VALUE;
    }

    private void visit(StmtExitwhen exitwhen) {
        Element parent = exitwhen.getParent();
        while (!(parent instanceof FunctionDefinition)) {
            if (parent instanceof StmtForEach) {
                StmtForEach forEach = (StmtForEach) parent;
                if (forEach.getIn().tryGetNameDef().attrIsVararg()) {
                    exitwhen.addError("Cannot use break in vararg for each loops.");
                }
                return;
            } else if (parent instanceof LoopStatement) {
                return;
            }
            parent = parent.getParent();
        }
        exitwhen.addError("Break is not allowed outside of loop statements.");
    }

    private void visit(StmtContinue stmtContinue) {
        Element parent = stmtContinue.getParent();
        while (!(parent instanceof FunctionDefinition)) {
            if (parent instanceof StmtForEach) {
                StmtForEach forEach = (StmtForEach) parent;
                if (forEach.getIn().tryGetNameDef().attrIsVararg()) {
                    stmtContinue.addError("Cannot use continue in vararg for each loops.");
                }
                return;
            } else if (parent instanceof LoopStatement) {
                return;
            }
            parent = parent.getParent();
        }
        stmtContinue.addError("Continue is not allowed outside of loop statements.");
    }

    private void checkTupleDef(TupleDef e) {
        checkTupleDefCycle(e, new ArrayList<>());

    }

    private boolean checkTupleDefCycle(TupleDef e, ArrayList<TupleDef> tuples) {
        if (tuples.contains(e)) {
            return true;
        }
        tuples.add(e);
        try {
            for (WParameter param : e.getParameters()) {
                WurstType t = param.getTyp().attrTyp();
                if (t instanceof WurstTypeTuple tt) {
                    TupleDef tDef = tt.getTupleDef();
                    if (checkTupleDefCycle(tDef, tuples)) {
                        param.addError("Parameter " + param.getName() + " is recursive. This is not allowed for tuples.");
                        return true;
                    }
                }
            }
            return false;
        } finally {
            tuples.remove(e);
        }
    }

    private void checkForInvalidStmts(WStatements stmts) {
        for (WStatement s : stmts) {
            if (s instanceof ExprVarAccess ev) {
                s.addError("Use of variable " + ev.getVarName() + " is an incomplete statement.");
            }
        }
    }

    private void checkForEmptyBlocks(WStatements e) {
        Element parent = e.getParent();
        // some parent cases to ignore:
        if (parent instanceof OnDestroyDef
            || parent instanceof ConstructorDef
            || parent instanceof FunctionDefinition
            || parent instanceof SwitchDefaultCaseStatements
            || parent instanceof SwitchCase) {
            return;
        }
        if (parent instanceof ExprStatementsBlock) {
            // for blocks in closures, we have StartFunction and EndFunction statements, so must be > 2 to be nonempty
            if (e.size() > 2) {
                return;
            }
            parent.getParent().addWarning("This function has an empty body. Write 'skip' if you intend to leave it empty.");
            return;
        }
        if (!e.isEmpty()) {
            return;
        }
        if (Utils.isJassCode(parent)) {
            // no warnings in Jass code
            return;
        }

        if (parent instanceof StmtIf stmtIf) {
            if (e == stmtIf.getElseBlock() && stmtIf.getHasElse()) {
                parent.addWarning("This if-statement has an empty else-block.");
            } else if (e == stmtIf.getThenBlock()) {
                parent.addWarning("This if-statement has an empty then-block. Write 'skip' if you intend to leave it empty.");
            }
            return;
        }

        parent.addWarning("This statement (" + Utils.printElement(parent) + ") contains an empty block. Write 'skip' if you intend to leave it empty.");
    }

    private void checkName(AstElementWithNameId e) {
        String name = e.getNameId().getName();
        TypeDef def = e.lookupType(name, false);

        if (def != e && def instanceof NativeType) {
            e.addError(
                    "The name '" + name + "' is already used as a native type in " + Utils.printPos(def.getSource()));
        } else if (!e.attrSource().getFile().endsWith(".j")) {
            switch (name) {
                case "int":
                case "integer":
                case "real":
                case "code":
                case "boolean":
                case "string":
                case "handle":
                    e.addError("The name '" + name + "' is a built-in type and cannot be used here.");
            }
        }
    }

    private void checkConfigOverride(NameDef e) {
        if (!e.hasAnnotation("@config")) {
            return;
        }
        PackageOrGlobal nearestPackage = e.attrNearestPackage();
        if (!(nearestPackage instanceof WPackage configPackage)) {
            e.addError("Annotation @config can only be used in packages.");
            return;
        }
        if (!configPackage.getName().endsWith(CofigOverridePackages.CONFIG_POSTFIX)) {
            e.addError(
                    "Annotation @config can only be used in config packages (package name has to end with '_config').");
            return;
        }

        WPackage origPackage = CofigOverridePackages.getOriginalPackage(configPackage);
        if (origPackage == null) {
            return;
        }

        if (e instanceof GlobalVarDef v) {
            NameLink origVar = origPackage.getElements().lookupVarNoConfig(v.getName(), false);
            if (origVar == null) {
                e.addError("Could not find var " + v.getName() + " in configured package.");
                return;
            }

            if (!v.attrTyp().equalsType(origVar.getTyp(), v)) {
                e.addError("Configured variable must have type " + origVar.getTyp() + " but the found type is "
                        + v.attrTyp() + ".");
                return;
            }

            if (!origVar.getDef().hasAnnotation("@configurable")) {
                e.addWarning("The configured variable " + v.getName() + " is not marked with @configurable.\n"
                        + "It is still possible to configure this var but it is not recommended.");
            }

        } else if (e instanceof FuncDef || e instanceof ExtensionFuncDef) {
            FunctionDefinition funcDef = (FunctionDefinition) e;
            FunctionDefinition configuredFunc = ConfigFunctionMatcher.findMatchingFunction(origPackage, funcDef);
            if (configuredFunc == null) {
                funcDef.addError("Could not find a function " + funcDef.getName()
                        + " with the same signature in the configured package.");
            } else {
                if (!configuredFunc.hasAnnotation("@configurable")) {
                    e.addWarning("The configured function " + funcDef.getName() + " is not marked with @configurable.\n"
                            + "It is still possible to configure this function but it is not recommended.");
                }
            }

        } else {
            e.addError("Configuring " + Utils.printElement(e) + " is not supported by Wurst.");
        }
    }

    private void checkExprEmpty(ExprEmpty e) {
        e.addError("Incomplete expression...");

    }

    private void checkMemberArrayVar(ExprMemberArrayVar e) {
        // TODO Auto-generated method stub

    }

    private void checkNameRef(NameRef e) {
        if (e.getVarName().isEmpty()) {
            e.addError("Missing variable name.");
        }
    }

    private void checkPackage(WPackage p) {
        checkForDuplicateImports(p);
        p.attrInitDependencies();
    }

    private void checkTypeExpr(TypeExpr e) {
        if (e instanceof TypeExprResolved) {
            return;
        }
        if (e.isModuleUseTypeArg()) {
            return;
        }

        TypeDef typeDef = e.attrTypeDef();
        // check that modules are not used as normal types
        if (e.attrTypeDef() instanceof ModuleDef) {
            ModuleDef md = (ModuleDef) e.attrTypeDef();
            checkModuleTypeUsedCorrectly(e, md);
        }

        if (typeDef instanceof TypeParamDef tp) { // references a type parameter
            checkTypeparamsUsedCorrectly(e, tp);
        }

        // Cross-flavor generics ban inside generic declarations:
        checkGenericFlavorCompatibility(e);

    }

    // --- Generic flavor detection ----------------------------------------------
    private enum GenericFlavor { NEW, LEGACY }

    /** Returns NEW if all TPs are new style (colon), LEGACY if any exist and none are colon, else null (non-generic). */
    private @Nullable GenericFlavor flavorOf(AstElementWithTypeParameters owner) {
        TypeParamDefs tps = owner.getTypeParameters();
        if (tps == null || tps.size() == 0) return null;

        boolean anyNew = false, anyOld = false;
        for (TypeParamDef tp : owner.getTypeParameters()) {
            if (isTypeParamNewGeneric(tp)) anyNew = true; else anyOld = true;
            if (anyNew && anyOld) {
                tp.addError("Mixed generic syntax in one declaration is not allowed. Use either <T:> or <T> consistently.");
                // Pick a flavor to avoid cascaded errors:
                return GenericFlavor.NEW;
            }
        }
        if (anyNew)  return GenericFlavor.NEW;
        if (anyOld)  return GenericFlavor.LEGACY;
        return null;
    }

    /** Returns the flavor of the referenced generic definition, or null if the target is non-generic. */
    private @Nullable GenericFlavor flavorOf(TypeDef def) {
        if (def instanceof AstElementWithTypeParameters astElementWithTypeParameters) {
            return flavorOf(astElementWithTypeParameters);
        }
        return null;
    }

    /** For type usages inside ANY generic declaration (class/interface/function),
     *  ban cross-flavor references (NEW cannot use LEGACY and vice versa). */
    private void checkGenericFlavorCompatibility(TypeExpr e) {
        // Enforce inside the nearest generic owner: class, interface, or function
        AstElementWithTypeParameters owner = nearestGenericOwner(e);
        if (owner == null) return;

        @Nullable GenericFlavor ownerFlavor = flavorOf(owner);
        if (ownerFlavor == null) return; // owner not actually generic

        // What type is being referenced?
        TypeDef targetDef = e.attrTypeDef();
        if (targetDef == null) return;

        // Only care when the referenced definition itself is generic
        @Nullable GenericFlavor targetFlavor = flavorOf(targetDef);
        if (targetFlavor == null) return; // non-generic target → allowed

        if (ownerFlavor != targetFlavor) {
            String targetKind =
                (targetDef instanceof ClassDef) ? "class" :
                    (targetDef instanceof InterfaceDef) ? "interface" : "type";
            String targetName = targetDef.getName();

            if (ownerFlavor == GenericFlavor.NEW) {
                // owner is <T:> and target is legacy
                e.addError("Cannot reference legacy-generic " + targetKind + " '" + targetName
                    + "<T>' from a new-generic declaration. Migrate '" + targetName
                    + "<T>' to '" + targetName + "<T:>' or convert this declaration to legacy generics.");
            } else {
                // owner is legacy <T> and target is new
                e.addError("Cannot reference new-generic " + targetKind + " '" + targetName
                    + "<T:>' from a legacy-generic declaration. Use legacy syntax here or migrate this declaration to new generics.");
            }
        }
    }



    /** True when the nearest generic declaration around e has the NEW flavor, as flavorOf would say. */
    private boolean isInsideNewGenericOwner(Element e) {
        AstElementWithTypeParameters owner = nearestGenericOwner(e);
        return owner != null && owner.getTypeParameters().stream().anyMatch(WurstValidator::isTypeParamNewGeneric);
    }

    /** Walk up and find the *nearest* generic declaration owning the current node (class/interface/func). */
    private @Nullable AstElementWithTypeParameters nearestGenericOwner(Element e) {
        Element p = e;
        while (p != null) {
            if (p instanceof FuncDef || p instanceof ClassDef || p instanceof InterfaceDef) {
                AstElementWithTypeParameters a = (AstElementWithTypeParameters) p;
                if (a.getTypeParameters() != null && a.getTypeParameters().size() > 0) {
                    return a;
                }
            }
            p = p.getParent();
        }
        return null;
    }



    /**
     * Checks that module types are only used in valid places
     */
    private void checkModuleTypeUsedCorrectly(TypeExpr e, ModuleDef md) {
        if (e instanceof TypeExprThis) {
            // thistype is allowed, because it is translated to a real type when used
            return;
        }
        if (e.getParent() instanceof TypeExprThis) {
            TypeExprThis parent = (TypeExprThis) e.getParent();
            if (parent.getScopeType() == e) {
                // ModuleName.thistype is allowed
                // TODO (maybe check here that it is a parent)
                return;
            }
        }
        if (e instanceof TypeExprSimple tes) {
            if (tes.getScopeType() instanceof TypeExpr) {
                TypeExpr scopeType = (TypeExpr) tes.getScopeType();
                if (scopeType instanceof TypeExprThis
                        || scopeType.attrTypeDef() instanceof ModuleDef) {
                    // thistype.A etc. is allowed
                    return;
                }
            }
        }
        e.addError("Cannot use module type " + md.getName() + " in this context.");
    }

    /**
     * check that type parameters are used in correct contexts:
     */
    private void checkTypeparamsUsedCorrectly(TypeExpr e, TypeParamDef tp) {
        // type param of a structure (class/interface/module)?
        if (!tp.isStructureDefTypeParam()) {
            return; // free/generic TP outside structures: no special restriction here
        }

        if (tp.attrNearestStructureDef() instanceof ModuleDef) {
            return;
        }

        if (e.attrIsDynamicContext()) {
            return;
        }

        if (isTypeParamNewGeneric(tp)) {
            return;
        }

        // Old-style generics (no colon) or colon bound not reference-like → keep the original restriction
        e.addError("Type variables must not be used in static contexts.");
    }

    private void checkClosure(ExprClosure e) {
        WurstType expectedTyp = e.attrExpectedTypAfterOverloading();



        if (expectedTyp instanceof WurstTypeCode) {
            // TODO check if no vars are captured
            if (!e.attrCapturedVariables().isEmpty()) {
                String codeLambdaContext = codeLambdaContext(e);
                for (Map.Entry<Element, VarDef> elem : e.attrCapturedVariables().entries()) {

                    elem.getKey().addError("Cannot capture local variable '" + elem.getValue().getName()
                        + "' in anonymous function" + codeLambdaContext + ". This is only possible with closures.");
                }
            }
        } else if (expectedTyp instanceof WurstTypeUnknown || expectedTyp instanceof WurstTypeClosure) {



            e.addError("Closures can only be used when a interface or class type is given.");



        } else if (!(expectedTyp instanceof WurstTypeClass
            || expectedTyp instanceof WurstTypeInterface)) {
            e.addError("Closures can only be used when a interface or class type is given, " + "but at this position a "
                + expectedTyp + " is expected.");
        }
        e.attrCapturedVariables();

        if (isHeavy() && e.getImplementation() instanceof ExprStatementsBlock) {
            ExprStatementsBlock block = (ExprStatementsBlock) e.getImplementation();
            new DataflowAnomalyAnalysis(false).execute(block);
        } else if (!isHeavy() && e.getImplementation() instanceof ExprStatementsBlock) {
            // Phase-1: collect closure blocks for Phase-2 DFA
            heavyBlocks.add((ExprStatementsBlock) e.getImplementation());
        }



        if (expectedTyp instanceof WurstTypeClass ct) {

            ClassDef cd = ct.getClassDef();
            boolean b = true;
            for (ConstructorDef constr : cd.getConstructors()) {
                if (constr.getParameters().isEmpty()) {
                    b = false;
                    break;
                }
            }
            if (b) {
                e.addError("No default constructor for class " + ct
                    + " found, so it cannot be instantiated using an anonymous function.");
            }
        }

    }

    private static String codeLambdaContext(ExprClosure e) {
        Element parent = e.getParent();
        if (parent instanceof Arguments args) {
            Element call = args.getParent();
            if (call instanceof StmtCall stmtCall) {
                String funcName = stmtCall instanceof FunctionCall fc ? fc.getFuncName() : "<unknown>";
                if (stmtCall instanceof ExprMemberMethod) {
                    return " passed as code to ." + funcName + "() ->";
                }
                return " passed as code to " + funcName + "() ->";
            }
        }
        return "";
    }

    private void checkConstructorsUnique(ClassOrModule c) {
        List<ConstructorDef> constrs = c.getConstructors();

        for (int i = 0; i < constrs.size() - 1; i++) {
            ConstructorDef c1 = constrs.get(i);
            for (int j = i + 1; i < constrs.size(); i++) {
                ConstructorDef c2 = constrs.get(j);
                if (c1.getParameters().size() != c2.getParameters().size()) {
                    continue;
                }

                if (!parametersTypeDisjunct(c1.getParameters(), c2.getParameters())) {
                    c2.addError(
                            "Duplicate constructor, another constructor with similar types is already defined in line "
                                    + c1.attrSource().getLine());
                }
            }
        }

    }

    private boolean parametersTypeDisjunct(WParameters params1, WParameters params2) {
        for (int i = 0; i < params1.size(); i++) {
            WurstType t1 = params1.get(i).attrTyp();
            WurstType t2 = params2.get(i).attrTyp();
            if (!t1.isSubtypeOf(t2, params1) && !t2.isSubtypeOf(t1, params2)) {
                return true;
            }
        }
        return false;
    }

    private void checkImplicitParameter(NameRef e) {
        e.attrImplicitParameter();
    }

    private void checkTypeParameters(AstElementWithTypeParameters e) {
        for (TypeParamDef ta : e.getTypeParameters()) {
            String name = ta.getName();
            if (name.isEmpty() || name.charAt(0) == '#' || name.indexOf('<') >= 0) {
                ta.addError("Type parameter must be a simple name ");
            } else {
                checkTypeName(ta, name);
            }
            ta.attrTyp();
        }
    }

    private void checkExprNull(ExprNull e) {
        if (e.attrExpectedTyp() instanceof WurstTypeUnknown && !Utils.isJassCode(e)) {
            e.addError(
                    "Cannot use 'null' constant here because " + "the compiler cannot infer which kind of null it is.");
        }

    }

    private void checkForRange(StmtForRange e) {
        if (!(e.getLoopVar().attrTyp().isSubtypeOf(WurstTypeInt.instance(), e))) {
            e.getLoopVar().addError("For-loop variable must be int.");
        }
        if (!(e.getTo().attrTyp().isSubtypeOf(WurstTypeInt.instance(), e))) {
            e.getLoopVar().addError("For-loop target must be int.");
        }
        if (!(e.getStep().attrTyp().isSubtypeOf(WurstTypeInt.instance(), e))) {
            e.getLoopVar().addError("For-loop step must be int.");
        }
    }

    private void checkIntVal(ExprIntVal e) {
        // check range? ...
    }

    private void checkStmtSet(StmtSet s) {
        NameLink nameLink = s.getUpdatedExpr().attrNameLink();
        if (nameLink == null) {
            s.getUpdatedExpr().addError("Could not find variable " + s.getUpdatedExpr().getVarName() + ".");
            return;
        }

        if (!(nameLink instanceof VarLink)) {
            s.getUpdatedExpr()
                    .addError("Invalid assignment. This is not a variable, this is a " + nameLink);
            return;
        }
        WurstType rightType = s.getRight().attrTyp();
        if (s.getUpdatedExpr() instanceof NameRef && s.getUpdatedExpr() instanceof AstElementWithIndexes) {
            NameRef left = (NameRef) s.getUpdatedExpr();
            AstElementWithIndexes leftWithIndex = (AstElementWithIndexes) s.getUpdatedExpr();
            WurstType targetType = nameLink.getTyp();
            if (!(targetType instanceof WurstTypeArray)) {
                if (leftWithIndex.getIndexes().size() != 1) {
                    s.addError("Only one index is supported for overloaded [] assignment.");
                    return;
                }
                FuncLink setOverload = AttrFuncDef.getIndexSetOperator(
                        left,
                        targetType,
                        leftWithIndex.getIndexes().get(0).attrTyp(),
                        rightType);
                if (setOverload == null) {
                    s.addError("No operator overloading function for [] assignment was found for receiver type "
                            + targetType + ". The overloading function has to be named: " + AttrFuncDef.overloadingIndexSet);
                    return;
                }
                WurstType indexType = leftWithIndex.getIndexes().get(0).attrTyp();
                WurstType expectedIndexType = setOverload.getParameterType(0);
                if (!indexType.isSubtypeOf(expectedIndexType, s)) {
                    s.addError("Index expression has type " + indexType
                            + " but overloaded [] assignment expects " + expectedIndexType + ".");
                    return;
                }
                checkAssignment(Utils.isJassCode(s), s, setOverload.getParameterType(1), rightType);
                checkIfAssigningToRestrictedVariable(s.getUpdatedExpr());
                checkIfNoEffectAssignment(s);
                return;
            }
        }
        WurstType leftType = s.getUpdatedExpr().attrTyp();
        checkAssignment(Utils.isJassCode(s), s, leftType, rightType);

        checkIfAssigningToRestrictedVariable(s.getUpdatedExpr());

        checkIfNoEffectAssignment(s);
    }

    private void checkIfNoEffectAssignment(StmtSet s) {
        if (refersToSameVar(s.getUpdatedExpr(), s.getRight())) {
            s.addWarning("The assignment to " + Utils.printElement(s.getUpdatedExpr().attrNameDef())
                    + " probably has no effect.");
        }

    }

    private boolean refersToSameVar(OptExpr a, OptExpr b) {
        if (a instanceof NoExpr && b instanceof NoExpr) {
            return true;
        }
        if (a instanceof ExprThis && b instanceof ExprThis) {
            return true;
        }
        if (a instanceof NameRef va && b instanceof NameRef vb) {
            NameLink nla = va.attrNameLink();
            NameLink nlb = vb.attrNameLink();
            if (nla != null && nlb != null
                    && !(nla instanceof OtherLink)
                    && !(nlb instanceof OtherLink)
                    && nla.getDef() == nlb.getDef()
                    && refersToSameVar(va.attrImplicitParameter(), vb.attrImplicitParameter())) {
                if (va instanceof AstElementWithIndexes vai && vb instanceof AstElementWithIndexes vbi) {

                    for (int i = 0; i < vai.getIndexes().size() && i < vbi.getIndexes().size(); i++) {
                        if (!refersToSameVar(vai.getIndexes().get(i), vbi.getIndexes().get(i))) {
                            return false;
                        }
                    }
                }
                return true;
            }
        }
        return false;
    }

    private void checkIfAssigningToRestrictedVariable(final LExpr left) {
        left.match(new LExpr.MatcherVoid() {

            @Override
            public void case_ExprVarArrayAccess(ExprVarArrayAccess e) {
                checkVarNotReadonly(e, e.attrNameLink());
            }

            @Override
            public void case_ExprVarAccess(ExprVarAccess e) {
                checkVarNotConstant(e, e.attrNameLink());
                checkVarNotReadonly(e, e.attrNameLink());
            }

            @Override
            public void case_ExprMemberVarDot(ExprMemberVarDot e) {
                if (e.attrNameDef() instanceof WParameter) {
                    // we have an assignment to a tuple variable
                    // check whether left side is 'this' or a constant variable
                    if (e.getLeft() instanceof ExprThis) {
                        e.addError("Cannot change 'this'. Tuples are not classes.");
                    } else if (e.getLeft() instanceof NameRef) {
                        checkIfAssigningToRestrictedVariable((NameRef) e.getLeft());
                    } else {
                        e.addError(
                                "Ok, so you are trying to assign something to the return value of a function. This wont do nothing. Tuples are not classes.");
                    }
                }
                checkVarNotConstant(e, e.attrNameLink());
                checkVarNotReadonly(e, e.attrNameLink());
            }

            @Override
            public void case_ExprMemberArrayVarDot(ExprMemberArrayVarDot e) {
                checkVarNotReadonly(e, e.attrNameLink());
            }

            @Override
            public void case_ExprMemberArrayVarDotDot(ExprMemberArrayVarDotDot e) {
                e.addError("Cannot assign to dot-dot-expression.");
            }

            @Override
            public void case_ExprMemberVarDotDot(ExprMemberVarDotDot e) {
                e.addError("Cannot assign to dot-dot-expression.");
            }

            @Override
            public void case_ExprMemberVarQuestionDot(ExprMemberVarQuestionDot e) {
                // unreachable via the grammar, but keep the matcher total
                e.addError("Cannot assign to a null-safe '?.' expression.");
            }
        });
    }

    private void checkVarNotReadonly(NameRef left, @Nullable NameLink link) {
        if (link == null || !(link.getDef() instanceof GlobalVarDef)) {
            return;
        }
        GlobalVarDef var = (GlobalVarDef) link.getDef();
        if (!var.attrIsReadonly()) {
            return;
        }

        ModuleInstanciation moduleOwner = nearestModuleInstanciation(var);
        if (moduleOwner != null) {
            if (nearestModuleInstanciation(left) != moduleOwner) {
                left.addError("Readonly member " + var.getName()
                    + " can only be assigned from its declaring module.");
            }
            return;
        }

        ClassOrModule owner = var.attrNearestClassOrModule();
        if (owner != null) {
            if (left.attrNearestClassOrModule() != owner) {
                left.addError("Readonly member " + var.getName()
                    + " can only be assigned from its declaring "
                    + (owner instanceof ClassDef ? "class" : "module") + ".");
            }
        } else if (left.attrNearestPackage() != var.attrNearestPackage()) {
            left.addError("Readonly variable " + var.getName()
                + " can only be assigned from its declaring package.");
        }
    }

    private @Nullable ModuleInstanciation nearestModuleInstanciation(Element element) {
        while (element != null) {
            if (element instanceof ModuleInstanciation) {
                return (ModuleInstanciation) element;
            }
            element = element.getParent();
        }
        return null;
    }

    private void checkVarNotConstant(NameRef left, @Nullable NameLink link) {
        if (link == null) {
            return;
        }
        NameDef var = link.getDef();
        if (var != null && isForRangeLoopVar(var)) {
            left.addWarning("Avoid mutating for-loop variable " + Utils.printElement(var)
                + ": this can cause unexpected iteration side effects (skipped or repeated iterations). "
                + "This will be an error in a future version.");
            return;
        }
        if (var != null && var.attrIsConstant()) {
            if (var instanceof GlobalVarDef glob) {
                if (glob.attrIsDynamicClassMember() && isInConstructor(left)) {
                    // allow to assign constant members in constructor
                    return;
                }
            }
            left.addError("Cannot assign a new value to constant " + Utils.printElement(var));
        }
    }

    private boolean isForRangeLoopVar(NameDef var) {
        Element parent = var.getParent();
        return parent instanceof StmtForRange
            || parent instanceof StmtForRangeUp
            || parent instanceof StmtForRangeDown;
    }

    private boolean isInConstructor(Element e) {
        while (e != null) {
            if (e instanceof ConstructorDef) {
                return true;
            }
            e = e.getParent();
        }
        return false;
    }

    private void checkAssignment(boolean isJassCode, Element pos, WurstType leftType, WurstType rightType) {
        if (!rightType.isSubtypeOf(leftType, pos)) {
            // NEW: Allow null assignment to generic type parameters with colon constraint
            if (rightType instanceof WurstTypeNull && leftType instanceof WurstTypeBoundTypeParam boundParam) {
                // Allow null for type parameters with colon constraint (class types)
                // The translator will handle substituting default values for primitives
                return;
            }
            if (rightType instanceof WurstTypeNull && leftType instanceof WurstTypeTypeParam typeParam) {
                // Check if this type parameter has a colon constraint (can be class types)
                // Allow the assignment - translator will handle it
                return;
            }

            if (isJassCode) {
                if (leftType.isSubtypeOf(WurstTypeReal.instance(), pos)
                    && rightType.isSubtypeOf(WurstTypeInt.instance(), pos)) {
                    // special case: jass allows to assign an integer to a real
                    // variable
                    return;
                }
            }
            pos.addError("Cannot assign " + rightType + " to " + leftType);
        }
        if (leftType instanceof WurstTypeNamedScope ns) {
            if (ns.isStaticRef()) {
                pos.addError("Missing variable name in variable declaration.\n" + "Cannot assign to " + leftType);
            }
        }
        if (leftType instanceof WurstTypeArray) {
            pos.addError("Missing array index for assignment to array variable.s");
        }
        if (rightType instanceof WurstTypeVoid) {
            if (pos.attrNearestPackage() instanceof WPackage) {
                WPackage pack = (WPackage) pos.attrNearestPackage();
                if (pack != null && !pack.getName().equals("WurstREPL")) { // allow assigning nothing to a variable in the Repl
                    pos.addError("Function or expression returns nothing. Cannot assign nothing to a variable.");
                }
            }
        }
    }

    private void visit(LocalVarDef s) {
        checkVarName(s, false);
        if (s.getInitialExpr() instanceof Expr) {
            Expr initial = (Expr) s.getInitialExpr();
            if ((s.getOptTyp() instanceof NoTypeExpr)) {
                // TODO
            } else {
                if (initial instanceof ExprNewObject) {
                    s.addWarning("Duplicated type information. Use 'var' or 'let' instead.");
                }
            }
            WurstType leftType = s.attrTyp();
            WurstType rightType = initial.attrTyp();

            checkAssignment(Utils.isJassCode(s), s, leftType, rightType);
        } else if (s.getInitialExpr() instanceof ArrayInitializer) {
            ArrayInitializer arInit = (ArrayInitializer) s.getInitialExpr();
            checkArrayInit(s, arInit);
        }
        checkIfRead(s);
    }

    private void checkArrayInit(VarDef def, ArrayInitializer arInit) {
        WurstType leftType = def.attrTyp();
        if (leftType instanceof WurstTypeArray arT) {
            if (arT.getDimensions() > 1) {
                def.addError("Array initializer can only be used with one-dimensional arrays.");
            }
            if (arT.getDimensions() == 1) {
                int initialValues = arInit.getValues().size();
                int size = arT.getSize(0);
                if (size >= 0 && size != initialValues) {
                    def.addError("Array variable " + def.getName() + " is an array of size " + size + ", but is initialized with " + initialValues + " values here.");
                }

            }
            WurstType baseType = arT.getBaseType();
            for (Expr expr : arInit.getValues()) {
                if (!expr.attrTyp().isSubtypeOf(baseType, expr)) {
                    expr.addError("Expected expression of type " + baseType + " in array initialization, but found " + expr.attrTyp());
                }
            }
        } else {
            def.addError("Array initializer can only be used with array-variables, but " + Utils.printElement(def) + " has type " + leftType);
        }

    }

    private void checkIfRead(VarDef s) {
        if (s.getName().startsWith("_")) {
            // variables starting with an underscore are not read
            // (same convention as in Erlang)
            return;
        }
        if (Utils.isJassCode(s)) {
            return;
        }
        if (s.getParent() instanceof StmtForRange) {
            // it is ok, when the variable of a for-statement is not used
            return;
        }
        WScope f = s.attrNearestScope();
        if (f != null && !f.attrReadVariables().contains(s)) {
            s.addWarning("The " + Utils.printElement(s) + " is never read. If intentional, prefix with \"_\" to suppress this warning.");
        }
    }

    private void checkVarName(VarDef s, boolean isConstant) {
        String varName = s.getName();

        if (!isValidVarnameStart(varName) // first letter not lower case
                && !Utils.isJassCode(s) // not in jass code
                && !varName.matches("[A-Z0-9_]+") // not a constant
        ) {
            s.addWarning("Variable names should start with a lower case character. (" + varName + ")");
        }
        if (varName.equals("handle")) {
            s.addError("\"handle\" is not a valid variable name");
        } else if (varName.equals("code")) {
            s.addError("\"code\" is not a valid variable name");
        }

    }

    private boolean isValidVarnameStart(String varName) {
        return varName.length() > 0 && Character.isLowerCase(varName.charAt(0)) || varName.startsWith("_");
    }

    private void visit(WParameter p) {
        checkVarName(p, false);
        if (p.attrIsVararg()) {
            Element owner = p.getParent().getParent();
            if (owner instanceof ConstructorDef constructorDef) {
                WParameters params = constructorDef.getParameters();
                if (params.get(params.size() - 1) != p) {
                    p.addError("Vararg parameter in constructors must be last");
                }
            } else if (p.attrNearestFuncDef().getParameters().size() != 1) {
                p.addError("Vararg functions may only have one parameter");
            }
        }
        checkIfParameterIsRead(p);
    }

    private void checkIfParameterIsRead(WParameter p) {
        FunctionImplementation f = p.attrNearestFuncDef();
        if (f != null) {
            if (p.getParent().getParent() instanceof ExprClosure) {
                // closures can ignore parameters
                return;
            }
            if (f.attrIsOverride()) {
                // if a function is overridden it is ok to ignore parameters
                return;
            }
            if (f.attrIsAbstract()) {
                // if a function is abstract, then parameter vars are not used
                return;
            }
            if (f.attrHasAnnotation("compiletimenative")) {
                return;
            }
        } else {
            if (p.getParent().getParent() instanceof TupleDef) {
                // ignore tuples
                return;
            }
            if (p.getParent().getParent() instanceof NativeFunc) {
                // ignore native functions
                return;
            }
        }

        checkIfRead(p);
    }

    private void visit(GlobalVarDef s) {
        checkVarName(s, s.attrIsConstant());
        if (s.getInitialExpr() instanceof Expr) {
            Expr initial = (Expr) s.getInitialExpr();
            WurstType leftType = s.attrTyp();
            WurstType rightType = initial.attrTyp();
            checkAssignment(Utils.isJassCode(s), s, leftType, rightType);
        } else if (s.getInitialExpr() instanceof ArrayInitializer) {
            checkArrayInit(s, (ArrayInitializer) s.getInitialExpr());
        }

        if (s.attrTyp() instanceof WurstTypeArray && !s.attrIsStatic() && s.attrIsDynamicClassMember()) {
            // s.addError("Array variables must be static.\n" +
            // "Hint: use Lists for dynamic stuff.");
        }
    }

    private void visit(StmtIf stmtIf) {
        WurstType condType = stmtIf.getCond().attrTyp();
        if (!(condType instanceof WurstTypeBool)) {
            stmtIf.getCond().addError("If condition must be a boolean but found " + condType);
        }
    }

    private void visit(StmtWhile stmtWhile) {
        WurstType condType = stmtWhile.getCond().attrTyp();
        if (!(condType instanceof WurstTypeBool)) {
            stmtWhile.getCond().addError("While condition must be a boolean but found " + condType);
        }
    }

    private void visit(ExtensionFuncDef func) {
        checkFunctionName(func);
        func.getExtendedType().attrTyp();
    }

    private void checkFunctionName(FunctionDefinition f) {
        if (!Utils.isJassCode(f)) {
            if (!isValidVarnameStart(f.getName())) {
                f.addWarning("Function names should start with an lower case character.");
            }
        }
    }

    private void checkReturn(FunctionLike func) {
        if (!isHeavy()) return;
        if (!func.attrHasEmptyBody()) {
            new ReturnsAnalysis().execute(func);
        } else { // no body, check if in interface:
            if (func instanceof FunctionImplementation funcDef) {
                if (funcDef.getReturnTyp() instanceof TypeExpr
                        && !(func.attrNearestStructureDef() instanceof InterfaceDef)) {
                    func.addError("Function " + funcDef.getName()
                            + " is missing a body. Use the 'skip' statement to define an empty body.");
                }
            }
        }
    }

    private void checkReachability(WStatement s) {
        if (!isHeavy()) return;
        if (s.getParent() instanceof WStatements) {
            WStatements stmts = (WStatements) s.getParent();
            if (s.attrPreviousStatements().isEmpty()) {
                if (s.attrListIndex() > 0 || !(stmts.getParent() instanceof TranslatedToImFunction
                        || stmts.getParent() instanceof ExprStatementsBlock)) {
                    if (Utils.isJassCode(s)) {
                        // in jass this is just a warning, because
                        // the shitty code emitted by jasshelper sometimes
                        // contains unreachable code
                        s.addWarning("Unreachable code");
                    } else {
                        if (mightBeAffectedBySwitchThatCoversAllCases(s)) {
                            // fow backwards compatibility just use a warning when
                            // switch statements that handle all cases are involved:
                            s.addWarning("Unreachable code");
                        } else {
                            s.addError("Unreachable code");
                        }
                    }
                }
            }
        }
    }

    private boolean mightBeAffectedBySwitchThatCoversAllCases(WStatement s) {
        boolean[] containsSwitchAr = { false };
        s.attrNearestNamedScope().accept(new Element.DefaultVisitor() {
            @Override
            public void visit(SwitchStmt switchStmt) {
                if (switchStmt.calculateHandlesAllCases()) {
                    containsSwitchAr[0] = true;
                }
            }
        });
        return containsSwitchAr[0];
    }

    private void visit(FuncDef func) {
        checkFunctionName(func);
        if (func.attrIsAbstract()) {
            if (!func.attrHasEmptyBody()) {
                func.addError("Abstract function " + func.getName() + " must not have a body.");
            }
            if (func.attrIsPrivate()) {
                func.addError("Abstract functions must not be private.");
            }
        }
    }

    private void checkUninitializedVars(FunctionLike f) {
        if (!isHeavy()) {
            // Phase-1: collect only. Avoid triggering extra attributes in light validation.
            heavyFunctions.add(f);
            return;
        }

        boolean isAbstract = false;
        if (f instanceof FuncDef func) {
            if (func.attrIsAbstract()) {
                isAbstract = true;
                if (isHeavy() && !func.attrHasEmptyBody()) {
                    func.getBody().get(0)
                        .addError("The abstract function " + func.getName() + " must not have any statements.");
                }
            }
        }
        if (isAbstract) return;

        // Phase-2: actually run heavy analyses:
        checkReturn(f);

        if (!f.getSource().getFile().endsWith("common.j")
            && !f.getSource().getFile().endsWith("blizzard.j")
            && !f.getSource().getFile().endsWith("war3map.j")) {
            new DataflowAnomalyAnalysis(Utils.isJassCode(f)).execute(f);
        }
        checkPotentiallyUninitializedClassFields(f);
        checkJassImplicitNullLocalsReadWithoutExplicitWrite(f);
    }

    /**
     * Instance fields without an initializer are reset to the language default when an object is
     * allocated, but that value is often accidental. Warn when a constructor reads such a field
     * before its value is definitely established. Ordinary methods are intentionally out of scope:
     * their callers may establish fields through APIs or other construction-time hooks that this
     * cheap local check cannot see.
     */
    private void checkPotentiallyUninitializedClassFields(FunctionLike function) {
        if (function instanceof OnDestroyDef || !(function instanceof ConstructorDef constructorDef)) {
            return;
        }

        Deque<Set<GlobalVarDef>> writtenFieldScopes = new ArrayDeque<>();
        writtenFieldScopes.push(Collections.newSetFromMap(new IdentityHashMap<>()));
        Set<GlobalVarDef> warned = Collections.newSetFromMap(new IdentityHashMap<>());
        FunctionCall delegatedConstructorCall = function instanceof ConstructorDef thisConstructor
            ? getFirstThisConstructorCall(thisConstructor) : null;
        function.accept(new Element.DefaultVisitor() {
            private void checkField(NameRef access) {
                NameDef nameDef = access.attrNameDef();
                if (!(nameDef instanceof GlobalVarDef field) || !field.attrIsDynamicClassMember()) {
                    return;
                }
                if (isWriteTarget(access)) {
                    return;
                }
                if (!(field.getInitialExpr() instanceof NoExpr)
                    || (isCurrentInstanceAccess(access)
                        && writtenFieldScopes.peek().contains(field))
                    || ((!isCurrentInstanceAccess(access) || !(function instanceof ConstructorDef))
                        && hasGuaranteedConstructorAssignment(field))
                    || (isCurrentInstanceAccess(access)
                        && function instanceof ConstructorDef constructorDef
                        && delegatedConstructorCall == null
                        && !access.isSubtreeOf(constructorDef.getSuperConstructorCall())
                        && initializedBySuperConstructor(constructorDef, field))
                    || (delegatedConstructorCall != null && !access.isSubtreeOf(delegatedConstructorCall)
                        && hasGuaranteedConstructorAssignment(field))
                    || !warned.add(field)) {
                    return;
                }
                access.addWarning("Field '" + field.getName()
                    + "' has no explicit initializer and is not definitely assigned by every constructor;"
                    + " this access may observe its default value."
                    + " Initialize it explicitly in every construction path.");
            }

            @Override
            public void visit(ExprVarAccess access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprVarArrayAccess access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberVarDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberVarDotDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberVarQuestionDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberArrayVarDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberArrayVarDotDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprClosure closure) {
                Set<GlobalVarDef> closureScope = Collections.newSetFromMap(new IdentityHashMap<>());
                closureScope.addAll(writtenFieldScopes.peek());
                writtenFieldScopes.push(closureScope);
                super.visit(closure);
                writtenFieldScopes.pop();
            }

            @Override
            public void visit(StmtSet assignment) {
                super.visit(assignment);
                if (!(assignment.getUpdatedExpr() instanceof NameRef access)
                    || !isCurrentInstanceAccess(access)
                    || !isWriteTarget(access)) {
                    return;
                }
                NameDef nameDef = access.attrNameDef();
                if (nameDef instanceof GlobalVarDef field && field.attrIsDynamicClassMember()
                    && isWholeFieldAccess(access)) {
                    writtenFieldScopes.peek().add(field);
                }
            }

        });
    }

    private Set<GlobalVarDef> collectWrittenDynamicFields(Element root) {
        Set<GlobalVarDef> result = Collections.newSetFromMap(new IdentityHashMap<>());
        root.accept(new Element.DefaultVisitor() {
            private void collect(NameRef access) {
                if (access.attrNearestExprClosure() != null
                    || !isWriteTarget(access)
                    || !isCurrentInstanceAccess(access)) {
                    return;
                }
                NameDef nameDef = access.attrNameDef();
                if (nameDef instanceof GlobalVarDef field && field.attrIsDynamicClassMember()
                    && isWholeFieldAccess(access)) {
                    result.add(field);
                }
            }

            @Override
            public void visit(ExprVarAccess access) {
                super.visit(access);
                collect(access);
            }

            @Override
            public void visit(ExprVarArrayAccess access) {
                super.visit(access);
                collect(access);
            }

            @Override
            public void visit(ExprClosure closure) {
                // A closure runs later (and may never run), so writes in its body do not
                // initialize the object during construction.
            }

            @Override
            public void visit(ExprMemberVarDot access) {
                super.visit(access);
                collect(access);
            }

            @Override
            public void visit(ExprMemberVarDotDot access) {
                super.visit(access);
                collect(access);
            }

            @Override
            public void visit(ExprMemberVarQuestionDot access) {
                super.visit(access);
                collect(access);
            }

            @Override
            public void visit(ExprMemberArrayVarDot access) {
                super.visit(access);
                collect(access);
            }

            @Override
            public void visit(ExprMemberArrayVarDotDot access) {
                super.visit(access);
                collect(access);
            }
        });
        return result;
    }

    private boolean hasGuaranteedConstructorAssignment(GlobalVarDef field) {
        Boolean cached = guaranteedClassFieldInitCache.get(field);
        if (cached != null) {
            return cached;
        }
        List<ConstructorDef> constructors = constructorsFor(field);
        if (allConstructorsAssign(constructors, field)
            || moduleFieldCopies(field).stream().anyMatch(copy ->
                allConstructorsAssign(constructorsFor(copy), copy)
                    || allConstructorsAssign(enclosingClassConstructors(copy), copy))
            || allConstructorsAssign(enclosingClassConstructors(field), field)) {
            guaranteedClassFieldInitCache.put(field, true);
            return true;
        }
        guaranteedClassFieldInitCache.put(field, false);
        return false;
    }

    private boolean allConstructorsAssign(List<ConstructorDef> constructors, GlobalVarDef field) {
        if (constructors.isEmpty()) {
            return false;
        }
        for (ConstructorDef constructor : constructors) {
            if (!constructorAssignsField(constructor, field, Collections.newSetFromMap(new IdentityHashMap<>()))) {
                return false;
            }
        }
        return true;
    }

    private boolean isCurrentInstanceAccess(NameRef access) {
        return access.attrImplicitParameter() instanceof ExprThis;
    }

    private boolean isWholeFieldAccess(NameRef access) {
        return !(access instanceof AstElementWithIndexes);
    }

    private boolean constructorAssignsField(ConstructorDef constructor, GlobalVarDef field,
                                            Set<ConstructorDef> visiting) {
        if (!visiting.add(constructor)) {
            return false;
        }
        if (collectWrittenDynamicFields(constructor).contains(field)) {
            return true;
        }
        FunctionCall thisCall = getFirstThisConstructorCall(constructor);
        if (thisCall != null) {
            ConstructorDef target = OverloadingResolver.resolveThisCall(constructorsFor(constructor), thisCall);
            return target != null && target != constructor && constructorAssignsField(target, field, visiting);
        }
        ConstructorDef superConstructor = constructor.attrSuperConstructor();
        return superConstructor != null && constructorAssignsField(superConstructor, field, visiting);
    }

    private List<ConstructorDef> constructorsFor(GlobalVarDef field) {
        Element current = field;
        while (current != null) {
            if (current instanceof ModuleInstanciation module) {
                return module.getConstructors();
            }
            if (current instanceof ClassOrModule owner) {
                return owner.getConstructors();
            }
            current = current.getParent();
        }
        return Collections.emptyList();
    }

    private List<ConstructorDef> constructorsFor(ConstructorDef constructor) {
        Element current = constructor;
        while (current != null) {
            if (current instanceof ModuleInstanciation module) {
                return module.getConstructors();
            }
            if (current instanceof ClassOrModule owner) {
                return owner.getConstructors();
            }
            current = current.getParent();
        }
        return Collections.emptyList();
    }

    private List<ConstructorDef> enclosingClassConstructors(GlobalVarDef field) {
        Element current = field;
        while (current != null) {
            if (current instanceof ClassDef classDef) {
                return classDef.getConstructors();
            }
            current = current.getParent();
        }
        return Collections.emptyList();
    }

    private List<GlobalVarDef> moduleFieldCopies(GlobalVarDef field) {
        if (!moduleFieldCopiesIndexed) {
            indexModuleFieldCopies();
        }
        return moduleFieldCopiesCache.getOrDefault(field, Collections.emptyList());
    }

    private void indexModuleFieldCopies() {
        if (moduleFieldCopiesIndexed) {
            return;
        }
        prog.accept(new Element.DefaultVisitor() {
            @Override
            public void visit(ModuleInstanciation instantiation) {
                ModuleDef origin = instantiation.attrModuleOrigin();
                if (origin != null) {
                    int count = Math.min(origin.getVars().size(), instantiation.getVars().size());
                    for (int i = 0; i < count; i++) {
                        GlobalVarDef originField = origin.getVars().get(i);
                        moduleFieldCopiesCache.computeIfAbsent(originField, ignored -> new ArrayList<>())
                            .add(instantiation.getVars().get(i));
                    }
                }
                super.visit(instantiation);
            }
        });
        moduleFieldCopiesIndexed = true;
    }

    private boolean initializedBySuperConstructor(ConstructorDef constructor, GlobalVarDef field) {
        ConstructorDef superConstructor = constructor.attrSuperConstructor();
        return superConstructor != null
            && constructorAssignsField(superConstructor, field,
                Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private boolean initializedBySuperclass(GlobalVarDef initializedField, GlobalVarDef referencedField) {
        ClassDef child = initializedField.attrNearestClassDef();
        ClassDef declaringClass = referencedField.attrNearestClassDef();
        if (child == null || declaringClass == null || child == declaringClass) {
            return false;
        }
        WurstTypeClass superType = child.attrTypC().extendedClass();
        while (superType != null) {
            if (superType.getClassDef() == declaringClass) {
                return hasGuaranteedConstructorAssignment(referencedField);
            }
            superType = superType.extendedClass();
        }
        return false;
    }

    private void checkClassFieldInitializerReads(GlobalVarDef field) {
        if (!field.attrIsDynamicClassMember() || !(field.getInitialExpr() instanceof Expr initializer)) {
            return;
        }
        Set<GlobalVarDef> warned = Collections.newSetFromMap(new IdentityHashMap<>());
        initializer.accept(new Element.DefaultVisitor() {
            private void checkField(NameRef access) {
                NameDef nameDef = access.attrNameDef();
                if (!(nameDef instanceof GlobalVarDef referenced)
                    || !referenced.attrIsDynamicClassMember()
                    || !(referenced.getInitialExpr() instanceof NoExpr)
                    || (!isCurrentInstanceAccess(access) && hasGuaranteedConstructorAssignment(referenced))
                    || (isCurrentInstanceAccess(access)
                        && initializedBySuperclass(field, referenced))
                    || !warned.add(referenced)) {
                    return;
                }
                access.addWarning("Field '" + referenced.getName()
                    + "' is read from a field initializer without an explicit initializer;"
                    + " this access may observe its default value."
                    + " Initialize it explicitly before using it.");
            }

            @Override
            public void visit(ExprClosure closure) {
                // A closure runs later (and may never run), so its body is not field initialization.
            }

            @Override
            public void visit(ExprVarAccess access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprVarArrayAccess access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberVarDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberVarDotDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberVarQuestionDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberArrayVarDot access) {
                super.visit(access);
                checkField(access);
            }

            @Override
            public void visit(ExprMemberArrayVarDotDot access) {
                super.visit(access);
                checkField(access);
            }
        });
    }

    /**
     * JASS compatibility shim: we currently synthesize "= null" for uninitialized non-primitive
     * locals to avoid invalid emitted JASS. Still report likely user bugs early when such a local
     * is read before its first explicit assignment in the input.
     */
    private void checkJassImplicitNullLocalsReadWithoutExplicitWrite(FunctionLike f) {
        if (!Utils.isJassCode(f)) {
            return;
        }

        List<LocalVarDef> implicitNullLocals = new ArrayList<>();
        f.accept(new Element.DefaultVisitor() {
            @Override
            public void visit(LocalVarDef localVarDef) {
                super.visit(localVarDef);
                if (isImplicitNullInit(localVarDef)) {
                    implicitNullLocals.add(localVarDef);
                }
            }
        });
        if (implicitNullLocals.isEmpty()) {
            return;
        }

        Set<LocalVarDef> implicitNullLocalSet = new HashSet<>(implicitNullLocals);
        Map<LocalVarDef, StmtSet> firstExplicitWrite = new HashMap<>();
        f.accept(new Element.DefaultVisitor() {
            @Override
            public void visit(StmtSet stmtSet) {
                super.visit(stmtSet);
                NameLink link = stmtSet.getUpdatedExpr().attrNameLink();
                if (link != null && link.getDef() instanceof LocalVarDef) {
                    LocalVarDef local = (LocalVarDef) link.getDef();
                    if (!implicitNullLocalSet.contains(local)) {
                        return;
                    }
                    StmtSet previous = firstExplicitWrite.get(local);
                    if (previous == null
                        || stmtSet.attrSource().getLeftPos() < previous.attrSource().getLeftPos()) {
                        firstExplicitWrite.put(local, stmtSet);
                    }
                }
            }
        });

        Set<LocalVarDef> readBeforeExplicitWrite = new HashSet<>();
        f.accept(new Element.DefaultVisitor() {
            @Override
            public void visit(ExprVarAccess varAccess) {
                super.visit(varAccess);
                NameLink link = varAccess.attrNameLink();
                if (link == null || !(link.getDef() instanceof LocalVarDef)) {
                    return;
                }
                LocalVarDef local = (LocalVarDef) link.getDef();
                if (!implicitNullLocalSet.contains(local)) {
                    return;
                }
                if (isWriteTarget(varAccess)) {
                    return;
                }
                StmtSet firstWrite = firstExplicitWrite.get(local);
                if (firstWrite == null) {
                    readBeforeExplicitWrite.add(local);
                    return;
                }
                StmtSet enclosingSet = nearestEnclosingStmtSet(varAccess);
                if (enclosingSet == firstWrite) {
                    readBeforeExplicitWrite.add(local);
                    return;
                }
                if (varAccess.attrSource().getLeftPos() < firstWrite.attrSource().getLeftPos()) {
                    readBeforeExplicitWrite.add(local);
                }
            }
        });

        for (LocalVarDef local : implicitNullLocals) {
            if (readBeforeExplicitWrite.contains(local)) {
                local.addWarning("Variable " + local.getName()
                    + " is read before explicit initialization in input JASS; defaulting to null.");
            }
        }
    }

    private boolean isWriteTarget(ExprVarAccess varAccess) {
        return isWriteTarget((Element) varAccess);
    }

    private boolean isWriteTarget(Element access) {
        if (!(access.getParent() instanceof StmtSet)) {
            return false;
        }
        StmtSet set = (StmtSet) access.getParent();
        return set.getUpdatedExpr() == access;
    }

    private @Nullable StmtSet nearestEnclosingStmtSet(Element e) {
        Element current = e.getParent();
        while (current != null) {
            if (current instanceof StmtSet) {
                return (StmtSet) current;
            }
            current = current.getParent();
        }
        return null;
    }

    private boolean isImplicitNullInit(LocalVarDef localVarDef) {
        if (!(localVarDef.getInitialExpr() instanceof ExprNull)) {
            return false;
        }
        // Synthetic null-inits created by the JASS parser use the exact local declaration source span.
        return sameSourceSpan(localVarDef.getInitialExpr().attrSource(), localVarDef.attrSource());
    }

    private boolean sameSourceSpan(de.peeeq.wurstscript.parser.WPos a, de.peeeq.wurstscript.parser.WPos b) {
        return a.getFile().equals(b.getFile())
            && a.getLeftPos() == b.getLeftPos()
            && a.getRightPos() == b.getRightPos();
    }





    private void checkCall(StmtCall call) {
        if (call instanceof ExprFunctionCall exprFunctionCall && isConstructorThisCall(exprFunctionCall)) {
            return;
        }
        String funcName;
        if (call instanceof FunctionCall fcall) {
            funcName = fcall.getFuncName();
            // prepareNamePreservation has already found wrappers, including those declared after this call.
            if (trveWrapperFuncs.contains(funcName)) {
                wrapperCalls.computeIfAbsent(funcName, s -> new HashSet<>()).add(fcall);
            }
        } else if (call instanceof ExprNewObject) {
            funcName = "constructor";
        } else {
            throw new Error("unhandled case: " + Utils.printElement(call));
        }

        call.attrCallSignature().checkSignatureCompatibility(call.attrFunctionSignature(), funcName, call);
    }

    /** Error when a field in this class hides a field from a superclass. */
    private void checkFieldShadowing(ClassDef c) {
        // Iterate only the fields *declared* in this class:
        for (NameLink nl : c.attrNameLinks().values()) {
            NameDef def = nl.getDef();
            // consider only variables that are declared in this class body
            if (!(def instanceof GlobalVarDef)) continue;
            if (nl.getDefinedIn() != c) continue; // not declared here

            String name = def.getName();

            // Look up all visible declarations of the same name in this class scope:
            ImmutableCollection<DefLink> all = c.attrNameLinks().get(name);
            for (DefLink other : all) {
                if (!(other instanceof NameLink)) continue;
                if (other.getDefinedIn() == c) continue; // skip "self" (duplicates in same class handled elsewhere)
                NameDef od = other.getDef();
                if (!(od instanceof GlobalVarDef)) continue;

                // Is the other definition a superclass' field?
                StructureDef owner = od.attrNearestStructureDef();
                if (owner instanceof ClassDef superOwner) {
                    if (isStrictSuperclassOf(superOwner, c)) {
                        // produce the requested error text
                        def.addError("Variable " + name + " in class " + c.getName()
                            + " hides variable " + name + " from superclass " + superOwner.getName());
                        // one error per conflicting ancestor is enough
                        break;
                    }
                }
            }
        }
    }

    private static boolean isStrictSuperclassOf(ClassDef sup, ClassDef sub) {
        WurstTypeClass t = sub.attrTypC();
        WurstTypeClass cur = (t != null) ? t.extendedClass() : null;
        while (cur != null) {
            ClassDef cd = cur.getClassDef();
            if (cd == sup) return true;
            cur = cur.extendedClass();
        }
        return false;
    }

    private static boolean isSubtypeCached(WurstType actual, WurstType expected, Element site) {
        // Fast paths first
        if (actual == expected) return true;
        if (actual.equalsType(expected, site)) return true;

        return actual.isSubtypeOf(expected, site);
    }

    private void checkAnnotation(Annotation a) {
        FuncLink fl = a.attrFuncLink();
        if (fl == null) return;

        // pull once; avoid repeated virtual calls and size reads
        final var args = a.getArgs();
        final int argCount = args.size();

        // pull all parameter types once (and reuse). If FuncLink can expose an array, even better.
        final var paramTypes = fl.getParameterTypes();
        final int paramCount = paramTypes.size();

        if (argCount < paramCount) {
            a.addWarning("not enough arguments");
            return;
        } else if (argCount > paramCount) {
            a.addWarning("too many arguments");
            return;
        }

        // same count; validate pairwise
        for (int i = 0; i < argCount; i++) {
            // avoid double indexing/attr calls
            final var argExpr = args.get(i);
            final WurstType actual = argExpr.attrTyp();
            final WurstType expected = paramTypes.get(i);

            // fast path: == / equals handled inside isSubtypeCached too,
            // but doing it here keeps it branch-predictable and avoids map lookups for exact matches
            if (actual.equalsType(expected, a)) {
                continue;
            }

            if (!isSubtypeCached(actual, expected, a)) {
                // build message only on miss
                argExpr.addWarning("Expected " + expected + " but found " + actual + ".");
            }
        }
    }


    private void visit(ExprFunctionCall stmtCall) {
        String funcName = stmtCall.getFuncName();
        if (CompilerIntrinsics.isNew(stmtCall)) {
            checkGenericNew(stmtCall);
            return;
        }
        if (isConstructorThisCall(stmtCall)) {
            return;
        }
        // calculating the exprType should reveal most errors:
        stmtCall.attrTyp();

        checkFuncDefDeprecated(stmtCall);

        if (stmtCall.attrFuncLink() != null) {
            FuncLink calledFunc = stmtCall.attrFuncLink();
            if (calledFunc.getDef().attrIsDynamicClassMember()) {
                if (!stmtCall.attrIsDynamicContext()) {
                    stmtCall.addError("Cannot call dynamic function " + funcName + " from static context.");
                }
            }
            if (calledFunc.getDef() instanceof ExtensionFuncDef) {
                stmtCall.addError("Extension function " + funcName + " must be called with an explicit receiver.\n"
                        + "Try to write this." + funcName + "(...) .");
            }
        }

        // special check for filter & condition:
        if (Utils.oneOf(funcName, "Condition", "Filter") && !stmtCall.getArgs().isEmpty()) {
            Expr firstArg = stmtCall.getArgs().get(0);
            if (firstArg instanceof ExprFuncRef exprFuncRef) {
                FuncLink f = exprFuncRef.attrFuncLink();
                if (f != null) {
                    if (!(f.getReturnType() instanceof WurstTypeBool) && !(f.getReturnType() instanceof WurstTypeVoid)) {
                        firstArg.addError("Functions passed to Filter or Condition must return boolean or nothing.");
                    }
                }
            }
        }

    }

    private void checkGenericNew(ExprFunctionCall call) {
        if (!call.getArgs().isEmpty() || call.getTypeArgs().size() != 1) {
            call.addError(CompilerIntrinsics.NEW + " expects exactly one type argument and no value arguments.");
            return;
        }

        WurstType targetType = call.getTypeArgs().get(0).attrTyp();
        if (targetType instanceof WurstTypeUnknown) {
            return;
        }
        if (targetType instanceof WurstTypeTypeParam typeParam) {
            if (!isTypeParamNewGeneric(typeParam.getDef())) {
                call.addError(CompilerIntrinsics.NEW + " cannot construct unresolved type parameter "
                    + typeParam.getName() + "; use a new generic parameter such as <T:>.");
            }
            return;
        }
        if (targetType instanceof WurstTypeInterface interfaceType) {
            call.addError(CompilerIntrinsics.NEW + " cannot construct interface "
                + interfaceType.getInterfaceDef().getName() + ".");
            return;
        }
        if (!(targetType instanceof WurstTypeClass classType)) {
            call.addError(CompilerIntrinsics.NEW
                + " requires a concrete, non-abstract class type, but found " + targetType + ".");
            return;
        }

        ClassDef classDef = classType.getClassDef();
        if (classDef.attrIsAbstract()) {
            call.addError(CompilerIntrinsics.NEW + " cannot construct abstract class " + classDef.getName() + ".");
            return;
        }
        ConstructorDef constructor = zeroArgumentConstructor(classDef);
        if (constructor == null) {
            call.addError(CompilerIntrinsics.NEW + " requires class " + classDef.getName()
                + " to have a zero-argument constructor.");
            return;
        }
        if (constructor.attrIsPrivate() && !call.isSubtreeOf(classDef)) {
            call.addError(CompilerIntrinsics.NEW + " cannot access the zero-argument constructor of class "
                + classDef.getName() + ".");
        }
    }

    private ConstructorDef zeroArgumentConstructor(ClassDef classDef) {
        for (ConstructorDef constructor : classDef.getConstructors()) {
            if (constructor.getParameters().isEmpty()) {
                return constructor;
            }
        }
        return null;
    }


    @Deprecated
    private void checkParams(Element where, String preMsg, List<Expr> args, FunctionSignature sig) {
        checkParams(where, preMsg, args, sig.getParamTypes());
    }

    @Deprecated
    private void checkParams(Element where, String preMsg, List<Expr> args, List<WurstType> parameterTypes) {
        boolean isVararg = !parameterTypes.isEmpty() && Utils.getLast(parameterTypes) instanceof WurstTypeVararg;
        int minParameters = isVararg ? parameterTypes.size() - 1 : parameterTypes.size();
        if (args.size() < minParameters) {
            where.addError(preMsg + "Missing parameters.");
        } else if (!isVararg && args.size() > parameterTypes.size()) {
            where.addError(preMsg + "Too many parameters.");
        } else {
            WurstType varargBaseType = isVararg
                    ? ((WurstTypeVararg) Utils.getLast(parameterTypes)).getBaseType()
                    : null;
            for (int i = 0; i < args.size(); i++) {
                WurstType actual = args.get(i).attrTyp();
                WurstType expected;
                if (isVararg && i >= parameterTypes.size() - 1) {
                    expected = varargBaseType;
                } else {
                    expected = parameterTypes.get(i);
                }
                if (!actual.isSubtypeOf(expected, where)) {
                    args.get(i).addError(
                            preMsg + "Expected " + expected + " as parameter " + (i + 1) + " but found " + actual);
                }
            }
        }
    }

    private void visit(ExprBinary expr) {
        FuncLink def = expr.attrFuncLink();
        if (def != null) {
            FunctionSignature sig = FunctionSignature.fromNameLink(def);
            CallSignature callSig = new CallSignature(expr.getLeft(), Collections.singletonList(expr.getRight()));
            callSig.checkSignatureCompatibility(sig, "" + expr.getOp(), expr);
            // An operator is not a StmtCall, so bind the function's own type parameters from the
            // operands here: the receiver binds some during lookup, the right operand the rest.
            FunctionSignature bound = sig.matchAgainstArgs(Collections.singletonList(expr.getRight().attrTyp()), expr);
            if (bound != null) {
                checkOwnOldGenericArguments(expr, bound);
            }
        } else {
            checkNameRefDeprecated(expr, AttrFuncDef.implicitToStringForConcatOperand(expr, expr.getLeft()));
            checkNameRefDeprecated(expr, AttrFuncDef.implicitToStringForConcatOperand(expr, expr.getRight()));
        }
    }

    private void visit(ExprMemberMethod stmtCall) {
        // calculating the exprType should reveal all errors:
        stmtCall.attrTyp();
        if (stmtCall.attrCompilationUnit().getCuInfo().isLibrary()) {
            return;
        }
        if (!(stmtCall instanceof ExprMemberMethodDot)
                || !stmtCall.getFuncName().equals("toString")
                || !stmtCall.getArgs().isEmpty()
                || !(stmtCall.getParent() instanceof ExprBinary)) {
            return;
        }
        ExprBinary concat = (ExprBinary) stmtCall.getParent();
        if (concat.getOp() != WurstOperator.PLUS) {
            return;
        }
        Expr other = concat.getLeft() == stmtCall ? concat.getRight() : concat.getLeft();
        if (!(other.attrTyp() instanceof WurstTypeString)) {
            return;
        }
        if (stmtCall.getLeft().attrTyp() instanceof WurstTypeString) {
            // Removing the explicit call would leave an ordinary string operand, so the
            // implicit conversion path would not invoke this potentially non-identity method.
            return;
        }
        Expr replacement = stmtCall.getLeft();
        if (concat.getLeft() == stmtCall
                && AttrFuncDef.hasApplicablePlusOverload(replacement, concat.getRight().attrTyp())) {
            return;
        }
        if (concat.getRight() == stmtCall
                && AttrFuncDef.hasApplicablePlusOverload(concat.getLeft(), replacement.attrTyp())) {
            return;
        }
        FuncLink explicit = stmtCall.attrFuncLink();
        if (explicit != null
                && stmtCall.getLeft() instanceof ExprThis
                && explicit.getDef() == stmtCall.attrNearestFuncDef()) {
            // Explicit recursive calls on this are lowered statically. Removing the call would
            // make the implicit conversion dispatch virtually and could select an override.
            return;
        }
        FuncLink inferred = AttrFuncDef.findToStringConversion(stmtCall.getLeft());
        if (explicit != null && explicit.equals(inferred)) {
            stmtCall.addWarning(AttrFuncDef.REDUNDANT_TO_STRING_WARNING);
        }
    }

    private void visit(ExprNewObject stmtCall) {
        stmtCall.attrTyp();
        stmtCall.attrConstructorDef();
    }

    private void visit(Modifiers modifiers) {
        boolean hasVis = false;
        boolean isStatic = false;
        for (Modifier m : modifiers) {
            if (m instanceof VisibilityModifier) {
                if (hasVis) {
                    m.addError("Each element can only have one visibility modifier (public, private, ...)");
                }
                hasVis = true;
            } else if (m instanceof ModStatic) {
                if (isStatic) {
                    m.addError("double static? - what r u trying to do?");
                }
                isStatic = true;
            }
        }
    }

    private void visit(StmtReturn s) {
        if (s.attrNearestExprStatementsBlock() != null) {
            ExprStatementsBlock e = s.attrNearestExprStatementsBlock();
            boolean closureImplementationBlock = isClosureImplementationBlock(e);
            if (!closureImplementationBlock && e.getReturnStmt() != s) {
                s.addError("Return in a statements block can only be at the end.");
                return;
            }
            if (s.getReturnedObj() instanceof Expr) {
                Expr expr = (Expr) s.getReturnedObj();
                if (expr.attrTyp().isVoid()) {
                    s.addError("Cannot return void from statements block.");
                }
            } else {
                if (!closureImplementationBlock || !closureReturnsVoid(e)) {
                    s.addError("Cannot have empty return statement in statements block.");
                }
            }
        } else {
            FunctionImplementation func = s.attrNearestFuncDef();
            if (func == null) {
                s.addError("return statements can only be used inside functions");
                return;
            }
            checkReturnInFunc(s, func);
        }
    }

    private boolean isClosureImplementationBlock(ExprStatementsBlock block) {
        Element parent = block.getParent();
        return parent instanceof ExprClosure exprClosure && exprClosure.getImplementation() == block;
    }

    private boolean closureReturnsVoid(ExprStatementsBlock block) {
        Element parent = block.getParent();
        if (!(parent instanceof ExprClosure closure)) {
            return false;
        }
        FuncLink abstractMethod = closure.attrClosureAbstractMethod();
        return abstractMethod != null && abstractMethod.getReturnType().isVoid();
    }

    /**
     * Jass takes an integer where a real is stored or passed, but pjass rejects one returned from a function
     * declared to return a real. Inlining would hide that return from pjass and leave the integer in an
     * operand, where {@code f(n) / m} is the integer division {@code n / m}. A legacy target accepts it, so the
     * translation keeps such a function a call ({@code FunctionFlagEnum.RETURNS_INT_AS_REAL}).
     */
    public static boolean isIntReturnedAsJassReal(WurstType returnedType, WurstType returnType, StmtReturn s) {
        WurstType returned = rootOfNativeType(returnedType);
        return rootOfNativeType(returnType) instanceof WurstTypeReal
            && (returned instanceof WurstTypeInt || returned instanceof WurstTypeIntLiteral)
            && Utils.isJassCode(s);
    }

    /** A Jass {@code type myint extends integer} is an integer here, as it is to pjass. */
    private static WurstType rootOfNativeType(WurstType type) {
        return type instanceof WurstNativeType nativeType ? nativeType.rootSupertype() : type;
    }

    private void checkReturnInFunc(StmtReturn s, FunctionImplementation func) {
        WurstType returnType = func.attrReturnTyp();
        if (s.getReturnedObj() instanceof Expr) {
            Expr returned = (Expr) s.getReturnedObj();
            if (returnType.isSubtypeOf(WurstTypeVoid.instance(), s)) {
                s.addError("Cannot return a value from a function which returns nothing");
            } else {
                WurstType returnedType = returned.attrTyp();
                if (isIntReturnedAsJassReal(returnedType, returnType, s)) {
                    String message = "Cannot convert returned value from integer to real: "
                        + "a function which returns real must return a real, for example I2R(...).";
                    if (legacyJassTypeChecks) {
                        s.addWarning(message);
                    } else {
                        s.addError(message);
                    }
                    return;
                }
                if (!returnedType.isSubtypeOf(returnType, s)) {
                    // NEW: Allow returning null for generic type parameters
                    if (returnedType instanceof WurstTypeNull &&
                        (returnType instanceof WurstTypeBoundTypeParam || returnType instanceof WurstTypeTypeParam)) {
                        // Allow null return for generic type parameters
                        // The translator will handle substituting default values for primitives
                        return;
                    }

                    if (legacyJassTypeChecks && Utils.isJassCode(s)) {
                        // Pre-1.24 Blizzard common.j/blizzard.j contain functions that
                        // return a value whose type does not match the declared return type
                        // (e.g. returning a trigger as event, a real as integer, or a widget
                        // as destructable). The weakly-typed Jass VM tolerates these, and we
                        // cannot edit the game-provided scripts, so for legacy targets we
                        // downgrade to a warning for input Jass instead of failing the build.
                        s.addWarning("Cannot return " + returnedType + ", expected expression of type " + returnType);
                        return;
                    }

                    s.addError("Cannot return " + returnedType + ", expected expression of type " + returnType);
                }
            }
        } else { // empty return
            if (!returnType.isSubtypeOf(WurstTypeVoid.instance(), s)) {
                s.addError("Missing return value");
            }
        }
    }

    private void visit(ClassDef classDef) {
        checkTypeName(classDef, classDef.getName());
        if (!(classDef.getExtendedClass() instanceof NoTypeExpr)
            && !(classDef.getExtendedClass().attrTyp() instanceof WurstTypeClass)) {
            classDef.getExtendedClass().addError("Classes may only extend other classes.");
        }
        if (classDef.isInnerClass() && !classDef.attrIsStatic()) {
            classDef.addError("At the moment only static inner classes are supported.");
        }

        checkFieldShadowing(classDef);
    }

    private void checkTypeName(Element source, String name) {
        if (!Character.isUpperCase(name.charAt(0))) {
            source.addWarning("Type names should start with upper case characters.");
        }
    }

    private void visit(ModuleDef moduleDef) {
        checkTypeName(moduleDef, moduleDef.getName());
        // calculate all functions to find possible errors
        moduleDef.attrNameLinks();
    }

    private void visit(ExprDestroy stmtDestroy) {
        if (stmtDestroy.getDestroyedObj() instanceof ExprThis) {
            if (isInConstructor(stmtDestroy)) {
                stmtDestroy.addWarning("Should not destroy 'this' in constructor, because 'new' would return an invalid object.\nMove destruction logic into a separate function outside the constructor.\nThis will be an error in the future.");
            }
        }

        WurstType typ = stmtDestroy.getDestroyedObj().attrTyp();
        if (typ instanceof WurstTypeModule) {

        } else if (typ instanceof WurstTypeClass c) {
            checkDestroyClass(stmtDestroy, c);
        } else if (typ instanceof WurstTypeInterface i) {
            checkDestroyInterface(stmtDestroy, i);
        } else {
            stmtDestroy.addError("Cannot destroy objects of type " + typ);
        }
    }

    private void checkDestroyInterface(ExprDestroy stmtDestroy, WurstTypeInterface i) {
        if (i.isStaticRef()) {
            stmtDestroy.addError("Cannot destroy interface " + i);
        }
    }

    private void checkDestroyClass(ExprDestroy stmtDestroy, WurstTypeClass c) {
        if (c.isStaticRef()) {
            stmtDestroy.addError("Cannot destroy class " + c);
        }
        calledFunctions.put(stmtDestroy.attrNearestScope(), c.getClassDef().getOnDestroy());
    }

    private void visit(ExprVarAccess e) {
        checkVarRef(e, e.attrIsDynamicContext());
    }

    private void visit(WImport wImport) {
        if (wImport.attrImportedPackage() == null) {
            if (!wImport.getPackagename().equals("NoWurst")) {
                wImport.addError("Could not find imported package " + wImport.getPackagename());
            }
            return;
        }
        if (!wImport.attrImportedPackage().getName().equals("Wurst")
                && wImport.attrImportedPackage().getName().equals(wImport.attrNearestNamedScope().getName())) {
            wImport.addError("Packages cannot import themselves");
        }
    }

    /**
     * check if the nameRef e is accessed correctly i.e. not using a dynamic
     * variable from a static context
     *
     * @param e
     * @param dynamicContext
     */
    private void checkVarRef(NameRef e, boolean dynamicContext) {
        NameLink link = e.attrNameLink();
        if (link == null || link instanceof OtherLink) {
            return;
        }
        NameDef def = link.getDef();
        checkJassAccessingWurstSymbol(e, def);
        if (def instanceof GlobalVarDef g) {
            if (g.attrIsDynamicClassMember() && !dynamicContext) {
                e.addError("Cannot reference dynamic variable " + e.getVarName() + " from static context.");
            }
        }
        checkNameRefDeprecated(e, def);
        if (e.attrTyp() instanceof WurstTypeNamedScope) {
            WurstTypeNamedScope wtns = (WurstTypeNamedScope) e.attrTyp();
            if (wtns.isStaticRef()) {
                if (isUsedAsReceiverInExprMember(e) && isNewGenericTypeDef(def)) {
                    Element parent = e.getParent();
                    parent.addError(
                        "Cannot access members via generic type '" + def.getName() + "' without specialization.\n"
                            + "New generics (<T:>) require a concrete specialization; use an instance receiver instead."
                    );
                    return;
                }
                if (!isUsedAsReceiverInExprMember(e)) {
                    e.addError("Reference to " + e.getVarName() + " cannot be used as an expression.");
                } else if (e.getParent() instanceof ExprMemberMethodDotDot) {
                    e.addError("Reference to " + e.getVarName()
                            + " cannot be used with the cascade operator. Only dynamic objects are allowed.");
                } else if (e.getParent() instanceof ExprMemberMethod) {
                    ExprMemberMethod em = (ExprMemberMethod) e.getParent();
                    if (em.attrFuncDef() instanceof ExtensionFuncDef) {
                        e.addError("Reference to " + e.getVarName()
                                + " can only be used for calling static methods, but not for calling extension method method '" + em.getFuncName() + "'.");
                    }


                }
            }
        }

    }

    private boolean isUsedAsReceiverInExprMember(Expr e) {
        if (e.getParent() instanceof ExprMember) {
            ExprMember em = (ExprMember) e.getParent();
            return em.getLeft() == e;
        } else if (e.getParent() instanceof StmtForIn) {
            // if we write for x in E, then it actually calls E.iterator(), so it is used in an ExprMember
            StmtForIn parent = (StmtForIn) e.getParent();
            return parent.getIn() == e;
        } else if (e.getParent() instanceof StmtForFrom) {
            StmtForFrom parent = (StmtForFrom) e.getParent();
            return parent.getIn() == e;
        }
        return false;
    }

    private void checkTypeBinding(HasTypeArgs e) {
        VariableBinding mapping = e.match(new HasTypeArgs.Matcher<VariableBinding>() {

            @Override
            public VariableBinding case_ExprNewObject(ExprNewObject e) {
                return e.attrTyp().getTypeArgBinding();
            }

            @Override
            public VariableBinding case_ModuleUse(ModuleUse moduleUse) {
                // A module's type parameters may carry bounds, and the use is the only place where
                // both the parameter and the argument chosen for it are in view. Pair them by
                // position, stopping at the shorter list so a wrong arity is reported once, by the
                // expander, rather than again here as an unsatisfied bound.
                ModuleDef def = moduleUse.attrModuleDef();
                if (def == null) {
                    return null;
                }
                VariableBinding mapping = VariableBinding.emptyMapping();
                int paired = Math.min(def.getTypeParameters().size(), moduleUse.getTypeArgs().size());
                for (int i = 0; i < paired; i++) {
                    TypeParamDef tp = def.getTypeParameters().get(i);
                    mapping = mapping.set(tp, new WurstTypeBoundTypeParam(tp,
                            moduleUse.getTypeArgs().get(i).attrTyp(), moduleUse));
                }
                return mapping;
            }

            @Override
            public VariableBinding case_TypeExprSimple(TypeExprSimple e) {
                return e.attrTyp().getTypeArgBinding();
            }

            @Override
            public VariableBinding case_ExprFunctionCall(ExprFunctionCall e) {
                if (isConstructorThisCall(e)) {
                    return null;
                }
                return e.attrTyp().getTypeArgBinding();
            }

            @Override
            public VariableBinding case_ExprMemberMethodDot(ExprMemberMethodDot e) {
                return e.attrTyp().getTypeArgBinding();
            }

            @Override
            public VariableBinding case_ExprMemberMethodDotDot(ExprMemberMethodDotDot e) {
                return e.attrTyp().getTypeArgBinding();
            }

            @Override
            public VariableBinding case_ExprMemberMethodQuestionDot(ExprMemberMethodQuestionDot e) {
                return e.attrTyp().getTypeArgBinding();
            }
        });
        if (mapping == null) {
            return;
        }

        for (Tuple2<TypeParamDef, WurstTypeBoundTypeParam> t : mapping) {
            WurstTypeBoundTypeParam boundTyp = t._2();
            WurstType typ = boundTyp.getBaseType();

            TypeParamDef tp = t._1();
            if (isTypeParamNewGeneric(tp)) {
                checkBoundsSatisfied(e, tp, typ);
            } else { // old style generics
                // A type written inside a new-generic declaration already gets the flavor error.
                if (!(e instanceof ModuleUse) && !(e instanceof TypeExpr && isInsideNewGenericOwner(e))) {
                    checkOldGenericArgument(e, tp, typ);
                }

                if (!typ.isTranslatedToInt() && !(e instanceof ModuleUse)) {
                    String toIndexFuncName = ImplicitFuncs.toIndexFuncName(typ);
                    String fromIndexFuncName = ImplicitFuncs.fromIndexFuncName(typ);
                    Collection<FuncLink> toIndexFuncs = ImplicitFuncs.findToIndexFuncs(typ, e);
                    Collection<FuncLink> fromIndexFuncs = ImplicitFuncs.findFromIndexFuncs(typ, e);
                    if (toIndexFuncs.isEmpty()) {
                        e.addError("Type parameters can only be bound to ints and class types, but " + "not to " + typ
                                + ".\n" + "You can provide functions " + toIndexFuncName + " and " + fromIndexFuncName
                                + " to use this type " + "with generics.");
                    } else if (fromIndexFuncs.isEmpty()) {
                        e.addError("Could not find function " + fromIndexFuncName + " which is required to use " + typ
                                + " with generics.");
                    } else {
                        if (toIndexFuncs.size() > 1) {
                            e.addError("There is more than one function named " + toIndexFuncName);
                        }
                        if (fromIndexFuncs.size() > 1) {
                            e.addError("There is more than one function named " + fromIndexFuncName);
                        }
                        NameDef toIndex = Utils.getFirst(toIndexFuncs).getDef();
                        if (toIndex instanceof FuncDef toIndexF) {

                            if (toIndexF.getParameters().size() != 1) {
                                toIndexF.addError("Must have exactly one parameter");

                            } else if (!toIndexF.getParameters().get(0).attrTyp().equalsType(typ, e)) {
                                toIndexF.addError("Parameter must be of type " + typ);
                            }

                            WurstType returnType = toIndexF.attrReturnTyp();
                            if (!returnType.equalsType(WurstTypeInt.instance(), e)) {
                                toIndexF.addError("Return type must be of type int " + " but was " + returnType);
                            }
                        } else {
                            toIndex.addError("This should be a function.");
                        }

                        NameDef fromIndex = Utils.getFirst(fromIndexFuncs).getDef();
                        if (fromIndex instanceof FuncDef fromIndexF) {

                            if (fromIndexF.getParameters().size() != 1) {
                                fromIndexF.addError("Must have exactly one parameter");

                            } else if (!fromIndexF.getParameters().get(0).attrTyp()
                                    .equalsType(WurstTypeInt.instance(), e)) {
                                fromIndexF.addError("Parameter must be of type int");
                            }

                            WurstType returnType = fromIndexF.attrReturnTyp();
                            if (!returnType.equalsType(typ, e)) {
                                fromIndexF.addError("Return type must be of type " + typ + " but was " + returnType);
                            }

                        } else {
                            fromIndex.addError("This should be a function.");
                        }
                    }
                }
            }
        }
    }

    public static boolean isTypeParamNewGeneric(TypeParamDef tp) {
        return tp.getTypeParamConstraints() instanceof TypeExprList;
    }

    /**
     * Checks the bounds of the callee's type parameters against the type arguments this call
     * inferred. The call signature is the only place both are known, since the return type alone
     * usually mentions none of them.
     */
    private void checkCallBounds(StmtCall call) {
        FunctionSignature sig = call.attrFunctionSignature();
        if (sig == null) {
            return;
        }
        VariableBinding mapping = sig.getMapping();
        if (mapping == null) {
            return;
        }
        for (Tuple2<TypeParamDef, WurstTypeBoundTypeParam> t : mapping) {
            checkBoundsSatisfied(call, t._1(), t._2().getBaseType());
        }
        checkOwnOldGenericArguments(call, sig);
    }

    /**
     * A generic function's own parameters are bound at the call, often by inference. Those of the
     * receiver's class are not: they were checked where the receiver's type was chosen.
     */
    private void checkOwnOldGenericArguments(Element call, FunctionSignature sig) {
        VariableBinding mapping = sig.getMapping();
        if (mapping == null || !(sig.getDef() instanceof AstElementWithTypeParameters callee)) {
            return;
        }
        for (Tuple2<TypeParamDef, WurstTypeBoundTypeParam> t : mapping) {
            if (!isTypeParamNewGeneric(t._1()) && callee.getTypeParameters().contains(t._1())) {
                checkOldGenericArgument(call, t._1(), t._2().getBaseType());
            }
        }
    }

    /**
     * An old-style generic stores its type parameter as an integer, converting other types through
     * their toIndex and fromIndex functions. Those are chosen before new-style generics are
     * specialised, so a new-style type parameter would reach it unconverted. None is guaranteed to
     * be stored as an integer: even an unbounded one may be instantiated with a handle or a real.
     */
    private void checkOldGenericArgument(Element location, TypeParamDef tp, WurstType typ) {
        TypeParamDef arg = asTypeParam(typ.normalize());
        if (arg == null || !isTypeParamNewGeneric(arg)) {
            return;
        }
        String generic = ((NameDef) tp.getParent().getParent()).getName();
        String reason = TypeClassConstraints.hasHandleBound(arg)
                ? arg.getName() + " is a handle type"
                : arg.getName() + " may be a handle, real or string";
        location.addError("Old-style generic " + generic + " cannot be instantiated with the new-style type parameter "
                + arg.getName() + ": " + generic + " stores " + tp.getName() + " as an integer, but " + reason
                + ".\nMake " + generic + " new-style by declaring its type parameter as <" + tp.getName() + ":>.");
    }

    /**
     * Every bound on a type parameter must have an instance for the type it was bound to, checked
     * where the type argument is chosen so the message can name both.
     */
    private void checkBoundsSatisfied(Element location, TypeParamDef tp, WurstType typ) {
        List<InterfaceDef> bounds = TypeClassConstraints.boundInterfaces(tp);
        boolean handleBound = TypeClassConstraints.hasHandleBound(tp);
        if (bounds.isEmpty() && !handleBound || typ instanceof WurstTypeUnknown) {
            return;
        }
        WurstType normalized = typ.normalize();
        if (handleBound && normalized instanceof WurstTypeNull) {
            location.addError("Cannot infer a handle type argument from null. Specify a concrete handle type.");
            return;
        }
        TypeParamDef abstractArg = asTypeParam(normalized);
        if (abstractArg != null) {
            // The argument is another type parameter, so no instance exists yet. It can only supply
            // the bound if it declares it itself; otherwise the call is unsatisfiable no matter what
            // the outer generic is later instantiated with.
            if (handleBound && !TypeClassConstraints.hasHandleBound(abstractArg)) {
                location.addError("Type parameter " + abstractArg.getName() + " does not satisfy the bound "
                        + tp.getName() + ": handle.\nAdd the bound to " + abstractArg.getName()
                        + ", as in <" + abstractArg.getName() + ": handle>.");
            }
            for (InterfaceDef bound : bounds) {
                if (!TypeClassConstraints.boundInterfaces(abstractArg).contains(bound)) {
                    location.addError("Type parameter " + abstractArg.getName() + " does not satisfy the bound "
                            + tp.getName() + ": " + bound.getName() + ".\nAdd the bound to " + abstractArg.getName()
                            + ", as in <" + abstractArg.getName() + ": " + bound.getName() + ">.");
                }
            }
            return;
        }
        if (handleBound && !normalized.isSubtypeOf(WurstTypeHandle.instance(), location)) {
            location.addError("Type " + normalized + " does not satisfy the bound " + tp.getName()
                    + ": handle. Only handle types can be used here.");
        }
        for (InterfaceDef bound : bounds) {
            if (TypeClassInstances.find(bound, normalized) == null) {
                location.addError("Type " + normalized + " does not satisfy the bound " + tp.getName() + ": "
                        + bound.getName() + ".\nDeclare 'implements " + bound.getName() + "<" + normalized
                        + ">' in the package of " + bound.getName() + " or of " + normalized + ".");
            }
        }
    }

    /** The type parameter this type stands for, when it is still abstract. */
    private static @Nullable TypeParamDef asTypeParam(WurstType typ) {
        if (typ instanceof WurstTypeTypeParam tp) {
            return tp.getDef();
        }
        if (typ instanceof WurstTypeBoundTypeParam bound) {
            return asTypeParam(bound.getBaseType().normalize());
        }
        return null;
    }

    /** Every bound written on a type parameter must be usable as a type class. */
    private void checkTypeParamBounds(TypeParamDef tp) {
        for (TypeExpr boundExpr : TypeClassConstraints.boundExprs(tp)) {
            String reason = TypeClassConstraints.invalidBoundReason(boundExpr);
            if (reason != null) {
                boundExpr.addError("Invalid bound on type parameter " + tp.getName() + ": " + reason);
            }
        }
    }

    /**
     * Checks one instance declaration: it must name a usable interface and type, live in a package
     * permitted by the orphan rule, be the only instance for its pair, and implement every
     * requirement exactly once.
     */
    private void checkInstanceDecl(InstanceDecl decl) {
        InterfaceDef iface = TypeClassInstances.declaredInterface(decl);
        if (iface == null) {
            decl.addError("An instance must name an interface applied to one type, as in "
                    + "'implements Indexable<vec2>'.");
            return;
        }
        if (iface.getTypeParameters().size() != 1) {
            decl.addError("Interface " + iface.getName() + " cannot be used as a type class: a bound requires "
                    + "exactly one type parameter, but it has " + iface.getTypeParameters().size() + ".");
            return;
        }
        WurstType instanceType = TypeClassInstances.instanceType(decl);
        if (instanceType == null || instanceType instanceof WurstTypeUnknown) {
            decl.addError("Could not resolve the type this instance is declared for.");
            return;
        }

        if (!iface.getExtendsList().isEmpty()) {
            decl.addError("Interface " + iface.getName() + " extends another interface, which is not supported"
                    + " for type classes: the requirements of a bound are the interface's own functions.");
            return;
        }
        FuncDef genericRequirement = TypeClassConstraints.firstGenericMethod(iface);
        if (genericRequirement != null) {
            decl.addError(iface.getName() + "." + genericRequirement.getName() + " has its own type parameters,"
                    + " which is not supported for a type class: a requirement may only use the interface's"
                    + " type parameter.");
            return;
        }

        checkInstanceIsNotOrphan(decl, iface, instanceType);
        checkInstanceIsUnique(decl, iface, instanceType);
        checkInstanceIsComplete(decl, iface, instanceType);
    }

    private void checkInstanceIsNotOrphan(InstanceDecl decl, InterfaceDef iface, WurstType instanceType) {
        List<WPackage> allowed = TypeClassInstances.candidatePackages(iface, instanceType);
        PackageOrGlobal declaredIn = decl.attrNearestPackage();
        if (!(declaredIn instanceof WPackage p) || allowed.contains(p)) {
            return;
        }
        StringBuilder allowedNames = new StringBuilder();
        for (WPackage a : allowed) {
            if (allowedNames.length() > 0) {
                allowedNames.append(" or ");
            }
            allowedNames.append(a.getName());
        }
        decl.addError("An instance must be declared with its interface or with its type, but this one is in "
                + p.getName() + ".\nMove it to " + allowedNames + ".\nThis keeps a type class instance the same "
                + "everywhere, independent of which packages happen to be imported.");
    }

    private void checkInstanceIsUnique(InstanceDecl decl, InterfaceDef iface, WurstType instanceType) {
        for (WPackage p : TypeClassInstances.candidatePackages(iface, instanceType)) {
            for (InstanceDecl other : TypeClassInstances.declaredIn(p)) {
                if (other != decl && TypeClassInstances.matches(other, iface, instanceType)) {
                    decl.addError("There is already an instance of " + iface.getName() + " for " + instanceType
                            + ", declared in " + p.getName() + " at line " + other.getSource().getLine()
                            + ".\nA type may implement an interface as a type class only once.");
                    return;
                }
            }
        }
    }

    private void checkInstanceIsComplete(InstanceDecl decl, InterfaceDef iface, WurstType instanceType) {
        // The requirement is written in terms of the interface's type parameter, so compare against
        // it with that parameter replaced by the type this instance is for.
        TypeParamDef ifaceParam = iface.getTypeParameters().get(0);
        VariableBinding binding = VariableBinding.emptyMapping()
                .set(ifaceParam, new WurstTypeBoundTypeParam(ifaceParam, instanceType, decl));

        // An interface may overload a requirement name, so pair each requirement with the
        // implementation that matches its signature; the lowering selects the same one.
        StringBuilder missing = new StringBuilder();
        Set<FuncDef> used = Collections.newSetFromMap(new IdentityHashMap<>());
        for (FuncDef requirement : iface.getMethods()) {
            FuncDef impl = TypeClassInstances.findImplementation(decl, requirement, instanceType);
            if (impl == null || !used.add(impl)) {
                missing.append("\n    ").append(signatureText(requirement, binding));
                continue;
            }
            checkInstanceMethodSignature(impl, requirement, binding, iface);
        }
        if (missing.length() > 0) {
            decl.addError("This instance of " + iface.getName() + " must implement:" + missing);
        }
        for (FuncDef provided : decl.getMethods()) {
            if (!used.contains(provided)) {
                provided.addError(provided.getName() + " does not implement any requirement of "
                        + iface.getName() + ", so it cannot be defined in this instance.");
            }
        }
    }

    /**
     * An instance method must match its requirement exactly once the interface's type parameter is
     * replaced by the instance type. Matching on the name alone would let a wrongly typed
     * implementation be selected and emitted, which the backend cannot catch.
     */
    private void checkInstanceMethodSignature(FuncDef provided, FuncDef requirement,
                                              VariableBinding binding, InterfaceDef iface) {
        List<WurstType> expectedParams = new ArrayList<>();
        for (WParameter p : requirement.getParameters()) {
            expectedParams.add(p.attrTyp().setTypeArgs(binding));
        }
        if (provided.getParameters().size() != expectedParams.size()) {
            provided.addError(provided.getName() + " must take " + expectedParams.size()
                    + " parameter(s) to implement " + iface.getName() + "."
                    + "\nExpected: " + signatureText(requirement, binding));
            return;
        }
        for (int i = 0; i < expectedParams.size(); i++) {
            WParameter actual = provided.getParameters().get(i);
            WurstType expected = expectedParams.get(i);
            if (!actual.attrTyp().equalsType(expected, actual)) {
                actual.addError("Parameter " + actual.getName() + " should have type " + expected
                        + " to implement " + iface.getName() + "." + provided.getName() + ", but has "
                        + actual.attrTyp() + ".");
            }
        }
        WurstType expectedReturn = requirement.attrReturnTyp().setTypeArgs(binding);
        if (!provided.attrReturnTyp().equalsType(expectedReturn, provided)) {
            provided.addError(provided.getName() + " should return " + expectedReturn + " to implement "
                    + iface.getName() + ", but returns " + provided.attrReturnTyp() + ".");
        }
    }

    private String signatureText(FuncDef requirement, VariableBinding binding) {
        StringBuilder sb = new StringBuilder("function ").append(requirement.getName()).append("(");
        boolean first = true;
        for (WParameter p : requirement.getParameters()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(p.attrTyp().setTypeArgs(binding)).append(" ").append(p.getName());
        }
        sb.append(")");
        WurstType returnType = requirement.attrReturnTyp().setTypeArgs(binding);
        if (!(returnType instanceof WurstTypeVoid)) {
            sb.append(" returns ").append(returnType);
        }
        return sb.toString();
    }

    private void checkFuncRef(FuncRef ref) {
        if (isConstructorThisCall(ref)) {
            return;
        }
        if (ref.getFuncName().isEmpty()) {
            ref.addError("Missing function name.");
        }
        checkFuncDefDeprecated(ref);
        FuncLink called = ref.attrFuncLink();
        if (called == null) {
            return;
        }
        checkJassAccessingWurstSymbol(ref, called.getDef());
        WScope scope = ref.attrNearestFuncDef();
        if (scope == null) {
            scope = ref.attrNearestScope();
        }
        if (!(ref instanceof ExprFuncRef)) { // ExprFuncRef is not a direct call
            calledFunctions.put(scope, called.getDef());
        }
    }

    /**
     * Warn when Jass code (war3map.j or any .j file) references a symbol defined in a Wurst (.wurst/.jurst) file.
     * The Wurst→Jass relationship is one-way: Wurst compiles to Jass, so Wurst can call Jass natives,
     * but Jass cannot call Wurst-generated functions (their names get mangled by the Wurst compiler).
     */
    private void checkJassAccessingWurstSymbol(Element ref, NameDef def) {
        String callerFile = ref.attrSource().getFile();
        if (!callerFile.endsWith(".j")) {
            return;
        }
        String defFile = def.attrSource().getFile();
        if (defFile.endsWith(".wurst") || defFile.endsWith(".jurst")) {
            ref.addError("Jass code cannot access Wurst symbol '" + def.getName() + "' defined in " + defFile + ".\n"
                + "The Wurst\u2192Jass relationship is one-way: Wurst can call Jass, but Jass cannot call Wurst-defined symbols "
                + "(their names are mangled by the Wurst compiler).");
        }
    }

    private void checkNameRefDeprecated(Element trace, NameLink link) {
        if (link != null) {
            checkNameRefDeprecated(trace, link.getDef());
        }

    }

    private void checkNameRefDeprecated(Element trace, NameDef def) {
        if (def != null && def.hasAnnotation("@deprecated")) {
            Annotation annotation = def.getAnnotation("@deprecated");
            String msg = annotation.getAnnotationMessage();
            msg = (msg == null || msg.isEmpty()) ? "It shouldn't be used and will be removed in the future." : msg;
            trace.addWarning("<" + def.getName() + "> is deprecated. " + msg);
        }
    }

    private void checkFuncDefDeprecated(FuncRef ref) {
        checkNameRefDeprecated(ref, ref.attrFuncLink());
    }

    private void checkFuncRef(ExprFuncRef ref) {
        FuncLink called = ref.attrFuncLink();
        if (called == null) {
            return;
        }
        if (ref.attrTyp() instanceof WurstTypeCode) {
            if (called.getDef().attrParameterTypesIncludingReceiver().size() > 0) {
                String msg = "Can only use functions without parameters in 'code' function references.";
                if (called.getDef().attrIsDynamicClassMember()) {
                    msg += "\nNote that " + called.getName()
                            + " is a dynamic function and thus has an implicit parameter 'this'.";
                }
                ref.addError(msg);
            }
        }
    }

    private void checkModifiers(final HasModifier e) {
        final boolean inParams = e.getParent() instanceof WParameters;

        for (final Modifier m : e.getModifiers()) {
            if (m instanceof WurstDoc) continue;
            if (m instanceof ModVararg && inParams) continue;

            final boolean isJurst = m.attrSource().getFile().endsWith(".jurst");

            final StringBuilder[] error = {null}; // lazily allocate only if needed

            e.match(new HasModifier.MatcherVoid() {

                @SafeVarargs
                private final void check(Class<? extends Modifier>... allowed) {
                    if (allowed.length == 0) {
                        if (error[0] == null) error[0] = new StringBuilder(96);
                        error[0].setLength(0);
                        error[0].append("Type Parameters must not have modifiers");
                        return;
                    }

                    boolean isAllowed = false;
                    for (Class<? extends Modifier> a : allowed) {
                        String modName = m.getClass().getName();
                        String allowedName = a.getName();
                        if (modName.startsWith(allowedName)) {
                            isAllowed = true;
                            break;
                        }
                    }
                    if (isAllowed) return;

                    if (error[0] == null) {
                        error[0] = new StringBuilder(160);
                        error[0].append("Modifier ")
                            .append(printMod(m))
                            .append(" not allowed for ")
                            .append(Utils.printElement(e))
                            .append(". Allowed: ");
                    } else {
                        error[0].append(", ");
                    }

                    boolean first = true;
                    for (Class<? extends Modifier> c : allowed) {
                        if (!first) error[0].append(", ");
                        error[0].append(printMod(c));
                        first = false;
                    }
                }

                @Override
                public void case_WParameter(WParameter wParameter) {
                    check(ModConstant.class);
                }

                @Override
                public void case_WShortParameter(WShortParameter wShortParameter) {
                    check(ModConstant.class);
                }

                @Override
                public void case_TypeParamDef(TypeParamDef typeParamDef) {
                    check();
                }

                @Override
                public void case_NativeType(NativeType nativeType) {
                    check(VisibilityPublic.class);
                }

                @Override
                public void case_NativeFunc(NativeFunc nativeFunc) {
                    check(VisibilityPublic.class, Annotation.class);
                }

                @Override
                public void case_ModuleInstanciation(ModuleInstanciation moduleInstanciation) {
                    check(VisibilityPrivate.class, VisibilityProtected.class);
                }

                @Override
                public void case_ModuleDef(ModuleDef moduleDef) {
                    check(VisibilityPublic.class);
                }

                @Override
                public void case_LocalVarDef(LocalVarDef localVarDef) {
                    check(ModConstant.class);
                    if (localVarDef.hasAnnotation("@compiletime")) {
                        localVarDef.getAnnotation("@compiletime")
                            .addWarning("The annotation '@compiletime' has no effect on variables.");
                    }
                }

                @Override
                public void case_GlobalVarDef(GlobalVarDef g) {
                    if (g.attrNearestClassOrModule() != null) {
                        check(VisibilityPublic.class, VisibilityPrivate.class, VisibilityProtected.class,
                            ModStatic.class, ModConstant.class, ModReadonly.class, Annotation.class);
                    } else {
                        check(VisibilityPublic.class, ModConstant.class, ModReadonly.class, Annotation.class);
                    }
                    if (g.attrIsDynamicClassMember() && g.hasAnnotation("@compiletime")) {
                        g.getAnnotation("@compiletime")
                            .addWarning("The annotation '@compiletime' has no effect on instance fields.");
                    }
                }

                @Override
                public void case_FuncDef(FuncDef f) {
                    if (f.attrNearestStructureDef() != null) {
                        if (f.attrNearestStructureDef() instanceof InterfaceDef) {
                            check(VisibilityPrivate.class, VisibilityProtected.class,
                                ModAbstract.class, ModOverride.class, Annotation.class);
                        } else {
                            check(VisibilityPrivate.class, VisibilityProtected.class,
                                ModAbstract.class, ModOverride.class, ModStatic.class, Annotation.class);
                            if (f.attrNearestStructureDef() instanceof ClassDef) {
                                if (f.attrIsStatic() && f.attrIsAbstract()) {
                                    f.addError("Static functions cannot be abstract.");
                                }
                            }
                        }
                    } else {
                        check(VisibilityPublic.class, Annotation.class);
                    }
                    if (f.attrIsCompiletime()) {
                        if (f.getParameters().size() > 0) {
                            f.addError("Functions annotated '@compiletime' may not take parameters.\n"
                                + "Note: The annotation marks functions to be executed by wurst at compiletime.");
                        } else if (f.attrIsDynamicClassMember()) {
                            f.addError("Functions annotated '@compiletime' must be static.\n"
                                + "Note: The annotation marks functions to be executed by wurst at compiletime.");
                        }
                    }
                    if (HotReloadHooks.isHook(f)) {
                        if (f.getParameters().size() > 0) {
                            f.addError("Functions annotated '@onHotReload' may not take parameters.\n"
                                + "Note: A Lua hot reload calls them, with nothing, once it installed a payload.");
                        } else if (f.attrIsDynamicClassMember()) {
                            f.addError("Functions annotated '@onHotReload' must be static.\n"
                                + "Note: A Lua hot reload calls them, with nothing, once it installed a payload.");
                        } else if (HotReloadHooks.isGeneric(f)) {
                            f.addError("Functions annotated '@onHotReload' may not be generic.\n"
                                + "Note: A Lua hot reload calls them, with nothing, once it installed a payload.");
                        }
                    }
                }

                @Override
                public void case_ExtensionFuncDef(ExtensionFuncDef extensionFuncDef) {
                    check(VisibilityPublic.class, Annotation.class);
                }

                @Override
                public void case_ConstructorDef(ConstructorDef constructorDef) {
                    check(VisibilityPrivate.class);
                }

                @Override
                public void case_ClassDef(ClassDef classDef) {
                    check(VisibilityPublic.class, ModAbstract.class, ModStatic.class);
                    if (!classDef.isInnerClass() && classDef.attrIsStatic()) {
                        classDef.addError("Top-level class " + classDef.getName()
                            + " cannot be static. Only inner classes can be declared static.");
                    }
                }

                @Override
                public void case_InterfaceDef(InterfaceDef interfaceDef) {
                    check(VisibilityPublic.class);
                }

                @Override
                public void case_InstanceDecl(InstanceDecl instanceDecl) {
                    check(VisibilityPublic.class);
                }

                @Override
                public void case_TupleDef(TupleDef tupleDef) {
                    check(VisibilityPublic.class);
                }

                @Override
                public void case_WPackage(WPackage wPackage) {
                    check();
                }

                @Override
                public void case_EnumDef(EnumDef enumDef) {
                    check(VisibilityPublic.class);
                }

                @Override
                public void case_EnumMember(EnumMember enumMember) {
                    check();
                }
            });

            if (error[0] != null && error[0].length() > 0) {
                if (isJurst) {
                    m.addWarning(error[0].toString());
                } else {
                    m.addError(error[0].toString());
                }
            }
        }
    }



    private static String printMod(Class<? extends Modifier> c) {
        String name = c.getName().toLowerCase();
        name = name.replaceFirst("^.*\\.", "");
        name = name.replaceAll("^(mod|visibility)", "");
        name = name.replaceAll("impl$", "");
        return name;
    }

    private static String printMod(Modifier m) {
        if (m instanceof Annotation annotation) {
            return annotation.getAnnotationType();
        }
        return printMod(m.getClass());
    }

    private void checkConstructor(ConstructorDef d) {
        if (d.attrNearestClassOrModule() instanceof ModuleDef) {
            if (d.getParameters().size() > 0) {
                d.getParameters().addError("Module constructors must not have parameters.");
            }
        }
        FunctionCall thisCall = getFirstThisConstructorCall(d);
        StructureDef s = d.attrNearestStructureDef();
        if (s instanceof ClassDef c) {
            WurstTypeClass ct = c.attrTypC();
            WurstTypeClass extendedClass = ct.extendedClass();
            if (extendedClass != null) {
                if (thisCall != null) {
                    // Delegating constructors call another constructor which then handles super().
                    return;
                }
                // Use the *bound* super-constructor signature
                ConstructorDef sc = d.attrSuperConstructor();
                if (sc == null) {
                    d.addError("No super constructor found.");
                } else {
                    // Build expected param types in the subclass binding context
                    List<WurstType> expected = Lists.newArrayList();

                    // The binding that maps the superclass type params to the subclass type args
                    VariableBinding binding = extendedClass.getTypeArgBinding();

                    for (WParameter p : sc.getParameters()) {
                        WurstType t = p.attrTyp();
                        t = t.setTypeArgs(binding);

                        expected.add(t);
                    }

                    if (d.getSuperConstructorCall() instanceof NoSuperConstructorCall
                        && !expected.isEmpty()) {
                        c.addError("The extended class <" + extendedClass.getName() + "> does not expose a no-arg constructor. " +
                            "You must define a constructor that calls super(..) appropriately, in this class.");
                    } else {
                        checkParams(d, "Incorrect call to super constructor: ", superArgs(d), expected);
                    }
                }
            }
        } else {
            if (d.getSuperConstructorCall() instanceof SomeSuperConstructorCall) {
                d.addError("Module constructors cannot have super calls.");
            }
        }
    }



    private void checkArrayAccess(ExprVarArrayAccess ea) {
        checkNameRefDeprecated(ea, ea.tryGetNameDef());
        NameLink nameLink = ea.attrNameLink();
        if (nameLink != null && nameLink.getTyp() instanceof WurstTypeArray) {
            for (Expr index : ea.getIndexes()) {
                if (!(index.attrTyp().isSubtypeOf(WurstTypeInt.instance(), ea))) {
                    index.addError("Arrayindices have to be of type int");
                }
            }
        }
    }

    private void checkInterfaceDef(InterfaceDef i) {
        checkTypeName(i, i.getName());
        // TODO check if functions are refinements
    }

    private void checkNewObj(ExprNewObject e) {
        ConstructorDef constr = e.attrConstructorDef();
        if (constr != null) {
            calledFunctions.put(e.attrNearestScope(), constr);
            if (constr.attrNearestClassDef().attrIsAbstract()) {
                e.addError("Cannot create an instance of the abstract class " + constr.attrNearestClassDef().getName());
                return;
            }
            checkParams(e, "Wrong object creation: ", e.getArgs(), e.attrFunctionSignature());
        }

    }

    private void nameDefsMustNotBeNamedAfterJassNativeTypes(NameDef n) {
        PackageOrGlobal p = n.attrNearestPackage();
        if (p == null) {
            n.addError("Not in package or global: " + n.getName());
        }
    }

    /**
     * Rules for the null-safe access operator '?.':
     * the receiver must be of a type that can actually be null, and the
     * result may only be used as a value if its own type can represent the
     * null produced when the receiver is null.
     */
    private void checkNullSafeAccess(Expr e) {
        Expr left = ((HasReceiver) e).getLeft();
        WurstType receiverType = left.attrTyp();
        if (receiverType.isStaticRef()) {
            e.addError("The null-safe operator '?.' requires a dynamic receiver, "
                + "but found a static reference to " + receiverType + ".");
        } else if (!(receiverType instanceof WurstTypeUnknown) && !receiverType.canBeNull()) {
            e.addError("The null-safe operator '?.' cannot be used on an expression of type "
                + receiverType + ", because it can never be null.");
        }
        WurstType resultType = e.attrTyp();
        boolean usedAsValue = !(e.getParent() instanceof WStatements);
        if (usedAsValue
            && !(resultType instanceof WurstTypeVoid)
            && !(resultType instanceof WurstTypeUnknown)
            && !resultType.canBeNull()) {
            e.addError("The result of this null-safe access has type " + resultType
                + ", which cannot represent null. It can only be used as a statement that discards the result.");
        }
    }

    private void checkMemberVar(ExprMemberVar e) {
        if (e.getVarName().length() == 0) {
            e.addError("Incomplete member access.");
        }
        if (e.getParent() instanceof WStatements) {
            e.addError("Incomplete statement.");
        }
    }

    private void checkPackageName(CompilationUnit cu) {
        // Fast exits
        List<WPackage> pkgs = cu.getPackages();
        if (pkgs.size() != 1) return;

        String filePath = cu.getCuInfo().getFile();     // assume non-null
        // Ultra-cheap extension check
        boolean wurst = filePath.endsWith(".wurst");
        boolean jurst = !wurst && filePath.endsWith(".jurst");
        if (!wurst && !jurst) return;

        // Get bare file name without touching java.nio
        int slash = Math.max(filePath.lastIndexOf('/'), filePath.lastIndexOf('\\'));
        String fileName = (slash >= 0) ? filePath.substring(slash + 1) : filePath;

        // Strip extension once
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0) return; // no basename
        String base = fileName.substring(0, dot);

        String pkgName = pkgs.get(0).getName();
        if (!base.equals(pkgName)) {
            pkgs.get(0).addError("The file must have the same name as the package " + pkgName);
        }
    }

    private void checkForDuplicatePackages(WurstModel model) {
        model.attrPackages();
    }

    private void checkBannedFunctions(ExprFunctionCall e) {
        if (e.getFuncName().equals("TriggerRegisterVariableEvent")) {
            if (e.getArgs().size() > 1) {
                if (e.getArgs().get(1) instanceof ExprStringVal) {
                    ExprStringVal varName = (ExprStringVal) e.getArgs().get(1);
                    preserveVariableName(varName.getValS());
                    WLogger.info("keep: " + varName.getValS());
                    return;
                } else if (e.getArgs().get(1) instanceof ExprVarAccess) {
                    // Check if this is a two line hook... thanks Bribe
                    String wrapper = trveWrapperName(e);
                    if (wrapper != null) {
                        trveWrapperFuncs.add(wrapper);
                        WLogger.info("found wrapper: " + wrapper);
                        return;
                    }
                }
            } else {

                e.addError("Map contains TriggerRegisterVariableEvent with non-constant arguments. Can't be optimized.");
            }
        }

        if (e.getFuncName().equals("ExecuteFunc")) {
            // executeFunc can only use constant string arguments
            if (e.getArgs().size() != 1) {
                e.addError("Wrong number of args");
                return;
            }
            if (e.getArgs().get(0) instanceof ExprStringVal) {
                ExprStringVal s = (ExprStringVal) e.getArgs().get(0);
                String exFunc = s.getValS();
                Collection<FuncLink> funcs = e.lookupFuncs(exFunc);
                if (funcs.isEmpty()) {
                    e.addError("Could not find function " + exFunc + ".");
                    return;
                }
                if (funcs.size() > 1) {
                    StringBuilder alternatives = new StringBuilder();
                    for (NameLink nameLink : funcs) {
                        alternatives.append("\n - ").append(Utils.printElementWithSource(Optional.of(nameLink.getDef())));
                    }
                    e.addError("Ambiguous function name: " + exFunc + ". Alternatives are: " + alternatives);
                    return;
                }
                FuncLink func = Utils.getFirst(funcs);
                if (func.getParameterTypes().size() != 0) {
                    e.addError("Function " + exFunc + " must not have any parameters.");
                }
            } else {
                e.addError("Wurst does only support ExecuteFunc with a single string as argument.");
            }
        }
    }

    public void prepareNamePreservation() {
        NamePreservation.clearSyntheticMarkers(prog);
        runtimeNameIndex = null;
        trveWrapperFuncs.clear();
        recomputeTrvePreservation();
    }

    private void recomputeTrvePreservation() {
        Element.DefaultVisitor directCalls = new Element.DefaultVisitor() {
            @Override
            public void visit(ExprFunctionCall call) {
                super.visit(call);
                if (call.getFuncName().equals("TriggerRegisterVariableEvent") && call.getArgs().size() > 1) {
                    if (call.getArgs().get(1) instanceof ExprStringVal varName) {
                        preserveVariableName(varName.getValS());
                    } else if (call.getArgs().get(1) instanceof ExprVarAccess) {
                        String wrapper = trveWrapperName(call);
                        if (wrapper != null) {
                            trveWrapperFuncs.add(wrapper);
                        }
                    }
                }
            }

        };
        compilationUnits.forEach(cu -> cu.accept(directCalls));
        if (trveWrapperFuncs.isEmpty()) {
            return;
        }

        // Repeat the cheap call pass so calls which precede their wrapper declaration are covered.
        Element.DefaultVisitor wrapperCalls = new Element.DefaultVisitor() {
            @Override
            public void visit(ExprFunctionCall call) {
                super.visit(call);
                if (trveWrapperFuncs.contains(call.getFuncName())
                    && call.getArgs().size() > 1
                    && call.getArgs().get(1) instanceof ExprStringVal varName) {
                    preserveVariableName(varName.getValS());
                }
            }
        };
        compilationUnits.forEach(cu -> cu.accept(wrapperCalls));
    }

    private @Nullable String trveWrapperName(ExprFunctionCall e) {
        @Nullable FunctionImplementation nearestFunc = e.attrNearestFuncDef();
        if (nearestFunc == null) {
            return null;
        }
        WStatements fbody = nearestFunc.getBody();
        if (!(e.getParent() instanceof StmtReturn)
            || fbody.size() < 2
            || fbody.size() > 4
            || !fbody.get(fbody.size() - 2).structuralEquals(e.getParent())) {
            return null;
        }
        WParameters params = nearestFunc.getParameters();
        if (params.size() != 4
            || !(params.get(0).getTyp() instanceof TypeExprSimple triggerType)
            || !(params.get(1).getTyp() instanceof TypeExprSimple stringType)
            || !(params.get(2).getTyp() instanceof TypeExprSimple limitopType)
            || !(params.get(3).getTyp() instanceof TypeExprSimple realType)
            || !triggerType.getTypeName().equals("trigger")
            || !stringType.getTypeName().equals("string")
            || !limitopType.getTypeName().equals("limitop")
            || !realType.getTypeName().equals("real")) {
            return null;
        }
        return nearestFunc.getName();
    }

    private void preserveVariableName(String variableName) {
        // Indexing also resolves every global's type to include lowered tuple components.
        // Only a concrete variable event name needs this work.
        if (runtimeNameIndex == null) {
            runtimeNameIndex = NamePreservation.indexGlobals(compilationUnits);
        }
        runtimeNameIndex.preserve(variableName);
    }

    private boolean isViableSwitchtype(Expr expr) {
        WurstType typ = expr.attrTyp();
        if (typ.equalsType(WurstTypeInt.instance(), null) || typ.equalsType(WurstTypeString.instance(), null)) {
            return true;
        } else if (typ instanceof WurstTypeEnum wte) {
            return !wte.isStaticRef();
        } else {
            return false;
        }
    }

    private void checkSwitch(SwitchStmt s) {
        if (!isViableSwitchtype(s.getExpr())) {
            s.addError("The type " + s.getExpr().attrTyp()
                    + " is not viable as switchtype.\nViable switchtypes: int, string, enum");
        } else {
            List<Expr> switchExprs = new ArrayList<>();
            for (SwitchCase e : s.getCases()) {
                switchExprs.addAll(e.getExpressions());
            }
            for (Expr cExpr : switchExprs) {
                if (!cExpr.attrTyp().isSubtypeOf(s.getExpr().attrTyp(), cExpr)) {
                    cExpr.addError("The type " + cExpr.attrTyp() + " does not match the switchtype "
                            + s.getExpr().attrTyp() + ".");
                }
            }
            for (int i = 0; i < switchExprs.size(); i++) {
                Expr ei = switchExprs.get(i);
                for (int j = 0; j < i; j++) {
                    Expr ej = switchExprs.get(j);
                    if (ei.structuralEquals(ej)) {
                        ei.addError("The case " + Utils.prettyPrint(ei) + " is already handled in line " + ej.attrSource().getLine());
                        return;
                    }
                }
            }
        }
        for (String unhandledCase : s.calculateUnhandledCases()) {
            s.addError(unhandledCase + " not covered in switchstatement and no default found.");
        }
        if (s.getCases().isEmpty()) {
            s.addError("Switch statement without any cases.");
        }
    }

    public static void computeFlowAttributes(Element node) {
        if (node instanceof WStatement s) {
            s.attrNextStatements();
        }

        // traverse childs
        for (int i = 0; i < node.size(); i++) {
            computeFlowAttributes(node.get(i));
        }
    }

    private void checkCodeArrays(TypeExprArray e) {
        if (e.getBase() instanceof TypeExprSimple) {
            TypeExprSimple base = (TypeExprSimple) e.getBase();
            if (base.getTypeName().equals("code")) {
                e.addError("Code arrays are not supported. Try using an array of triggers or conditionfuncs.");
            }

        }
    }


    /**
     * checks if func1 can override func2
     */
    public static boolean canOverride(FuncLink func1, FuncLink func2, boolean allowStaticOverride) {
        return overrideError(func1, func2, allowStaticOverride, false) == null;
    }

    /**
     * checks if func1 can override func2
     * <p>
     * Returns null if yes and an error message if not.
     */
    public static @Nullable String checkOverride(FuncLink func1, FuncLink func2, boolean allowStaticOverride) {
        return overrideError(func1, func2, allowStaticOverride, true);
    }

    /** What {@link #overrideError} returns in place of a message which nobody reads. */
    private static final String CANNOT_OVERRIDE = "cannot override";

    /**
     * Null if func1 can override func2, else why not; with {@code explain} false only {@link #CANNOT_OVERRIDE}.
     * Most pairs a lookup compares are overloads which cannot override each other, and the message names the
     * overridden function with its position, so a check which only needs the answer does not build it.
     */
    private static @Nullable String overrideError(FuncLink func1, FuncLink func2, boolean allowStaticOverride,
                                                  boolean explain) {
        if (!allowStaticOverride) {
            if (func1.isStatic()) {
                return explain
                    ? "Static method " + func1.getName() + " cannot override other methods."
                    : CANNOT_OVERRIDE;
            }
            if (func2.isStatic()) {
                return explain
                    ? "Static " + Utils.printElementWithSource(Optional.of(func2.getDef())) + " cannot be overridden."
                    : CANNOT_OVERRIDE;
            }
        } else {
            if (func1.isStatic() && !func2.isStatic()) {
                return explain ? "Static method "
                    + func1.getName()
                    + " cannot override dynamic "
                    + Utils.printElementWithSource(Optional.of(func2.getDef()))
                    + "." : CANNOT_OVERRIDE;
            } else if (!func1.isStatic() && func2.isStatic()) {
                return explain ? "Method "
                    + func1.getName()
                    + " cannot override static "
                    + Utils.printElementWithSource(Optional.of(func2.getDef()))
                    + "." : CANNOT_OVERRIDE;
            }
        }
        if (func1.isVarargMethod() && !func2.isVarargMethod()) {
            return explain ? "Vararg method "
                + func1.getName()
                + " cannot override non-vararg method "
                + Utils.printElementWithSource(Optional.of(func2.getDef()))
                + "." : CANNOT_OVERRIDE;
        }
        if (!func1.isVarargMethod() && func2.isVarargMethod()) {
            return explain ? "Non-vararg method "
                + func1.getName()
                + " cannot override vararg method "
                + Utils.printElementWithSource(Optional.of(func2.getDef()))
                + "." : CANNOT_OVERRIDE;
        }
        int paramCount2 = func2.getParameterTypes().size();
        int paramCount1 = func1.getParameterTypes().size();
        if (paramCount1 != paramCount2) {
            return explain ? Utils.printElement(func2.getDef()) + " takes " + paramCount2
                    + " parameters, but there are only " + paramCount1 + " parameters here." : CANNOT_OVERRIDE;
        }

        // the functions' own type parameters are equal up to renaming
        String typeParameterError = checkOwnTypeParameters(func1.getDef(), func2.getDef(), explain);
        if (typeParameterError != null) {
            return typeParameterError;
        }
        VariableBinding renaming = ownTypeParameterRenaming(func1.getDef(), func2.getDef());

        // contravariant parametertypes
        for (int i = 0; i < paramCount1; i++) {
            WurstType type1 = func1.getParameterType(i);
            WurstType type2 = renaming.isEmpty() ? func2.getParameterType(i) : func2.getParameterType(i).setTypeArgs(renaming);
            if (!type1.isSupertypeOf(type2, func1.getDef())) {
                return explain ? "Parameter " + type1 + " " + func1.getParameterName(i) + " should have type " + type2
                        + " to override " + Utils.printElementWithSource(Optional.of(func2.getDef())) + "." : CANNOT_OVERRIDE;
            }
        }
        // covariant return types
        WurstType returnType2 = renaming.isEmpty() ? func2.getReturnType() : func2.getReturnType().setTypeArgs(renaming);
        if (!func1.getReturnType().isSubtypeOf(returnType2, func1.getDef())) {
            return explain ? "Return type should be "
                + func2.getReturnType()
                + " to override "
                + Utils.printElementWithSource(Optional.of(func2.getDef()))
                + "." : CANNOT_OVERRIDE;
        }
        // no error
        return null;
    }

    /**
     * Checks that the type parameters {@code overriding} declares itself are those {@code overridden} declares, up to
     * renaming: as many, each of the same kind of generic with the same bounds. Returns null if they are, and otherwise
     * the error which says why {@code overriding} cannot override {@code overridden} (with {@code explain} false only
     * {@link #CANNOT_OVERRIDE}).
     */
    private static @Nullable String checkOwnTypeParameters(FunctionDefinition overriding, FunctionDefinition overridden,
                                                           boolean explain) {
        List<TypeParamDef> ownTypeParams1 = ownTypeParameters(overriding);
        List<TypeParamDef> ownTypeParams2 = ownTypeParameters(overridden);
        if (ownTypeParams1.size() != ownTypeParams2.size()) {
            return explain ? Utils.printElement(overridden) + " takes " + ownTypeParams2.size()
                    + " type parameters, but there are " + ownTypeParams1.size() + " type parameters here."
                    : CANNOT_OVERRIDE;
        }
        VariableBinding renaming = ownTypeParameterRenaming(overriding, overridden);
        for (int i = 0; i < ownTypeParams1.size(); i++) {
            TypeParamDef tp1 = ownTypeParams1.get(i);
            TypeParamDef tp2 = ownTypeParams2.get(i);
            if (!sameTypeParamConstraints(tp1, tp2, renaming)) {
                return explain ? "Type parameter " + printTypeParam(tp1) + " should be " + printTypeParam(tp2)
                    + " to override " + Utils.printElementWithSource(Optional.of(overridden)) + "." : CANNOT_OVERRIDE;
            }
        }
        return null;
    }

    /**
     * Binds each type parameter {@code overridden} declares itself to the one in the same position of
     * {@code overriding}, so that types of {@code overridden} can be compared with those of {@code overriding}.
     * Positions beyond the shorter list stay unbound; {@link #checkOwnTypeParameters} rejects such a pair.
     */
    private static VariableBinding ownTypeParameterRenaming(FunctionDefinition overriding, FunctionDefinition overridden) {
        List<TypeParamDef> ownTypeParams1 = ownTypeParameters(overriding);
        List<TypeParamDef> ownTypeParams2 = ownTypeParameters(overridden);
        VariableBinding renaming = VariableBinding.emptyMapping();
        for (int i = 0; i < Math.min(ownTypeParams1.size(), ownTypeParams2.size()); i++) {
            renaming = renaming.set(ownTypeParams2.get(i),
                new WurstTypeBoundTypeParam(ownTypeParams2.get(i), ownTypeParams1.get(i).attrTyp(), overriding));
        }
        return renaming;
    }

    /** The type parameters a function declares itself, not those of the structure it is in. */
    private static List<TypeParamDef> ownTypeParameters(FunctionDefinition func) {
        if (func instanceof AstElementWithTypeParameters generic) {
            return generic.getTypeParameters();
        }
        return Collections.emptyList();
    }

    /**
     * Whether two type parameters are the same kind of generic (old {@code <T>} or new {@code <T:>}) with the same
     * bounds in the same order, once {@code renaming} has replaced the overridden function's type parameters by the
     * overriding one's. Bounds must match exactly: a call through the overridden function only guarantees its bounds,
     * and the overriding function is specialised with what that call provides.
     */
    private static boolean sameTypeParamConstraints(TypeParamDef tp1, TypeParamDef tp2, VariableBinding renaming) {
        if (isTypeParamNewGeneric(tp1) != isTypeParamNewGeneric(tp2)) {
            return false;
        }
        List<TypeExpr> bounds1 = TypeClassConstraints.boundExprs(tp1);
        List<TypeExpr> bounds2 = TypeClassConstraints.boundExprs(tp2);
        if (bounds1.size() != bounds2.size()) {
            return false;
        }
        for (int i = 0; i < bounds1.size(); i++) {
            if (!bounds1.get(i).attrTyp().equalsType(bounds2.get(i).attrTyp().setTypeArgs(renaming), tp1)) {
                return false;
            }
        }
        return true;
    }

    /** A type parameter as it is written: {@code T}, {@code T:} or {@code T: A and B}. */
    private static String printTypeParam(TypeParamDef tp) {
        if (!isTypeParamNewGeneric(tp)) {
            return tp.getName();
        }
        StringJoiner bounds = new StringJoiner(" and ", " ", "");
        bounds.setEmptyValue("");
        for (TypeExpr bound : TypeClassConstraints.boundExprs(tp)) {
            bounds.add(Utils.prettyPrint(bound));
        }
        return tp.getName() + ":" + bounds;
    }

    private void checkForDuplicateNames(WScope scope) {
        if (scope instanceof WPackage) {
            return;
        }
        ImmutableMultimap<String, DefLink> links = scope.attrNameLinks();
        for (String name : links.keySet()) {
            ImmutableCollection<DefLink> nameLinks = links.get(name);
            if (nameLinks.size() <= 1) {
                continue;
            }
            @Nullable List<FuncLink> funcs = null;
            @Nullable List<NameLink> other = null;
            for (NameLink nl : nameLinks) {
                if (nl.getDefinedIn() == scope) {
                    if (nl instanceof FuncLink funcLink) {
                        if (funcs == null) {
                            funcs = Lists.newArrayList();
                        }
                        for (FuncLink link : funcs) {
                            if (!distinctFunctions(funcLink, link)) {
                                funcLink.getDef().addError(
                                    "Function already defined : " + Utils.printElementWithSource(Optional.of(link.getDef())));
                                link.getDef().addError(
                                    "Function already defined : " + Utils.printElementWithSource(Optional.of(funcLink.getDef())));
                            }
                        }

                        funcs.add(funcLink);
                    } else {
                        if (other == null) {
                            other = Lists.newArrayList();
                        }
                        other.add(nl);
                    }
                }
            }
            if (other != null && other.size() > 1) {
                other.sort(Comparator.comparingInt(o -> o.getDef().attrSource().getLeftPos()));
                NameLink l1 = other.get(0);
                for (int j = 1; j < other.size(); j++) {
                    other.get(j).getDef().addError("An element with name " + name + " already exists: "
                        + Utils.printElementWithSource(Optional.of(l1.getDef())));
                }
            }
        }
    }

    private boolean distinctFunctions(FuncLink nl1, FuncLink nl2) {
        if (receiverTypesDifferent(nl1, nl2)) {
            return true;
        }
        FunctionDefinition f1 = nl1.getDef();
        FunctionDefinition f2 = nl2.getDef();
        WParameters ps1 = f1.getParameters();
        WParameters ps2 = f2.getParameters();
        if (ps1.size() != ps2.size()) {
            return true;
        }
        return parametersTypeDisjunct(ps1, ps2);
    }

    private boolean receiverTypesDifferent(FuncLink nl1, FuncLink nl2) {
        if (nl1.getReceiverType() == null) {
            return nl2.getReceiverType() != null;
        } else {
            return nl2.getReceiverType() == null || !nl1.getReceiverType().equalsType(nl2.getReceiverType(), nl1.getDef());
        }
    }

    private void checkForDuplicateImports(WPackage p) {
        Set<String> imports = Sets.newLinkedHashSet();
        for (WImport imp : p.getImports()) {
            if (!imports.add(imp.getPackagename())) {
                imp.addError("The package " + imp.getPackagename() + " is already imported.");
            }
        }
    }

    private void checkVarDef(VarDef v) {
        WurstType vtype = v.attrTyp();

        if (vtype instanceof WurstTypeCode && v.attrIsDynamicClassMember()) {
            v.addError("Code members not allowed as dynamic class members (variable " + v.getName() + ")\n"
                    + "Try using a trigger or conditionfunc instead.");
        }

        if (v instanceof GlobalOrLocalVarDef g) {
            if (g.attrIsConstant() && g.getInitialExpr() instanceof NoExpr && !g.attrIsDynamicClassMember()) {
                g.addError("Constant variable " + g.getName() + " needs an initial value.");
            }
        }

        if (vtype instanceof WurstTypeArray wta) {
            switch (wta.getDimensions()) {
                case 0:
                    v.addError("0-dimensional arrays are not allowed");
                    break;
                case 1:
                    if (v.attrIsDynamicClassMember() && wta.getSize(0) <= 0) {
                        v.addError("Array members require a fixed size greater 0.");
                    }
                    break;
                default:
                    v.addError("Multidimensional Arrays are not yet supported.");
                    break;
            }
        }

        if (vtype instanceof WurstTypeNull) {
            v.addError("Initial value of variable " + v.getName() + " is 'null'. Specify a concrete type.");
        }

        if (v instanceof GlobalVarDef field) {
            checkClassMemberInitializerOrder(field);
            checkClassFieldInitializerReads(field);
        }

    }

    private void checkClassMemberInitializerOrder(GlobalVarDef v) {
        if (!v.attrIsDynamicClassMember()) {
            return;
        }
        if (!(v.getInitialExpr() instanceof Expr)) {
            return;
        }
        ClassDef owner = v.attrNearestClassDef();
        if (owner == null) {
            return;
        }
        Map<GlobalVarDef, Integer> order = classVarInitOrder(owner);
        Integer currentPos = order.get(v);
        if (currentPos == null) {
            return;
        }
        Expr initExpr = (Expr) v.getInitialExpr();
        for (NameDef used : initExpr.attrReadVariables()) {
            if (!(used instanceof GlobalVarDef usedVar)) {
                continue;
            }
            if (usedVar == v || !usedVar.attrIsDynamicClassMember()) {
                continue;
            }
            if (usedVar.attrNearestClassDef() != owner) {
                continue;
            }
            Integer usedPos = order.get(usedVar);
            if (usedPos != null && usedPos > currentPos) {
                v.addError("Class variable <" + usedVar.getName() + "> is used before it is initialized.");
                return;
            }
        }
    }

    private Map<GlobalVarDef, Integer> classVarInitOrder(ClassDef classDef) {
        return classVarInitOrderCache.computeIfAbsent(classDef, cd -> {
            Map<GlobalVarDef, Integer> order = new IdentityHashMap<>();
            int index = 0;
            for (GlobalVarDef var : cd.getVars()) {
                if (var.attrIsDynamicClassMember()) {
                    order.put(var, index++);
                }
            }
            return order;
        });
    }

    private void checkLocalShadowing(LocalVarDef v) {
        NameLink shadowed = v.getParent().getParent().lookupVar(v.getName(), false);
        if (shadowed != null) {
            if (shadowed.getDef() instanceof LocalVarDef) {
                v.addError("Variable " + v.getName() + " hides another local variable with the same name.");
            } else if (shadowed.getDef() instanceof WParameter) {
                v.addError("Variable " + v.getName() + " hides a parameter with the same name.");
            }
        }
    }

    private void checkConstructorSuperCall(ConstructorDef c) {
        if (c.getSuperConstructorCall() instanceof SomeSuperConstructorCall) {
            if (c.attrNearestClassDef() != null) {
                ClassDef classDef = c.attrNearestClassDef();
                if (classDef.getExtendedClass() instanceof NoTypeExpr) {
                    c.addError("Super call in a class which extends nothing.");
                }
            }
        }
    }

    private void checkThisConstructorCall(ConstructorDef c) {
        FunctionCall firstThisCall = getFirstThisConstructorCall(c);
        int firstRelevantIndex = firstRelevantStatementIndex(c);
        for (int i = 0; i < c.getBody().size(); i++) {
            WStatement s = c.getBody().get(i);
            if (s instanceof FunctionCall call) {
                if (isConstructorThisCall(call) && i != firstRelevantIndex) {
                    call.addError("Constructor call this(...) must be the first statement.");
                }
            }
        }
        if (firstThisCall == null) {
            return;
        }
        if (c.getSuperConstructorCall() instanceof SomeSuperConstructorCall) {
            c.addError("Cannot call super(...) and this(...) in the same constructor.");
            return;
        }
        ClassOrModule owner = c.attrNearestClassOrModule();
        if (owner == null) {
            return;
        }
        ConstructorDef target = OverloadingResolver.resolveThisCall(owner.getConstructors(), firstThisCall);
        if (target == c) {
            firstThisCall.addError("Constructor cannot call itself using this(...).");
        }
    }

    private @Nullable FunctionCall getFirstThisConstructorCall(ConstructorDef c) {
        int i = firstRelevantStatementIndex(c);
        if (i >= 0 && c.getBody().get(i) instanceof FunctionCall) {
            FunctionCall call = (FunctionCall) c.getBody().get(i);
            if (isConstructorThisCall(call)) {
                return call;
            }
        }
        return null;
    }

    private int firstRelevantStatementIndex(ConstructorDef c) {
        for (int i = 0; i < c.getBody().size(); i++) {
            WStatement s = c.getBody().get(i);
            if (!(s instanceof StartFunctionStatement) && !(s instanceof EndFunctionStatement)) {
                return i;
            }
        }
        return -1;
    }

    private boolean isConstructorThisCall(FunctionCall call) {
        return call.getFuncName().equals("this") && nearestEnclosingConstructor(call) != null;
    }

    private boolean isConstructorThisCall(FuncRef ref) {
        if (ref instanceof FunctionCall functionCall) {
            return isConstructorThisCall(functionCall);
        }
        return false;
    }

    private @Nullable ConstructorDef nearestEnclosingConstructor(Element e) {
        Element current = e;
        while (current != null) {
            if (current instanceof ConstructorDef) {
                return (ConstructorDef) current;
            }
            current = current.getParent();
        }
        return null;
    }

    private void checkParameter(WParameter param) {
        if (param.attrTyp() instanceof WurstTypeArray) {
            param.addError("Cannot use arrays as parameters.");
        }
    }

    private static boolean isNewGenericTypeDef(@Nullable NameDef def) {
        if (!(def instanceof AstElementWithTypeParameters g)) {
            return false;
        }
        TypeParamDefs tps = g.getTypeParameters();
        if (tps == null || tps.size() == 0) {
            return false;
        }
        // Treat "any new TP" as new-generic. Mixed is already diagnosed elsewhere.
        for (TypeParamDef tp : tps) {
            if (isTypeParamNewGeneric(tp)) {
                return true;
            }
        }
        return false;
    }
}
