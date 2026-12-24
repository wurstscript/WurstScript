package tests.wurstscript.tests;

import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.translation.lua.translation.LuaHotReload;
import org.testng.annotations.Test;

import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

public class LuaMigrationTests extends WurstScriptTest {
    @Test
    public void partialByteIndicesUsedOnlyAtCompiletime() {
        test().withStdLib().testLua(true).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import TypeCasting",
                "let same = compiletime(stringToIndex(SubString(\"ä\", 0, 1)) == stringToIndex(SubString(\"ä\", 0, 1)))",
                "init",
                "    if same",
                "        testSuccess()");
    }

    @Test
    public void partialByteIndicesRoundTripWithoutCollidingWithText() {
        test().withStdLib().testLua(true).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import TypeCasting",
                "let left = compiletime(stringToIndex(SubString(\"ä\", 0, 1)))",
                "let right = compiletime(stringToIndex(SubString(\"ä\", 1, 2)))",
                "let whole = compiletime(stringToIndex(\"Ã\"))",
                "let mixed = compiletime(stringToIndex(SubString(\"ä\", 0, 1) + \"123\"))",
                "init",
                "    if left == right or left == whole or left == mixed",
                "        testFail(\"duplicate index\")",
                "    if stringToIndex(SubString(\"ä\", 0, 1)) != left or stringToIndex(SubString(\"ä\", 1, 2)) != right",
                "        testFail(\"missing byte key\")",
                "    if stringFromIndex(whole) != \"Ã\" or stringFromIndex(mixed) != SubString(\"ä\", 0, 1) + \"123\"",
                "        testFail(\"text or mixed bytes changed\")",
                "    if stringFromIndex(left) + stringFromIndex(right) == \"ä\"",
                "        testSuccess()");
    }

    @Test
    public void hotReloadCannotReassignLiveStringIndices() {
        RunArgs args = new RunArgs().with("-lua", "-luaHotReload", "-lib", StdLib.getLib(), "-runcompiletimefunctions");
        String program = """
            package Test
            import TypeCasting
            let a = compiletime(stringToIndex(SubString("%s", 1, 2)))
            let b = compiletime(stringToIndex(SubString("%s", 1, 2)))
            init
                if a != b
                    testSuccess()
            """;
        var before = compileLuaHotReloadManifest(true, args, new CU("Test", program.formatted("ä", "ö")));
        var after = compileLuaHotReloadManifest(true, args, new CU("Test", program.formatted("ö", "ä")));
        var rejected = expectThrows(LuaHotReload.Rejected.class,
            () -> LuaHotReload.payload(before, after, LuaHotReload.History.NONE, 1));
        assertTrue(rejected.getMessage().contains("__wurst_string_index_map"), rejected.getMessage());
    }

    @Test
    public void laterCompiletimeReadOfStringIndex() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "function index<T>(T key) returns int",
                "    return key castTo int",
                "let key = compiletime(index(\"hero\"))",
                "let copy = compiletime(key)",
                "let table = compiletime(new HashMap<int,int>())",
                "@compiletime function seed()",
                "    table.put(key,42)",
                "init",
                "    if copy == key and table.get(copy) == 42",
                "        testSuccess()");
    }

    @Test
    public void derivedStringIndexSurvivesMigration() {
        test().withStdLib().testLua(true).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "let early = stringToIndex(\"early\")",
                "let base = compiletime(stringToIndex(\"hero\"))",
                "let other = compiletime(stringToIndex(\"Hero\"))",
                "let empty = compiletime(stringToIndex(\"\"))",
                "let text = compiletime(stringFromIndex(other))",
                "let table = compiletime(new HashMap<int,int>())",
                "@compiletime function seed()",
                "    table.put(stringToIndex(\"hero\")+1, 42)",
                "    table.put(99, 17)",
                "init",
                "    let fresh = stringToIndex(\"fresh\")",
                "    if stringFromIndex(early) != \"early\" or stringFromIndex(fresh) != \"fresh\"",
                "        testFail(\"runtime index\")",
                "    if text != \"Hero\" or empty == 0 or empty != stringToIndex(\"\")",
                "        testFail(\"compile-time round trip\")",
                "    if fresh == other or fresh == base or other == base",
                "        testFail(\"index collision\")",
                "    if stringFromIndex(other) != \"Hero\" or stringToIndex(\"hero\") != base",
                "        testFail(\"missing index\")",
                "    if table.get(base+1) == 42 and table.get(99) == 17",
                "        testSuccess()");
    }

    @Test
    public void erasedListFieldPreservesZero() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import LinkedList",
                "let list = compiletime(new LinkedList<int>())",
                "@compiletime function seed()",
                "    list.add(1,0,2)",
                "init",
                "    if list.remove(0) and list.size() == 2",
                "        testSuccess()");
    }

    @Test
    public void erasedArrayFieldPreservesZeroAndNull() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "class C",
                "class Box<T>",
                "    T array[3] vals",
                "    function put(T v)",
                "        vals[0] = v",
                "    function store(HashMap<T,int> out)",
                "        out.put(vals[0],42)",
                "let a = compiletime(new Box<int>())",
                "let b = compiletime(new Box<C>())",
                "@compiletime function seed()",
                "    a.put(0)",
                "    let id = 0",
                "    b.put(id castTo C)",
                "init",
                "    let ints = new HashMap<int,int>()",
                "    let refs = new HashMap<C,int>()",
                "    a.store(ints)",
                "    b.store(refs)",
                "    if ints.get(0) == 42 and refs.get(null) == 42",
                "        testSuccess()");
    }

    @Test
    public void nullClassCastToIntIsAZeroKey() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                "import HashMap",
                "class Example",
                "let ints = compiletime(new HashMap<int,int>())",
                "let refs = compiletime(new HashMap<Example,int>())",
                "@compiletime function seed()",
                "    Example n = null",
                "    ints.put(n castTo int,42)",
                "    refs.put(n,43)",
                "    let id = 0",
                "    refs.put(id castTo Example,44)",
                "init",
                "    if ints.get(0) == 42 and refs.size() == 1 and refs.get(null) == 44",
                "        testSuccess()");
    }
}
