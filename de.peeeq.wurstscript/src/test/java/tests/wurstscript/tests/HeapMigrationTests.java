package tests.wurstscript.tests;

import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.testng.Assert.assertEquals;

public class HeapMigrationTests extends WurstScriptTest {
    @Test
    public void destroyedExpressionDoesNotConsumeReplacementId() throws IOException {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "native testSuccess()",
                "function compiletime<T:>(T t) returns T",
                "    return t",
                "class Item",
                "    int field",
                "let old = compiletime(new Item())",
                "@compiletime int array values",
                "@compiletime int key = 0",
                "@compiletime function seed()",
                "    destroy old",
                "    let replacement = new Item()",
                "    replacement.field = 22",
                "    key = replacement castTo int",
                "    values[key] = 77",
                "init",
                "    let found = key castTo Item",
                "    if values[key] == 77 and found.field == 22",
                "        testSuccess()");
        String name = "destroyedExpressionDoesNotConsumeReplacementId";
        String jass = Files.readString(Path.of(TEST_OUTPUT_PATH, "HeapMigrationTests_" + name + "_no_opts.j"));
        assertEquals(Pattern.compile("alloc_Item\\d*\\(\\)").matcher(jass).results().count(), 1L, jass);
        String lua = compiledLua(name);
        assertEquals(Pattern.compile("= Item_create\\d*\\(\\)").matcher(lua).results().count(), 1L, lua);
    }

    @Test
    public void replacementInAnotherClassDoesNotInheritDeadFields() {
        test().testLua(true).luaOnly(false).inline().localOptimizations().executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms().lines("package Test",
                "native testSuccess()",
                "function compiletime<T:>(T t) returns T",
                "    return t",
                "class Item",
                "    int field",
                "class Other extends Item",
                "let old = compiletime(new Item())",
                "@compiletime Item keep = null",
                "@compiletime int previous = 0",
                "@compiletime function seed()",
                "    previous = old castTo int",
                "    old.field = 66",
                "    destroy old",
                "    keep = new Other()",
                "init",
                "    if keep castTo int == previous and keep instanceof Other and keep.field == 0",
                "        testSuccess()");
    }

    @Test
    public void destroyedRootKeepsFieldStorageForAliases() throws IOException {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "native testSuccess()",
                "function compiletime<T:>(T t) returns T",
                "    return t",
                "class Item",
                "    int field",
                "let old = compiletime(new Item())",
                "@compiletime Item alias = null",
                "@compiletime function seed()",
                "    alias = old",
                "    old.field = 66",
                "    destroy old",
                "init",
                "    if old.field == 66 and alias.field == 66",
                "        testSuccess()");
        String name = "destroyedRootKeepsFieldStorageForAliases";
        String jass = Files.readString(Path.of(TEST_OUTPUT_PATH, "HeapMigrationTests_" + name + "_no_opts.j"));
        assertEquals(Pattern.compile("alloc_Item\\d*\\(\\)").matcher(jass).results().count(), 0L, jass);
        String lua = compiledLua(name);
        assertEquals(Pattern.compile("= Item_create\\d*\\(\\)").matcher(lua).results().count(), 0L, lua);
    }

    @Test
    public void destroyedRootKeepsArrayFieldStorage() {
        test().testLua(true).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "native testSuccess()",
                "function compiletime<T:>(T t) returns T",
                "    return t",
                "class Item<T:>",
                "    T field",
                "    string text",
                "    int array[2] values",
                "let old = compiletime(new Item<int>())",
                "@compiletime function seed()",
                "    old.values[1] = 66",
                "    destroy old",
                "init",
                "    if old.values[1] == 66 and old.field == 0 and old.text == \"\"",
                "        testSuccess()");
    }

    @Test
    public void arrayBoundsErrorRemainsReachableWithoutAnAllocator() {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "native testSuccess()",
                "function compiletime<T:>(T t) returns T",
                "    return t",
                "class Item",
                "    int array[2] values",
                "let old = compiletime(new Item())",
                "@compiletime function seed()",
                "    old.values[1] = 66",
                "    destroy old",
                "init",
                "    if old.values[1] == 66",
                "        testSuccess()");
    }

    @Test
    public void destroyedRootMustFitJassFieldStorage() {
        test().runCompiletimeFunctions(true).expectError("Cannot migrate object id 3")
            .lines("globals",
                "constant integer JASS_MAX_ARRAY_SIZE = 3",
                "endglobals",
                "package Test",
                "class Item",
                "    int field",
                "@compiletime Item keep = null",
                "@compiletime function seed()",
                "    for i = 1 to 3",
                "        keep = new Item()",
                "    keep.field = 66",
                "    destroy keep",
                "init",
                "    keep.field++");
    }

    @Test
    public void destroyedReplacementOwnsTheFinalStorage() {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "native testSuccess()",
                "function compiletime<T:>(T t) returns T",
                "    return t",
                "class Item",
                "    int field",
                "let old = compiletime(new Item())",
                "@compiletime function seed()",
                "    old.field = 66",
                "    destroy old",
                "    let last = new Item()",
                "    last.field = 77",
                "    destroy last",
                "init",
                "    if old.field == 77",
                "        testSuccess()");
    }

    @Test
    public void destroyedRootKeepsItsIdWithoutRecreatingTheObject() {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("package Test",
                "native testSuccess()",
                "function compiletime<T:>(T t) returns T",
                "    return t",
                "class Item",
                "    int field",
                "let old = compiletime(new Item())",
                "@compiletime int previous = 0",
                "@compiletime function seed()",
                "    previous = old castTo int",
                "    destroy old",
                "init",
                "    let fresh = new Item()",
                "    if old castTo int == previous and fresh != old",
                "        testSuccess()");
    }

    @Test
    public void destroyedScratchSpaceIsAvailableAfterEscapedIds() {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines("globals",
                "constant integer JASS_MAX_ARRAY_SIZE = 5",
                "endglobals",
                "package Test",
                "native testSuccess()",
                "class Item",
                "    int value",
                "@compiletime Item keep = null",
                "@compiletime int escaped = 0",
                "@compiletime function seed()",
                "    keep = new Item()",
                "    let saved = new Item()",
                "    escaped = (saved castTo int) + 0",
                "    let a = new Item()",
                "    let b = new Item()",
                "    destroy a",
                "    destroy b",
                "    destroy saved",
                "init",
                "    let fresh = new Item()",
                "    if fresh != keep and fresh castTo int > escaped",
                "        testSuccess()");
    }

    @Test
    public void deepCompiletimeChain() {
        test().runCompiletimeFunctions(true).lines("package Test",
            "function compiletime<T:>(T t) returns T",
            "    return t",
            "class Item",
            "    Item next",
            "function make() returns Item",
            "    var prev = new Item()",
            "    for i = 1 to 5000",
            "        let n = new Item()",
            "        n.next = prev",
            "        prev = n",
            "    return prev",
            "let first = compiletime(make())",
            "init",
            "    first.next = first.next.next");
    }

    @Test
    public void highestLegalMigratedArrayIndex() {
        test().testLua(true).luaOnly(false).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines(migratedIndex(2));
    }

    @Test
    public void luaArrayDoesNotUseJassLimit() {
        test().testLua(true).executeProg().runCompiletimeFunctions(true)
            .executeProgOnlyAfterTransforms().lines(migratedIndex(3));
    }

    @Test
    public void migratedArrayIndexMustFitTarget() {
        test().runCompiletimeFunctions(true).expectError("JASS_MAX_ARRAY_SIZE").lines(migratedIndex(3));
    }

    private static String[] migratedIndex(int index) {
        return new String[]{"globals",
            "constant integer JASS_MAX_ARRAY_SIZE = 3",
            "endglobals",
            "package Test",
            "native testSuccess()",
            "@compiletime int array numbers",
            "@compiletime function seed()",
            "    numbers[" + index + "] = 1",
            "init",
            "    if numbers[" + index + "] == 1",
            "        testSuccess()"};
    }
}
