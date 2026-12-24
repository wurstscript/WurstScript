package tests.wurstscript.tests;

import de.peeeq.wurstio.CompilationProcess;
import de.peeeq.wurstio.WurstCompilerJassImpl;
import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.gui.WurstGuiCliImpl;
import org.testng.annotations.Test;
import org.wurstscript.projectconfig.WurstProjectConfigData;

import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class LegacyMigrationTests extends WurstScriptTest {
    @Test
    public void migratedStringKeysAndValues() throws Exception {
        // The pinned stdlib predates Jass string table migration. Lua uses its own string indices.
        test().withStdLib().testLua(true).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "class Example",
                "    let inner = new IterableMap<string,string>()",
                "let outer = compiletime(new IterableMap<string,Example>())",
                "let plain = compiletime(InitHashtable())",
                "@compiletime function seed()",
                "    let e = new Example()",
                "    e.inner.put(\"Hello\", \"old\")",
                "    e.inner.put(\"hello\", \"second\")",
                "    e.inner.put(\"Hello\", \"first\")",
                "    e.inner.put(\"\", \"empty\")",
                "    outer.put(\"test\", e)",
                "    SaveInteger(plain, 1, StringHash(\"test\"), 17)",
                "init",
                "    let e = outer.get(\"test\")",
                "    if e == null",
                "        testFail(\"missing example\")",
                "    if e.inner.get(\"Hello\") != \"first\" or e.inner.get(\"hello\") != \"second\"",
                "        testFail(\"inner strings\")",
                "    if e.inner.get(\"\") != \"empty\"",
                "        testFail(\"empty string\")",
                "    if LoadInteger(plain, 1, StringHash(\"test\")) != 17",
                "        testFail(\"ordinary hash\")",
                "    testSuccess()");
        assertTrue(compiledLua("migratedStringKeysAndValues").contains("__wurst_stringToIndex(\"first\")"));
    }

    @Test
    public void migratedZeroIsDistinctFromAnOrdinaryTableIndex() throws Exception {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "import HashSet",
                "let values = compiletime(new HashMap<int,int>())",
                "let set = compiletime(new HashSet<int>())",
                "let plain = compiletime(InitHashtable())",
                "@compiletime function seed()",
                "    values.put(0,77)",
                "    values.put(3,0)",
                "    set.add(11,0,22)",
                "    SaveInteger(plain,0,0,42)",
                "init",
                "    if set.count(0) != 1",
                "        testFail(\"missing zero\")",
                "    if values.get(0) != 77",
                "        testFail(\"zero key\")",
                "    if not values.has(3) or values.get(3) != 0",
                "        testFail(\"zero value\")",
                "    if not set.remove(0) or set.size() != 2",
                "        testFail(\"zero removal\")",
                "    if LoadInteger(plain,0,0) != 42",
                "        testFail(\"ordinary zero\")",
                "    testSuccess()");
        String lua = compiledLua("migratedZeroIsDistinctFromAnOrdinaryTableIndex");
        assertTrue(lua.contains(", __wurst_oldGenericsZero, 77)") || lua.contains("[__wurst_oldGenericsZero] = 77"));
    }

    @Test
    public void migratedGenericZeroAndNullRemainDistinct() {
        test().withStdLib().testLua(true).inline().localOptimizations().executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "class Box<T>",
                "    int slot",
                "    function put(T value)",
                "        slot = value castTo int",
                "    function isNull() returns bool",
                "        return (slot castTo T) == null",
                "class Example",
                "let number = compiletime(new Box<int>())",
                "let absent = compiletime(new Box<Example>())",
                "@compiletime function seed()",
                "    number.put(0)",
                "    absent.put(null)",
                "init",
                "    if not number.isNull() and absent.isNull()",
                "        testSuccess()");
    }

    @Test
    public void testsCannotConsumeTheFollowingBuildsCompiletimeExpressions() {
        RunArgs args = new RunArgs().with("-runcompiletimefunctions");
        WurstGuiCliImpl gui = new WurstGuiCliImpl();
        WurstCompilerJassImpl compiler = new WurstCompilerJassImpl(null, gui, null, args);
        var model = parseFiles(null, List.of(new CU("test", """
            package Test
            class Box
                int value = 42
            function compiletime(Box b) returns Box
                return b
            let box = compiletime(new Box())
            @compiletime function seed()
                box.value++
            @test function check()
                box.value++
            init
                box.value++
            """)), false, compiler);
        compiler.checkProg(model);
        compiler.translateProgToIm(model);
        int originalGlobals = compiler.getImProg().getGlobals().size();
        CompilationProcess.runTests(gui, compiler, args);
        assertEquals(compiler.getImProg().getGlobals().size(), originalGlobals, "the test run mutated the build input");
        compiler.runCompiletime(WurstProjectConfigData.empty(), false, false);
        assertEquals(gui.getErrorCount(), 0, gui.getErrorList().toString());
    }

    @Test
    public void gameCacheKeysKeepDirectObjectIds() {
        test().withStdLib().executeProg().runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .luaExempt(LuaExemption.MISSING_TEST_NATIVE, "InitGameCache")
            .lines("package Test",
                "class Key",
                "let h = compiletime(InitGameCache(\"migration.w3v\"))",
                "@compiletime function seed()",
                "    let x = new Key()",
                "    StoreInteger(h, \"map\", I2S(x castTo int), 35)",
                "init",
                "    let fresh = new Key()",
                "    if GetStoredInteger(h, \"map\", I2S(fresh castTo int)) == 0",
                "        testSuccess()");
    }

    @Test
    public void timerInAPersistentObjectIsDiagnosed() {
        test().withStdLib().runCompiletimeFunctions(true).expectError("Cannot persist a timer")
            .lines("package Test",
                "import HashMap",
                "class Item",
                "    timer t = CreateTimer()",
                "let m = compiletime(new HashMap<int,Item>())",
                "@compiletime function seed()",
                "    m.put(1,new Item())",
                "init",
                "    DestroyTimer(m.get(1).t)");
    }

    @Test
    public void removedValuesAreNotMaterialized() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "class Item",
                "    timer t = CreateTimer()",
                "let m = compiletime(new HashMap<int,Item>())",
                "@compiletime function seed()",
                "    m.put(1,new Item())",
                "    m.remove(1)",
                "init",
                "    if m.size() == 0",
                "        testSuccess()");
    }

    @Test
    public void rejectMigratedObjectBeyondThePatchArray() {
        test().runCompiletimeFunctions(true).expectError("JASS_MAX_ARRAY_SIZE")
            .lines("globals",
                "constant integer JASS_MAX_ARRAY_SIZE = 3",
                "endglobals",
                "package Test",
                "class C",
                "    int field",
                "@compiletime C last = null",
                "@compiletime function seed()",
                "    for i = 1 to 3",
                "        last = new C()",
                "        last.field = i",
                "init",
                "    last.field++");
    }

    @Test
    public void explicitStoredObjectIdsKeepTheirObject() {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms()
            .lines("package Test",
                "native testSuccess()",
                "class C",
                "    int field = 11",
                "@compiletime int id = 0",
                "@compiletime int array ids",
                "@compiletime function seed()",
                "    id = new C() castTo int",
                "    ids[3] = new C() castTo int",
                "init",
                "    if (id castTo C).field == 11 and (ids[3] castTo C).field == 11",
                "        testSuccess()");
    }

    @Test
    public void mapKeyIsTheOnlyReferenceToItsObject() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "class Key",
                "let m = compiletime(new HashMap<Key,int>())",
                "@compiletime function seed()",
                "    m.put(new Key(), 35)",
                "init",
                "    let fresh = new Key()",
                "    if m.has(fresh)",
                "        testFail(\"new key already present\")",
                "    m.put(fresh, 42)",
                "    if m.size() == 2",
                "        testSuccess()");
    }

    @Test
    public void scratchCollectionsDoNotSeedNewRuntimeCollections() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "import HashSet",
                "@compiletime function seed()",
                "    let tmp = new HashSet<int>()",
                "    tmp.add(77)",
                "    let m = new IterableMap<int,int>()",
                "    m.put(77, 42)",
                "init",
                "    let fresh = new HashSet<int>()",
                "    fresh.add(77)",
                "    let other = new IterableMap<int,int>()",
                "    other.put(77, 33)",
                "    if fresh.size() == 1 and other.size() == 1 and other.get(77) == 33",
                "        testSuccess()");
    }

    @Test
    public void onlyRemainingTypedKeysHoldObjects() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "class Parent",
                "class Child",
                "let h = compiletime(InitHashtable())",
                "@compiletime function seed()",
                "    let p = new Parent()",
                "    let c = new Child()",
                "    SaveInteger(h, p castTo int, 8, 42)",
                "    SaveBoolean(h, p castTo int, 8, true)",
                "    RemoveSavedInteger(h, p castTo int, 8)",
                "    SaveStr(h, 9, c castTo int, \"saved\")",
                "init",
                "    let p = new Parent()",
                "    let c = new Child()",
                "    if not LoadBoolean(h,p castTo int,8) and not HaveSavedString(h,9,c castTo int)",
                "        testSuccess()");
    }

    @Test
    public void gameCacheRestoresFinalTypedEntries() {
        test().withStdLib().executeProg().runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .luaExempt(LuaExemption.MISSING_TEST_NATIVE, "InitGameCache")
            .lines("package Test",
                "let h = compiletime(InitGameCache(\"migration.w3v\"))",
                "@compiletime function seed()",
                "    StoreInteger(h, \"map\", \"50\", 17)",
                "    StoreInteger(h, \"map\", \"50\", 2500)",
                "    StoreString(h, \"map\", \"key\", \"archer\")",
                "    StoreBoolean(h, \"map\", \"flag\", true)",
                "    StoreReal(h, \"tmp\", \"gone\", 2.)",
                "    FlushStoredMission(h, \"tmp\")",
                "init",
                "    if GetStoredInteger(h,\"map\",\"50\") == 2500 and HaveStoredString(h,\"map\",\"key\") and GetStoredString(h,\"map\",\"key\") == \"archer\" and GetStoredBoolean(h,\"map\",\"flag\") and not HaveStoredReal(h,\"tmp\",\"gone\")",
                "        testSuccess()");
    }
}
