package tests.wurstscript.tests;

import org.testng.annotations.Test;

public class NativeStorageMigrationTests extends WurstScriptTest {
    @Test
    public void savedNullStringHasItsOwnSlot() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "let h = compiletime(InitHashtable())",
                "@compiletime function seed()",
                "    SaveStr(h,1,1,\"old\")",
                "    SaveStr(h,1,1,null)",
                "    SaveInteger(h,1,1,18)",
                "init",
                "    if not HaveSavedString(h,1,1) or LoadStr(h,1,1) != null or LoadInteger(h,1,1) != 18",
                "        testFail(\"missing string slot\")",
                "    RemoveSavedString(h,1,1)",
                "    if not HaveSavedString(h,1,1) and LoadInteger(h,1,1) == 18",
                "        testSuccess()");
    }

    @Test
    public void saveStringReturnsSuccess() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "let h = compiletime(InitHashtable())",
                "@compiletime function seed()",
                "    if SaveStr(h,1,1,null)",
                "        SaveInteger(h,1,1,42)",
                "init",
                "    if SaveStr(h,1,2,\"ok\") and LoadInteger(h,1,1) == 42",
                "        testSuccess()");
    }

    @Test
    public void cacheNullOverwriteAndTypedDeletion() {
        test().withStdLib().executeProg().runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .luaExempt(LuaExemption.MISSING_TEST_NATIVE, "InitGameCache")
            .lines("package Test",
                "let g = compiletime(InitGameCache(\"migration.w3v\"))",
                "@compiletime function seed()",
                "    StoreString(g,\"m\",\"key\",null)",
                "    StoreString(g,\"m\",\"key\",\"ok\")",
                "    StoreString(g,\"m\",\"other\",\"old\")",
                "    StoreString(g,\"m\",\"other\",null)",
                "    StoreString(g,\"m\",\"tmp\",null)",
                "    StoreInteger(g,\"m\",\"tmp\",7)",
                "    FlushStoredString(g,\"m\",\"tmp\")",
                "    StoreUnit(g,\"m\",\"unit\",null)",
                "    FlushStoredUnit(g,\"m\",\"unit\")",
                "init",
                "    if GetStoredString(g,\"m\",\"key\") != \"ok\" or HaveStoredString(g,\"m\",\"tmp\") or GetStoredInteger(g,\"m\",\"tmp\") != 7",
                "        testFail(\"wrong cache slot\")",
                "    if HaveStoredString(g,\"m\",\"other\") and GetStoredString(g,\"m\",\"other\") == null and not HaveStoredUnit(g,\"m\",\"unit\")",
                "        testSuccess()");
    }

    @Test
    public void cacheNativeResultsAndCase() {
        test().withStdLib().executeProg().runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .luaExempt(LuaExemption.MISSING_TEST_NATIVE, "InitGameCache")
            .lines("package Test",
                "let g = compiletime(InitGameCache(\"migration.w3v\"))",
                "@compiletime function seed()",
                "    if StoreString(g,\"m\",\"key\",null) and not StoreUnit(g,\"m\",\"unit\",null)",
                "        SyncStoredString(g,\"m\",\"key\")",
                "        StoreInteger(g,\"m\",\"key\",7)",
                "init",
                "    if GetStoredString(g,\"m\",\"absent\") != null",
                "        testFail(\"missing string\")",
                "    if GetStoredInteger(g,\"M\",\"KEY\") != 7 or not HaveStoredString(g,\"M\",\"KEY\")",
                "        testFail(\"case mismatch\")",
                "    FlushStoredMission(g,\"M\")",
                "    if not HaveStoredInteger(g,\"m\",\"key\") and not HaveStoredString(g,\"m\",\"key\")",
                "        testSuccess()");
    }

    @Test
    public void storingUnitReportsFalseButPreservesTheUnitSlot() {
        test().withStdLib().executeProg().luaExempt(LuaExemption.MISSING_TEST_NATIVE, "InitGameCache")
            .lines("package Test",
                "init",
                "    let g = InitGameCache(\"units.w3v\")",
                "    let u = CreateUnit(Player(0),'hfoo',0.,0.,0.)",
                "    if StoreUnit(g,\"a\",\"b\",u) or StoreUnit(g,\"a\",\"b\",null)",
                "        testFail(\"unexpected success\")",
                "    if HaveStoredUnit(g,\"a\",\"b\")",
                "        testSuccess()");
    }
}
