package tests.wurstscript.tests;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import com.google.common.base.Charsets;
import com.google.common.io.Files;
import org.testng.annotations.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class CompiletimeTests extends WurstScriptTest {

    @Test
    public void compiletimeAnnotationWarnsOnInstanceFields() {
        test().expectWarning("has no effect on instance fields")
            .lines("package Test",
                   "class C",
                   "    @compiletime int value");
    }

    @Test
    public void testSimpleCompiletime() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .lines("package Test",
                        "native testSuccess()",
                        "function compiletime(int i) returns int",
                        "    return i",
                        "int i = 0",
                        "function next() returns int",
                        "    i++",
                        "    return i",
                        "constant a = compiletime(next())",
                        "constant b = compiletime(next())",
                        "init",
                        "    if a == 1 and b == 2",
                        "        testSuccess()");
    }

    @Test
    public void testSimpleCompiletimeReal() {
        test().executeProg(true)
            .runCompiletimeFunctions(true)
            .lines("package Test",
                "native testSuccess()",
                "function compiletime(real r) returns real",
                "    return r",
                "real r = 0.",
                "function next() returns real",
                "    r++",
                "    return r",
                "constant a = compiletime(next())",
                "constant b = compiletime(next())",
                "init",
                "    if a == 1. and b == 2.",
                "        testSuccess()");
    }

    /** Java prints a float from 10^7 on and below 10^-3 with an exponent, which Jass does not parse. */
    @Test
    public void compiletimeRealsBecomeDecimalLiterals() throws IOException {
        test().executeProg(true)
            .runCompiletimeFunctions(true)
            .lines("package Test",
                "native testSuccess()",
                "function compiletime(real r) returns real",
                "    return r",
                "@noinline function w(real x) returns real",
                "    return x",
                "constant big = compiletime(w(10000.) * w(1000.))",
                "constant huge = compiletime(w(30000.) * w(100000.) * w(1000.))",
                "constant small = compiletime(w(1.) / w(1024.))",
                "init",
                "    if not (big != w(10000.) * w(1000.)) and not (huge != w(30000.) * w(100000.) * w(1000.))",
                "        and not (small != w(1.) / w(1024.))",
                "        testSuccess()");
        String jass = Files.toString(new File(TEST_OUTPUT_PATH + "CompiletimeTests_compiletimeRealsBecomeDecimalLiterals_no_opts.j"), Charsets.UTF_8);
        // The header comment names the compiler's commit, whose hash can read like an exponent (557e639).
        String code = jass.replaceAll("(?m)^//.*$", "");
        assertFalse(java.util.regex.Pattern.compile("\\d[eE][-+]?\\d").matcher(code).find(), "no exponent:\n" + jass);
    }

    @Test
    public void testCompiletimeArray() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .lines("package Test",
                        "native testSuccess()",
                        "function compiletime(int i) returns int",
                        "    return i",
                        "int i = 0",
                        "function next(int a) returns int",
                        "    i++",
                        "    return i",
                        "constant ar = [compiletime(next(55)), compiletime(next(66))]",
                        "constant x = compiletime(ar[1])",
                        "init",
                        "    if ar[0] == 1 and ar[1] == 2 and x == 2",
                        "        testSuccess()");
    }

    @Test
    public void testUnsupportedCompiletimeArrayWarningIsAggregatedAndReadable() {
        Logger logger = (Logger) LoggerFactory.getLogger("default");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            test().withStdLib().testLua(true).luaOnly(true).runCompiletimeFunctions(true)
                .lines("package Test",
                    "@compiletime player array source",
                    "@compiletime function fill()",
                    "    source[0] = Player(0)",
                    "init",
                    "    source[0] = Player(0)");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        List<String> playerWarnings = appender.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .filter(message -> message.contains("Test_source"))
            .toList();
        assertEquals(playerWarnings.size(), 1, "expected one warning for the entire array");
        String warning = playerWarnings.get(0);
        assertTrue(warning.contains("1 unsupported compiletime entries"), warning);
        assertTrue(warning.contains("IlConstHandle"), warning);
        assertFalse(warning.contains("GlobalVarDef"), warning);
    }

    @Test
    public void testCompiletimePackageScalarState() {
        test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package A",
                   "@compiletime public int source = 1",
                   "@compiletime function fill()",
                   "    source = 42",
                   "endpackage",
                   "package B",
                   "import A",
                   "native testSuccess()",
                   "int observed = source",
                   "init",
                   "    if source == 42 and observed == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeObjectAndNullScalarState() {
        test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "class A",
                   "    int value",
                   "@compiletime A source",
                   "@compiletime string cleared = \"value\"",
                   "@compiletime function fill()",
                   "    source = new A",
                   "    source.value = 42",
                   "    cleared = null",
                   "init",
                   "    if source.value == 42 and cleared == null",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeScalarReplayOnlyWrittenValues() {
        test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package A",
                   "public int seed = 1",
                   "init",
                   "    seed = 2",
                   "endpackage",
                   "package B",
                   "import A",
                   "native testSuccess()",
                   "int observed = seed",
                   "@compiletime int migrated = 0",
                   "@compiletime function fill()",
                   "    let snapshot = observed",
                   "    migrated = snapshot + 41",
                   "init",
                   "    if observed == 2 and migrated == 42",
                   "        testSuccess()");
    }

    @Test
    public void testLazyScalarInitializerSideEffectsAreNotReplayed() {
        test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "int counter = 0",
                   "function bump() returns int",
                   "    counter++",
                   "    return counter",
                   "int observed = bump()",
                   "@compiletime int migrated",
                   "@compiletime function fill()",
                   "    let _snapshot = observed",
                   "    migrated = 42",
                   "init",
                   "    if counter == 1 and observed == 1 and migrated == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeScalarRuntimeWriteRemainsAuthoritative() {
        test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "@compiletime int source = 1",
                   "@compiletime function fill()",
                   "    source = 42",
                   "init",
                   "    source = 7",
                   "    if source == 7",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeClassStaticScalarState() {
        test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "class Counter",
                   "    @compiletime static int value = 1",
                   "    static function setValue(int newValue)",
                   "        value = newValue",
                   "    static function getValue() returns int",
                   "        return value",
                   "int observed = Counter.getValue()",
                   "@compiletime function fill()",
                   "    Counter.setValue(42)",
                   "init",
                   "    if Counter.getValue() == 42 and observed == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeGenericClassStaticScalarState() {
        test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "class Counter<T:>",
                   "    @compiletime static T value",
                   "    static function setValue(T newValue)",
                   "        value = newValue",
                   "    static function getValue() returns T",
                   "        return value",
                   "@compiletime function fill()",
                   "    Counter<int>.setValue(42)",
                   "init",
                   "    if Counter<int>.getValue() == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeArrayState() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "@compiletime int array source",
                   "@compiletime function fill()",
                   "    source[0] = 42",
                   "init",
                   "    if source[0] == 42",
                       "        testSuccess()");
    }

    @Test
    public void testCompiletimeArrayStateAfterSourceInitializer() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "@compiletime int array source = [1]",
                   "@compiletime function fill()",
                   "    source[0] = 42",
                   "init",
                   "    if source[0] == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeArrayStateLua() {
        test().testLua(true).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "@compiletime int array source = [1]",
                   "@compiletime function fill()",
                   "    source[0] = 42",
                   "init",
                   "    if source[0] == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeGenericArrayState() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "class Box<T:>",
                   "    @compiletime static T array store",
                   "    static function set(int index, T value)",
                   "        store[index] = value",
                   "    static function get(int index) returns T",
                   "        return store[index]",
                   "@compiletime function fill()",
                   "    Box<int>.set(0, 42)",
                   "init",
                   "    if Box<int>.get(0) == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeGenericArrayStateLua() {
        test().testLua(true).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "class Box<T:>",
                   "    @compiletime static T array store",
                   "    static function set(int index, T value)",
                   "        store[index] = value",
                   "    static function get(int index) returns T",
                   "        return store[index]",
                   "@compiletime function fill()",
                   "    Box<int>.set(0, 42)",
                   "init",
                   "    if Box<int>.get(0) == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeObjectArrayState() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "class A",
                   "    int value",
                   "@compiletime A array source",
                   "@compiletime function fill()",
                   "    source[0] = new A",
                   "    source[0].value = 42",
                   "init",
                   "    if source[0].value == 42",
                   "        testSuccess()");
    }

    @Test
    public void compiletimeHashtableKeepsErasedObjectValues() {
        test().testLua(true).luaOnly(false).executeProg(true)
            .executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("type agent extends handle",
                   "type hashtable extends agent",
                   "package Test",
                   "native testSuccess()",
                   "@extern native InitHashtable() returns hashtable",
                   "@extern native LoadInteger(hashtable h, int p, int c) returns int",
                   "@extern native SaveInteger(hashtable h, int p, int c, int i)",
                   "function compiletime<T:>(T t) returns T",
                   "    return t",
                   "class Map<V>",
                   "    hashtable data = InitHashtable()",
                   "    function put(int key, V value)",
                   "        SaveInteger(data, 0, key, value castTo int)",
                   "    function get(int key) returns V",
                   "        return LoadInteger(data, 0, key) castTo V",
                   "class Example",
                   "    let inner = new Map<int>()",
                   "let outer = compiletime(new Map<Example>())",
                   "@compiletime function fill()",
                   "    for i = 1 to 2",
                   "        let e = new Example()",
                   "        e.inner.put(1, i * 10)",
                   "        outer.put(i, e)",
                   "init",
                   "    let a = outer.get(1)",
                   "    let b = outer.get(2)",
                   "    let fresh = new Example()",
                   "    if a != fresh and b != fresh and a.inner != null and b.inner != null",
                   "        if a.inner.get(1) == 10 and b.inner.get(1) == 20",
                   "            testSuccess()");
    }

    @Test
    public void testCompiletimeHashtableArrayState() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("type agent extends handle",
                   "type hashtable extends agent",
                   "package Test",
                   "native testSuccess()",
                   "@extern native InitHashtable() returns hashtable",
                   "@extern native LoadInteger(hashtable h, int p, int c) returns int",
                   "@extern native SaveInteger(hashtable h, int p, int c, int i)",
                   "@compiletime hashtable array source",
                   "@compiletime function fill()",
                   "    source[0] = InitHashtable()",
                   "    SaveInteger(source[0], 2, 3, 42)",
                   "init",
                   "    if LoadInteger(source[0], 2, 3) == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeNullArrayState() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "@compiletime string array source = [\"value\"]",
                   "@compiletime function clear()",
                   "    source[0] = null",
                   "init",
                   "    if source[0] == null",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeTupleArrayState() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "tuple pair(int left, int right)",
                   "@compiletime pair array source",
                   "@compiletime function fill()",
                   "    source[0] = pair(42, 7)",
                   "init",
                   "    if source[0].left == 42 and source[0].right == 7",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeArrayStateAcrossPackages() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package A",
                   "@compiletime public int array source = [1]",
                   "@compiletime function fillA()",
                   "    source[0] = 42",
                   "init",
                   "    source[0] = 7",
                   "endpackage",
                   "package B",
                   "import A",
                   "native testSuccess()",
                   "init",
                   "    if source[0] == 7",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeArrayStateAcrossPackagesWithTwoInitializers() {
        test().executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package A",
                   "@compiletime public int array source = [1]",
                   "@compiletime function fillA()",
                   "    source[0] = 42",
                   "init",
                   "    source[0] = 7",
                   "endpackage",
                   "package B",
                   "import A",
                   "@compiletime int array other = [2]",
                   "@compiletime function fillB()",
                   "    other[0] = 9",
                   "native testSuccess()",
                   "init",
                   "    if source[0] == 7 and other[0] == 9",
                   "        testSuccess()",
                   "endpackage");
    }

    @Test
    public void testCompiletimeArrayReplayPrecedesDependentInitializer() {
        test().testLua(true).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package Test",
                   "native testSuccess()",
                   "@compiletime int array first = [1]",
                   "int observed = first[0]",
                   "@compiletime int array second = [2]",
                   "@compiletime function fill()",
                   "    first[0] = 42",
                   "    second[0] = 9",
                   "init",
                   "    if observed == 42 and first[0] == 42 and second[0] == 9",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeArrayReplayOnlyWrittenEntries() {
        test().testLua(true).executeProg(true).executeProgOnlyAfterTransforms().runCompiletimeFunctions(true)
            .lines("package A",
                   "public int seed = 1",
                   "init",
                   "    seed = 2",
                   "endpackage",
                   "package B",
                   "import A",
                   "native testSuccess()",
                   "@compiletime int array source = [seed, 0]",
                   "@compiletime function fill()",
                   "    source[1] = 42",
                   "init",
                   "    if source[0] == 2 and source[1] == 42",
                   "        testSuccess()");
    }

    @Test
    public void testCompiletimeHashtable() {
        test().executeProg(true).executeProgOnlyAfterTransforms()
                .runCompiletimeFunctions(true)
                .lines("type agent extends handle",
                        "type hashtable extends agent",
                        "package Test",
                        "native testSuccess()",
                        "@extern native InitHashtable() returns hashtable",
                        "@extern native LoadInteger(hashtable h, int p, int c) returns int",
                        "@extern native SaveInteger(hashtable h, int p, int c, int i)",
                        "function compiletime(hashtable h) returns hashtable",
                        "    return h",
                        "let h = compiletime(InitHashtable())",
                        "@compiletime",
                        "function foo()",
                        "    SaveInteger(h, 2, 3, 42)",
                        "init",
                        "    if LoadInteger(h, 2, 3) == 42",
                        "        testSuccess()");
    }

    @Test
    public void testCompiletimeHashtableReal() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("type agent extends handle",
                        "type hashtable extends agent",
                        "package Test",
                        "native testSuccess()",
                        "@extern native InitHashtable() returns hashtable",
                        "@extern native LoadReal(hashtable h, int p, int c) returns real",
                        "@extern native SaveReal(hashtable h, int p, int c, real i)",
                        "function compiletime(hashtable h) returns hashtable",
                        "    return h",
                        "let h = compiletime(InitHashtable())",
                        "@compiletime",
                        "function foo()",
                        "    SaveReal(h, 2, 3, 3.14)",
                        "init",
                        "    if LoadReal(h, 2, 3) == 3.14",
                        "        testSuccess()");
    }

    @Test
    public void testCompiletimeHashtableStr() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("type agent extends handle",
                        "type hashtable extends agent",
                        "package Test",
                        "native testSuccess()",
                        "@extern native InitHashtable() returns hashtable",
                        "@extern native LoadStr(hashtable h, int p, int c) returns string",
                        "@extern native SaveStr(hashtable h, int p, int c, string i)",
                        "function compiletime(hashtable h) returns hashtable",
                        "    return h",
                        "let h = compiletime(InitHashtable())",
                        "@compiletime",
                        "function foo()",
                        "    SaveStr(h, 2, 3, \"salami\")",
                        "init",
                        "    if LoadStr(h, 2, 3) == \"salami\"",
                        "        testSuccess()");
    }

    @Test
    public void testCompiletimeHashtableBool() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("type agent extends handle",
                        "type hashtable extends agent",
                        "package Test",
                        "native testSuccess()",
                        "@extern native InitHashtable() returns hashtable",
                        "@extern native LoadBoolean(hashtable h, int p, int c) returns bool",
                        "@extern native SaveBoolean(hashtable h, int p, int c, bool i)",
                        "function compiletime(hashtable h) returns hashtable",
                        "    return h",
                        "let h = compiletime(InitHashtable())",
                        "@compiletime",
                        "function foo()",
                        "    SaveBoolean(h, 2, 3, true)",
                        "init",
                        "    if LoadBoolean(h, 2, 3) == true",
                        "        testSuccess()");
    }

    @Test
    public void testPersistCompiletimeClass() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class A",
                        "    string x",
                        "    int y",
                        "function compiletime(A a) returns A",
                        "    return a",
                        "let a = compiletime(new A)",
                        "@compiletime",
                        "function foo()",
                        "    a.x = \"schwardemage\"",
                        "    a.y = 42",
                        "init",
                        "    if a.x == \"schwardemage\" and a.y == 42",
                        "        testSuccess()");
    }

    @Test
    public void testPersistCompiletimeNewGenericClass() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class PureMap<T:>",
                        "    T value",
                        "    function put(T value)",
                        "        this.value = value",
                        "    function get() returns T",
                        "        return value",
                        "function compiletime<T:>(T value) returns T",
                        "    return value",
                        "PureMap<int> map = compiletime(new PureMap<int>)",
                        "@compiletime function populate()",
                        "    map.put(42)",
                        "init",
                        "    if map.get() == 42",
                        "        testSuccess()");
    }

    @Test
    public void testPersistCompiletimeClassCycle() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class A",
                        "    A x",
                        "    int y",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "let a = compiletime(new A)",
                        "@compiletime",
                        "function foo()",
                        "    a.x = new A",
                        "    a.x.x = new A",
                        "    a.x.x.x = a",
                        "    a.y = 42",
                        "    a.x.y = 43",
                        "    a.x.x.y = 43",
                        "init",
                        "    if a.x.x.x.y == 42",
                        "        testSuccess()");
    }


    @Test
    public void testPersistCompiletimeClassTuple() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class A",
                        "    int y",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "tuple pair(A a, A b)",
                        "let a = compiletime(pair(new A, new A))",
                        "@compiletime",
                        "function foo()",
                        "    a.a.y = 42",
                        "    a.b.y = 43",
                        "init",
                        "    if a.a.y == 42 and a.b.y == 43",
                        "        testSuccess()");
    }

    /** A compile-time object of a new-generic class keeps its fields: its holding global is no static of the class. */
    @Test
    public void testPersistCompiletimeObjectOfNewGenericClass() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class Box<T:>",
                        "    T value",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns Box<int>",
                        "    let b = new Box<int>",
                        "    b.value = 5",
                        "    return b",
                        "let kept = compiletime(build())",
                        "init",
                        "    let other = new Box<int>",
                        "    other.value = 7",
                        "    if kept.value == 5 and other.value == 7",
                        "        testSuccess()");
    }

    /**
     * A compile-time object of a new-generic class keeps its id after dropped ones, as #1504 keeps it for others, and
     * the next object of the class comes after the highest id used at compile time. On Jass the instantiation is a class
     * of its own with its own allocator after compile time, which the replay resumes.
     */
    @Test
    public void testCompiletimeObjectOfNewGenericClassKeepsIdAfterDroppedObject() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "class Box<T:>",
                        "    T value",
                        "    int storedId",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "function build() returns Box<int>",
                        "    new Box<int>",
                        "    let keep = new Box<int>",
                        "    keep.value = 5",
                        "    keep.storedId = keep castTo int",
                        "    new Box<int>",
                        "    return keep",
                        "let kept = compiletime(build())",
                        "init",
                        "    if kept castTo int != kept.storedId",
                        "        testFail(\"id\")",
                        "    let other = new Box<int>",
                        "    other.value = 7",
                        "    if kept.value != 5 or other.value != 7",
                        "        testFail(\"value\")",
                        "    if other castTo int != 4",
                        "        testFail(\"next id\")",
                        "    testSuccess()");
    }

    /**
     * Two instantiations made at compile time share the erased class's ids there, freed ones included; each keeps its
     * id, and the objects made at run time collide with none of them.
     */
    private void assertTwoInstantiationsKeepTheirCompiletimeIds(boolean optimized) {
        TestConfig config = test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms();
        if (optimized) {
            config = config.inline().localOptimizations();
        }
        config.lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "class Box<T:>",
                        "    T value",
                        "    int storedId",
                        "    function get() returns T",
                        "        return value",
                        "@compiletime Box<int> a = null",
                        "@compiletime Box<string> b = null",
                        "@compiletime Box<int> c = null",
                        "@compiletime int maxId = 0",
                        "@compiletime function build()",
                        "    a = new Box<int>",
                        "    a.value = 1",
                        "    a.storedId = a castTo int",
                        "    let tmp = new Box<string>",
                        "    b = new Box<string>",
                        "    b.value = \"b\"",
                        "    b.storedId = b castTo int",
                        "    destroy tmp",
                        "    new Box<int>",
                        "    let d = new Box<string>",
                        "    destroy d",
                        "    c = new Box<int>",
                        "    c.value = 3",
                        "    c.storedId = c castTo int",
                        "    let last = new Box<string>",
                        "    maxId = last castTo int",
                        "init",
                        "    if a castTo int != a.storedId or b castTo int != b.storedId or c castTo int != c.storedId",
                        "        testFail(\"id\")",
                        "    let n1 = new Box<int>",
                        "    n1.value = 11",
                        "    let n2 = new Box<int>",
                        "    n2.value = 12",
                        "    let s1 = new Box<string>",
                        "    s1.value = \"s1\"",
                        "    let s2 = new Box<string>",
                        "    s2.value = \"s2\"",
                        "    if n1 castTo int <= maxId or n2 castTo int <= maxId or s1 castTo int <= maxId or s2 castTo int <= maxId",
                        "        testFail(\"run-time id\")",
                        "    if a.get() != 1 or b.get() != \"b\" or c.get() != 3",
                        "        testFail(\"kept value\")",
                        "    if n1.get() != 11 or n2.get() != 12 or s1.get() != \"s1\" or s2.get() != \"s2\"",
                        "        testFail(\"run-time value\")",
                        "    testSuccess()");
    }

    @Test
    public void testCompiletimeObjectsOfTwoNewGenericInstantiationsKeepTheirIds() {
        assertTwoInstantiationsKeepTheirCompiletimeIds(false);
    }

    @Test
    public void testCompiletimeObjectsOfTwoNewGenericInstantiationsKeepTheirIdsOptimized() {
        assertTwoInstantiationsKeepTheirCompiletimeIds(true);
    }

    /**
     * Instantiations joined to a plain class by an interface are one allocator group on Jass, as on Lua; the objects
     * of all three keep their ids, dispatch through the interface, and the run-time objects take new ids.
     */
    @Test
    public void testCompiletimeObjectsOfNewGenericClassJoinedByInterfaceKeepTheirIds() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "interface I",
                        "    function id() returns int",
                        "class Plain implements I",
                        "    int storedId",
                        "    function id() returns int",
                        "        return storedId",
                        "class Box<T:> implements I",
                        "    T value",
                        "    int storedId",
                        "    function id() returns int",
                        "        return storedId",
                        "@compiletime Plain p = null",
                        "@compiletime Box<int> bi = null",
                        "@compiletime Box<string> bs = null",
                        "@compiletime function build()",
                        "    new Plain",
                        "    bi = new Box<int>",
                        "    bi.value = 2",
                        "    bi.storedId = bi castTo int",
                        "    let tmp = new Plain",
                        "    p = new Plain",
                        "    p.storedId = p castTo int",
                        "    destroy tmp",
                        "    bs = new Box<string>",
                        "    bs.value = \"s\"",
                        "    bs.storedId = bs castTo int",
                        "function idOf(I i) returns int",
                        "    return i.id()",
                        "init",
                        "    if p castTo int != p.storedId or bi castTo int != bi.storedId or bs castTo int != bs.storedId",
                        "        testFail(\"id\")",
                        "    if idOf(p) != p.storedId or idOf(bi) != bi.storedId or idOf(bs) != bs.storedId",
                        "        testFail(\"dispatch\")",
                        "    let np = new Plain",
                        "    np.storedId = 100",
                        "    let nb = new Box<int>",
                        "    nb.storedId = 101",
                        "    let ns = new Box<string>",
                        "    ns.storedId = 102",
                        "    if np castTo int <= 4 or nb castTo int <= 4 or ns castTo int <= 4",
                        "        testFail(\"run-time id\")",
                        "    if np castTo int == nb castTo int or nb castTo int == ns castTo int or np castTo int == ns castTo int",
                        "        testFail(\"run-time ids collide\")",
                        "    if idOf(p) != p castTo int or idOf(bi) != bi castTo int or idOf(bs) != bs castTo int",
                        "        testFail(\"kept after run time\")",
                        "    if idOf(np) != 100 or idOf(nb) != 101 or idOf(ns) != 102 or bi.value != 2 or bs.value != \"s\"",
                        "        testFail(\"run-time value\")",
                        "    testSuccess()");
    }

    /**
     * An instantiation with no kept object continues after the compile-time ids too, as on Lua: a run-time Box&lt;string&gt;
     * does not get the id a dropped compile-time Box&lt;string&gt; had and a compile-time scalar recorded, and neither
     * does an instantiation which exists only at run time.
     */
    @Test
    public void testCompiletimeDroppedObjectOfOtherInstantiationKeepsItsIdUnused() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "class Box<T:>",
                        "    T value",
                        "@compiletime int tempId = 0",
                        "@compiletime Box<int> kept = null",
                        "@compiletime function build()",
                        "    let temp = new Box<string>",
                        "    tempId = temp castTo int",
                        "    kept = new Box<int>",
                        "    kept.value = 2",
                        "init",
                        "    let s = new Box<string>",
                        "    s.value = \"s\"",
                        "    let r = new Box<real>",
                        "    r.value = 1.5",
                        "    if s castTo int == tempId",
                        "        testFail(\"dropped id reused\")",
                        "    if s castTo int <= kept castTo int or r castTo int <= kept castTo int",
                        "        testFail(\"run-time id below the compile-time ids\")",
                        "    if kept.value != 2 or s.value != \"s\" or r.value != 1.5",
                        "        testFail(\"value\")",
                        "    testSuccess()");
    }

    /** In #1641, wrapping the ID generator in compiletime(...) reused one ID for the entire loop. */
    @Test
    public void compiletimeExpressionIsSharedButDirectCallsAdvanceInConstructorLoop() {
        luaAndJassCompiletime()
            .lines("package Test",
                   "native testSuccess()",
                   "function compiletime(int i) returns int",
                   "    return i",
                   "int counter = 0",
                   "function nextId() returns int",
                   "    counter++",
                   "    return counter",
                   "@compiletime int array shared",
                   "@compiletime int array ids",
                   "class Example",
                   "    construct()",
                   "        for i = 1 to 3",
                   "            shared[i] = compiletime(nextId())",
                   "            ids[i] = nextId()",
                   "@compiletime function createAbilities()",
                   "    new Example()",
                   "init",
                   "    if shared[1] == 1 and shared[2] == 1 and shared[3] == 1",
                   "        and ids[1] == 2 and ids[2] == 3 and ids[3] == 4",
                   "        testSuccess()");
    }

    /** The manual's compiletime migration example must retain both the map's size and its entries (#1641). */
    @Test
    public void testCompiletimeHashMapMigration() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Example",
                        "import HashMap",
                        "let damageTable = compiletime(new HashMap<int, int>())",
                        "@compiletime function buildDamageTable()",
                        "    for i = 1 to 100",
                        "        damageTable.put(i, i * i)",
                        "function getDamage(int level) returns int",
                        "    return damageTable.get(level)",
                        "init",
                        "    if damageTable.size() == 100 and getDamage(50) == 2500",
                        "        testSuccess()");
    }

    /** #1641: the only path to the Example goes through the integer value in the outer table. */
    @Test
    public void iterableMapMigratesAnObjectAndItsNestedMap() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg()
            .runCompiletimeFunctions(true).executeProgOnlyAfterTransforms()
            .lines("package Test",
                   "import HashMap",
                   "class Example",
                   "    let inner = new IterableMap<int, Example>()",
                   "let outer = compiletime(new IterableMap<int, Example>())",
                   "@compiletime function fill()",
                   "    let e = new Example()",
                   "    outer.put(1, e)",
                   "    outer.put(2, e)",
                   "    e.inner.put(3, e)",
                   "init",
                   "    let e = outer.get(1)",
                   "    if e != null and e.inner != null and e == outer.get(2) and e.inner.get(3) == e",
                   "        testSuccess()");
    }

    /** A compile-time old-generic HashMap keyed by the ids of new-generic objects finds them at run time. */
    @Test
    public void testCompiletimeHashMapKeyedByIdOfNewGenericObject() {
        test().withStdLib().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "import HashMap",
                        "class Box<T:>",
                        "    T value",
                        "@compiletime HashMap<int, Box<int>> byId = null",
                        "@compiletime Box<int> a = null",
                        "@compiletime Box<int> b = null",
                        "@compiletime function build()",
                        "    byId = new HashMap<int, Box<int>>",
                        "    new Box<int>",
                        "    a = new Box<int>",
                        "    a.value = 10",
                        "    byId.put(a castTo int, a)",
                        "    new Box<string>",
                        "    b = new Box<int>",
                        "    b.value = 20",
                        "    byId.put(b castTo int, b)",
                        "init",
                        "    let other = new Box<int>",
                        "    other.value = 30",
                        // through locals: on Jass a field read of an old-generic call's result fails without compile
                        // time too (testPersistCompiletimeObjectOfNewGenericClassInOldGenericHolder)
                        "    Box<int> gotA = byId.get(a castTo int)",
                        "    Box<int> gotB = byId.get(b castTo int)",
                        "    if byId.has(a castTo int) and gotA == a and gotB == b and gotA.value == 10 and gotB.value == 20",
                        "        and not byId.has(other castTo int)",
                        "        testSuccess()");
    }

    /** A compile-time object of a plain class keeps its id on Jass when the program also has a new-generic class. */
    @Test
    public void testCompiletimeObjectKeepsIdNextToNewGenericClass() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "class A",
                        "    int storedId",
                        "class Box<T:>",
                        "    T value",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "function build() returns A",
                        "    new A",
                        "    let keep = new A",
                        "    keep.storedId = keep castTo int",
                        "    return keep",
                        "let kept = compiletime(build())",
                        "init",
                        "    let other = new A",
                        "    other.storedId = 9",
                        "    let box = new Box<int>",
                        "    box.value = 1",
                        "    if kept castTo int != kept.storedId or kept.storedId != 2",
                        "        testFail(\"id\")",
                        "    if other castTo int != 3 or box.value != 1",
                        "        testFail(\"next id\")",
                        "    testSuccess()");
    }

    /** A new-generic object kept in a @compiletime global, from a class with a real static, replays the global. */
    @Test
    public void testCompiletimeGlobalHoldingObjectOfNewGenericClassWithStatic() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "class Box<T:>",
                        "    static int made = 0",
                        "    T v",
                        "    construct(T v)",
                        "        this.v = v",
                        "        made++",
                        "    function count() returns int",
                        "        return made",
                        "    function get() returns T",
                        "        return v",
                        "@compiletime Box<int> early = null",
                        "@compiletime function makeEarly()",
                        "    early = new Box<int>(5)",
                        "init",
                        "    let b = new Box<int>(6)",
                        "    let s = new Box<string>(\"x\")",
                        "    if early.get() != 5",
                        "        testFail(\"value\")",
                        "    if b.count() != 1 or s.count() != 1 or early.count() != 1",
                        "        testFail(\"count\")",
                        "    testSuccess()");
    }

    /** A compile-time object of a new-generic class with a @compiletime static T keeps both per instantiation. */
    @Test
    public void testPersistCompiletimeObjectOfNewGenericClassWithStaticT() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "class Box<T:>",
                        "    @compiletime static T last",
                        "    T value",
                        "    construct(T value)",
                        "        this.value = value",
                        "        last = value",
                        "    static function getLast() returns T",
                        "        return last",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns Box<int>",
                        "    return new Box<int>(5)",
                        "let kept = compiletime(build())",
                        "init",
                        "    if kept.value != 5",
                        "        testFail(\"value\")",
                        "    if Box<int>.getLast() != 5",
                        "        testFail(\"static int\")",
                        "    let s = new Box<string>(\"x\")",
                        "    if Box<string>.getLast() != \"x\" or Box<int>.getLast() != 5 or s.value != \"x\"",
                        "        testFail(\"static string\")",
                        "    testSuccess()");
    }

    /** Compile-time objects of two instantiations of one new-generic class each keep their own fields. */
    @Test
    public void testPersistCompiletimeObjectsOfTwoNewGenericInstantiations() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "native testFail(string s)",
                        "class Box<T:>",
                        "    T value",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function buildInt() returns Box<int>",
                        "    let b = new Box<int>",
                        "    b.value = 5",
                        "    return b",
                        "@compiletime function buildString() returns Box<string>",
                        "    let b = new Box<string>",
                        "    b.value = \"five\"",
                        "    return b",
                        "let keptInt = compiletime(buildInt())",
                        "let keptString = compiletime(buildString())",
                        "init",
                        "    let other = new Box<int>",
                        "    other.value = 7",
                        "    if keptInt.value != 5 or other.value != 7",
                        "        testFail(\"int\")",
                        "    if keptString.value != \"five\"",
                        "        testFail(\"string\")",
                        "    testSuccess()");
    }

    /** A compile-time object of a class which extends a new-generic class keeps its inherited field. */
    @Test
    public void testPersistCompiletimeObjectOfSubclassOfNewGenericClass() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class Box<T:>",
                        "    T value",
                        "    function get() returns T",
                        "        return value",
                        "class IntBox extends Box<int>",
                        "    int extra",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns IntBox",
                        "    let b = new IntBox",
                        "    b.value = 5",
                        "    b.extra = 6",
                        "    return b",
                        "let kept = compiletime(build())",
                        "init",
                        "    if kept.get() == 5 and kept.value == 5 and kept.extra == 6",
                        "        testSuccess()");
    }

    /** A compile-time object of a new-generic class held by an old-generic object comes back with its fields. */
    @Test
    public void testPersistCompiletimeObjectOfNewGenericClassInOldGenericHolder() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class Box<T:>",
                        "    T value",
                        "class Holder<T>",
                        "    T item",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns Holder<Box<int>>",
                        "    let b = new Box<int>",
                        "    b.value = 5",
                        "    let h = new Holder<Box<int>>",
                        "    h.item = b",
                        "    return h",
                        "let kept = compiletime(build())",
                        "init",
                        // through a local: on Jass kept.item.value fails without compile time too ("Could not find
                        // field array for Holder_item[...].Box_value"), a separate defect
                        "    Box<int> item = kept.item",
                        "    if item.value == 5",
                        "        testSuccess()");
    }

    /** The compile-time object of a new-generic class keeps its fields with -inline -localOptimizations on both targets. */
    @Test
    public void testPersistCompiletimeObjectOfNewGenericClassOptimized() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .inline().localOptimizations()
                .lines("package Test",
                        "native testSuccess()",
                        "class Box<T:>",
                        "    T value",
                        "    function get() returns T",
                        "        return value",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns Box<int>",
                        "    let b = new Box<int>",
                        "    b.value = 5",
                        "    return b",
                        "let kept = compiletime(build())",
                        "init",
                        "    let other = new Box<int>",
                        "    other.value = 7",
                        "    if kept.get() == 5 and other.get() == 7",
                        "        testSuccess()");
    }

    // An object read back from an old-generic HashMap at compile time is the object that was put in.
    @Test
    public void testCompiletimeOldGenericMapGetReturnsTheSameObject() {
        test().withStdLib().executeProg().executeProgOnlyAfterTransforms().lines(
            "package Test",
            "import HashMap",
            "class A",
            "function check() returns boolean",
            "    let kept = new A",
            "    let m = new HashMap<int, A>",
            "    m.put(7, kept)",
            "    return m.get(7) == kept",
            "let sameAtCompileTime = compiletime(check())",
            "init",
            "    if sameAtCompileTime and check()",
            "        testSuccess()");
    }

    /** Runs {@code check} at compile time and at run time; both must answer true. */
    private void assertOldGenericCheckAtCompileTime(String... checkBody) {
        List<String> lines = new ArrayList<>(List.of(
            "package Test",
            "import HashMap",
            "import HashList",
            "import LinkedList",
            "class A",
            "    int x",
            "    function value() returns int",
            "        return x + 1",
            "function check() returns boolean"));
        for (String line : checkBody) {
            lines.add("    " + line);
        }
        lines.addAll(List.of(
            "let sameAtCompileTime = compiletime(check())",
            "init",
            "    if sameAtCompileTime and check()",
            "        testSuccess()"));
        test().withStdLib().executeProg().executeProgOnlyAfterTransforms().lines(lines.toArray(new String[0]));
    }

    // The object read back from an old-generic HashMap equals the one put in from either side, and != agrees.
    @Test
    public void testCompiletimeOldGenericMapGetComparesOnEitherSide() {
        assertOldGenericCheckAtCompileTime(
            "let kept = new A",
            "let other = new A",
            "let m = new HashMap<int, A>",
            "m.put(7, kept)",
            "return kept == m.get(7) and not (m.get(7) != kept) and m.get(7) != other and other != m.get(7)");
    }

    // In a tuple too, the object read back from an old-generic HashMap equals the one put in, and != agrees.
    @Test
    public void testCompiletimeOldGenericMapGetComparesInsideATuple() {
        test().withStdLib().executeProg().executeProgOnlyAfterTransforms().lines(
            "package Test",
            "import HashMap",
            "class A",
            "tuple holder(A a, real r)",
            "function check() returns boolean",
            "    let kept = new A",
            "    let other = new A",
            "    let m = new HashMap<int, A>",
            "    m.put(7, kept)",
            "    let p = holder(m.get(7), 0.5)",
            "    let q = holder(kept, 0.5)",
            "    return p == q and not (p != q) and p != holder(other, 0.5)",
            "let sameAtCompileTime = compiletime(check())",
            "init",
            "    if sameAtCompileTime and check()",
            "        testSuccess()");
    }

    // An object read back from an old-generic HashList at compile time is the object that was added.
    @Test
    public void testCompiletimeOldGenericHashListGetReturnsTheSameObject() {
        assertOldGenericCheckAtCompileTime(
            "let kept = new A",
            "let l = new HashList<A>",
            "l.add(kept)",
            "return l.get(0) == kept and l.has(kept)");
    }

    // A generic container read back from an old-generic HashMap is the container put in, and so is its element.
    @Test
    public void testCompiletimeOldGenericNestedContainerReturnsTheSameObjects() {
        assertOldGenericCheckAtCompileTime(
            "let kept = new A",
            "let inner = new HashMap<int, A>",
            "inner.put(2, kept)",
            "let outer = new HashMap<int, HashMap<int, A>>",
            "outer.put(1, inner)",
            "let lists = new HashMap<int, LinkedList<A>>",
            "let list = new LinkedList<A>",
            "list.add(kept)",
            "lists.put(1, list)",
            "return outer.get(1) == inner and outer.get(1).get(2) == kept and lists.get(1) == list",
            "    and lists.get(1).get(0) == kept");
    }

    // An object read back from an old-generic HashMap at compile time works as a receiver.
    @Test
    public void testCompiletimeOldGenericMapGetAsReceiver() {
        assertOldGenericCheckAtCompileTime(
            "let kept = new A",
            "let m = new HashMap<int, A>",
            "m.put(7, kept)",
            "m.get(7).x = 4",
            "return kept.x == 4 and m.get(7).value() == 5");
    }

    @Test
    public void testCompiletimeObjectKeepsIdAfterDroppedObject() throws IOException {
        // The object which is not kept still took an id, so the kept one has id 2 on both targets.
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class A",
                        "    int storedId",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns A",
                        "    new A",
                        "    let keep = new A",
                        "    keep.storedId = keep castTo int",
                        "    return keep",
                        "let kept = compiletime(build())",
                        "init",
                        "    if kept castTo int == kept.storedId",
                        "        testSuccess()");
        // Lua's one allocator continues after the dropped object's id before the kept one is made, and the
        // id the kept object stored at compile time is the one it gets.
        String lua = compiledLua("testCompiletimeObjectKeepsIdAfterDroppedObject");
        java.util.regex.Matcher replay = java.util.regex.Pattern.compile(
            "__wurst_objectFreeCount = 0\\s+__wurst_objectMax = (\\d+)\\s+(\\w+) = A_create\\d*\\(\\)\\s+"
                + "A_storedId_storage\\[\\2\\] = (\\d+)").matcher(lua);
        assertTrue(replay.find(), lua);
        assertEquals(Integer.parseInt(replay.group(3)), Integer.parseInt(replay.group(1)) + 1, lua);
    }

    @Test
    public void testCompiletimeObjectIdMigration() {
        test().testLua(true).luaOnly(false).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class A",
                        "    int storedId",
                        "tuple BuildResult(A obj, int maxId)",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns BuildResult",
                        "    let keep = new A",
                        "    keep.storedId = keep castTo int",
                        "    let temp1 = new A",
                        "    let temp2 = new A",
                        "    let maxId = temp2 castTo int",
                        "    destroy temp1",
                        "    destroy temp2",
                        "    return BuildResult(keep, maxId)",
                        "let result = compiletime(build())",
                        "init",
                        "    let newA = new A",
                        "    if result.obj castTo int == result.obj.storedId",
                        "        and newA castTo int == result.maxId + 1",
                        "        testSuccess()");
    }

    @Test
    public void testCompiletimeObjectIdMigrationStress() {
        test().executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .luaExempt(LuaExemption.OBJECT_BOOKKEEPING, "Succeed function not called")
                .lines("package Test",
                        "native testSuccess()",
                        "class A",
                        "    int idSnapshot",
                        "class B",
                        "    int idSnapshot",
                        "tuple BuildResult(A keepA, B keepB, int maxA, int maxB)",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns BuildResult",
                        "    A keepA = null",
                        "    B keepB = null",
                        "    int maxA = 0",
                        "    int maxB = 0",
                        "    for i = 1 to 200",
                        "        let a = new A",
                        "        a.idSnapshot = a castTo int",
                        "        maxA = a castTo int",
                        "        if i % 25 == 0",
                        "            keepA = a",
                        "        else",
                        "            destroy a",
                        "        let b = new B",
                        "        b.idSnapshot = b castTo int",
                        "        maxB = b castTo int",
                        "        if i % 30 == 0",
                        "            keepB = b",
                        "        else",
                        "            destroy b",
                        "    return BuildResult(keepA, keepB, maxA, maxB)",
                        "let result = compiletime(build())",
                        "init",
                        "    let newA = new A",
                        "    let newB = new B",
                        "    if result.keepA.idSnapshot == result.keepA castTo int",
                        "        and result.keepB.idSnapshot == result.keepB castTo int",
                        "        and newA castTo int == result.maxA + 1",
                        "        and newB castTo int == result.maxB + 1",
                        "        testSuccess()");
    }

    /**
     * Lua has one id space for all classes where Jass has one per inheritance group, so the compile-time
     * objects of unrelated classes have distinct ids there and an object made at run time follows the
     * highest id of any class.
     */
    @Test
    public void testCompiletimeObjectIdMigrationSharesOneIdSpaceOnLua() {
        test().testLua(true).executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "native testSuccess()",
                        "class A",
                        "    int idSnapshot",
                        "class B",
                        "    int idSnapshot",
                        "tuple BuildResult(A keepA, B keepB, A lastA, int maxId)",
                        "function compiletime<T:>(T t) returns T",
                        "    return t",
                        "@compiletime function build() returns BuildResult",
                        "    A keepA = null",
                        "    B keepB = null",
                        "    A lastA = null",
                        "    int maxId = 0",
                        "    for i = 1 to 200",
                        "        let a = new A",
                        "        a.idSnapshot = a castTo int",
                        "        maxId = max(maxId, a castTo int)",
                        "        if i % 25 == 0",
                        "            keepA = a",
                        "        else",
                        "            destroy a",
                        "        let b = new B",
                        "        b.idSnapshot = b castTo int",
                        "        maxId = max(maxId, b castTo int)",
                        "        if i % 30 == 0",
                        "            keepB = b",
                        "        else",
                        "            destroy b",
                        "    lastA = new A",
                        "    lastA.idSnapshot = lastA castTo int",
                        "    maxId = max(maxId, lastA castTo int)",
                        "    return BuildResult(keepA, keepB, lastA, maxId)",
                        "function max(int a, int b) returns int",
                        "    if a > b",
                        "        return a",
                        "    return b",
                        "let result = compiletime(build())",
                        "init",
                        "    let newA = new A",
                        "    let newB = new B",
                        "    if result.keepA.idSnapshot == result.keepA castTo int",
                        "        and result.keepB.idSnapshot == result.keepB castTo int",
                        "        and result.lastA.idSnapshot == result.lastA castTo int",
                        "        and result.keepA castTo int != result.keepB castTo int",
                        "        and newA castTo int == result.maxId + 1",
                        "        and newB castTo int == result.maxId + 2",
                        "        testSuccess()");
    }

    @Test
    public void testInterpreterIdRecyclingWithHashMap() {
        test().withStdLib()
                .executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Hello",
                        "import HashMap",
                        "class MyClass",
                        "    int payload",
                        "",
                        "    construct(int payload)",
                        "        this.payload = payload",
                        "",
                        "function buildSequence(string label) returns string",
                        "    let map = new HashMap<int, MyClass>",
                        "",
                        "    let a = new MyClass(11)",
                        "    let b = new MyClass(23)",
                        "    let c = new MyClass(37)",
                        "",
                        "    let idA = a castTo int",
                        "    let idB = b castTo int",
                        "    let idC = c castTo int",
                        "",
                        "    map.put(idA, a)",
                        "    map.put(idB, b)",
                        "    map.put(idC, c)",
                        "    print(label + \" create a id=\" + idA.toString() + \" payload=11\")",
                        "    print(label + \" create b id=\" + idB.toString() + \" payload=23\")",
                        "    print(label + \" create c id=\" + idC.toString() + \" payload=37\")",
                        "",
                        "    map.remove(idB)",
                        "    print(label + \" remove b-from-map id=\" + idB.toString())",
                        "    destroy b",
                        "    print(label + \" destroy b id=\" + idB.toString())",
                        "",
                        "    let d = new MyClass(41)",
                        "    let idD = d castTo int",
                        "    map.put(idD, d)",
                        "    print(label + \" create d id=\" + idD.toString() + \" payload=41\")",
                        "    print(label + \" recycled b->d = \" + (idB == idD).toString())",
                        "",
                        "    var prev = new MyClass(100)",
                        "    var prevId = prev castTo int",
                        "    print(label + \" cycle seed id=\" + prevId.toString())",
                        "    for i = 1 to 4",
                        "        destroy prev",
                        "        print(label + \" cycle \" + i.toString() + \" destroy id=\" + prevId.toString())",
                        "        let next = new MyClass(100 + i)",
                        "        let nextId = next castTo int",
                        "        print(label + \" cycle \" + i.toString() + \" create id=\" + nextId.toString() + \" recycled=\" + (nextId == prevId).toString())",
                        "        prev = next",
                        "        prevId = nextId",
                        "    destroy prev",
                        "    print(label + \" final destroy id=\" + prevId.toString())",
                        "",
                        "    map.get(idA).payload.assertEquals(11)",
                        "    map.get(idC).payload.assertEquals(37)",
                        "    map.get(idD).payload.assertEquals(41)",
                        "    map.size().assertEquals(3)",
                        "",
                        "    let seqA = map.get(idA).payload * 100 + map.get(idC).payload",
                        "    let seqB = map.get(idD).payload * 10 + map.size()",
                        "    let recycled = (idB == idD).toInt()",
                        "",
                        "    let sequence = seqA.toString() + \":\" + seqB.toString() + \":\" + recycled.toString()",
                        "    print(label + \" \" + sequence)",
                        "    return sequence",
                        "",
                        "init",
                        "    let sequence = buildSequence(\"RT\")",
                        "    if sequence == \"1137:413:1\"",
                        "        testSuccess()",
                        "",
                        "@compiletime",
                        "function interpreterIdRecyclingCompiletime()",
                        "    let sequence = buildSequence(\"CT\")",
                        "    print(\"CT-VERIFY \" + sequence)",
                        "    sequence.assertEquals(\"1137:413:1\")");
    }

    @Test
    public void checkCompiletimeAnnotation1() {
        testAssertErrorsLines(false, "Functions annotated '@compiletime' may not take parameters.",
                "package test",
                "@compiletime",
                "function foo(int x)");
    }

    @Test
    public void checkCompiletimeAnnotation2() {
        testAssertErrorsLines(false, "Functions annotated '@compiletime' must be static.",
                "package test",
                "class C",
                "    @compiletime",
                "    function foo()");

    }


    @Test
    public void nullBug() {
        testAssertOkLinesWithStdLib(true,
                "package Hello",
                "import LinkedList",
                "",
                "function myFunction(int i) returns string",
                "	if 0 == i",
                "		return null // This causes the bug",
                "	else",
                "		return \"i=\" + i.toString()",
                "",
                "init",
                "	let original = new LinkedList<int>..add(0, 1, 2)",
                "	let mapped = original.map(i -> myFunction(i))",
                "	if mapped.get(1) == \"i=1\"",
                "		testSuccess()");

    }

    @Test
    public void testCompiletimeSQLite() {
        test().withStdLib()
                .executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "import LinkedList",
                        "@extern native sqlite_open(string path) returns int",
                        "@extern native sqlite_prepare(int conn, string q) returns int",
                        "@extern native sqlite_step(int stmt) returns boolean",
                        "@extern native sqlite_column_string(int stmt, int idx) returns string",
                        "@extern native sqlite_column_int(int stmt, int idx) returns int",
                        "@extern native sqlite_column_real(int stmt, int idx) returns real",
                        "@extern native sqlite_column_count(int stmt) returns int",
                        "@extern native sqlite_exec(int conn, string q)",
                        "@extern native sqlite_bind_int(int stmt, int idx, int value)",
                        "@extern native sqlite_bind_real(int stmt, int idx, real value)",
                        "@extern native sqlite_bind_string(int stmt, int idx, string value)",
                        "@extern native sqlite_reset(int stmt)",
                        "@extern native sqlite_finalize(int stmt)",
                        "@extern native sqlite_close(int conn)",
                        "",
                        "function testFullSQLiteApi() returns int",
                        "    let db = sqlite_open(\":memory:\")",
                        "    sqlite_exec(db, \"CREATE TABLE Items (id INTEGER, name TEXT, price REAL)\")",
                        "    let insert = sqlite_prepare(db, \"INSERT INTO Items VALUES (?, ?, ?)\")",
                        "    sqlite_bind_int(insert, 1, 101)",
                        "    sqlite_bind_string(insert, 2, \"Sword\")",
                        "    sqlite_bind_real(insert, 3, 15.5)",
                        "    let s1 = sqlite_step(insert)",
                        "    let s2 = sqlite_step(insert)",
                        "    sqlite_reset(insert)",
                        "    sqlite_bind_int(insert, 1, 102)",
                        "    sqlite_bind_string(insert, 2, \"Shield\")",
                        "    sqlite_bind_real(insert, 3, 25.0)",
                        "    let s3 = sqlite_step(insert)",
                        "    sqlite_finalize(insert)",
                        "    let query = sqlite_prepare(db, \"SELECT id, name, price FROM Items ORDER BY id ASC\")",
                        "    let cols = sqlite_column_count(query)",
                        "    int count = 0",
                        "    if not s1 and not s2 and not s3 and cols == 3 and sqlite_step(query)",
                        "        if sqlite_column_int(query, 0) == 101 and sqlite_column_string(query, 1) == \"Sword\" and sqlite_column_real(query, 2) == 15.5",
                        "            count++",
                        "    if sqlite_step(query)",
                        "        if sqlite_column_int(query, 0) == 102 and sqlite_column_string(query, 1) == \"Shield\" and sqlite_column_real(query, 2) == 25.0",
                        "            count++",
                        "    sqlite_finalize(query)",
                        "    sqlite_close(db)",
                        "    return count",
                        "",
                        "let c = compiletime(testFullSQLiteApi())",
                        "init",
                        "    if c == 2",
                        "        testSuccess()");
    }

    @Test
    public void testCompiletimeSQLiteResetPreservesBindings() {
        test().withStdLib()
                .executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "@extern native sqlite_open(string path) returns int",
                        "@extern native sqlite_prepare(int conn, string q) returns int",
                        "@extern native sqlite_step(int stmt) returns boolean",
                        "@extern native sqlite_column_int(int stmt, int idx) returns int",
                        "@extern native sqlite_exec(int conn, string q)",
                        "@extern native sqlite_bind_int(int stmt, int idx, int value)",
                        "@extern native sqlite_bind_string(int stmt, int idx, string value)",
                        "@extern native sqlite_reset(int stmt)",
                        "@extern native sqlite_clear_bindings(int stmt)",
                        "@extern native sqlite_finalize(int stmt)",
                        "@extern native sqlite_close(int conn)",
                        "",
                        "function testResetPreservesBindings() returns int",
                        "    let db = sqlite_open(\":memory:\")",
                        "    sqlite_exec(db, \"CREATE TABLE Items (id INTEGER, name TEXT)\")",
                        "    let insert = sqlite_prepare(db, \"INSERT INTO Items VALUES (?, ?)\")",
                        "    sqlite_bind_int(insert, 1, 101)",
                        "    sqlite_bind_string(insert, 2, \"Sword\")",
                        "    let s1 = sqlite_step(insert)",
                        // reset then step again WITHOUT rebinding: bindings must be preserved,
                        // so the same row (101, Sword) is inserted a second time.
                        "    sqlite_reset(insert)",
                        "    let s2 = sqlite_step(insert)",
                        "    sqlite_finalize(insert)",
                        "    let count = sqlite_prepare(db, \"SELECT COUNT(*) FROM Items WHERE id = 101 AND name = 'Sword'\")",
                        "    int preserved = 0",
                        "    if not s1 and not s2 and sqlite_step(count)",
                        "        preserved = sqlite_column_int(count, 0)",
                        "    sqlite_finalize(count)",
                        // sqlite_clear_bindings clears parameters back to NULL, so the next insert
                        // writes a NULL id that will not match the id = 999 filter.
                        "    let insert2 = sqlite_prepare(db, \"INSERT INTO Items VALUES (?, ?)\")",
                        "    sqlite_bind_int(insert2, 1, 999)",
                        "    sqlite_bind_string(insert2, 2, \"Cleared\")",
                        "    sqlite_clear_bindings(insert2)",
                        "    let s3 = sqlite_step(insert2)",
                        "    sqlite_finalize(insert2)",
                        "    let cleared = sqlite_prepare(db, \"SELECT COUNT(*) FROM Items WHERE id = 999\")",
                        "    int clearedCount = 1",
                        "    if not s3 and sqlite_step(cleared)",
                        "        clearedCount = sqlite_column_int(cleared, 0)",
                        "    sqlite_finalize(cleared)",
                        "    sqlite_close(db)",
                        // expect 2 rows preserved by reset and 0 rows for id 999 after clear_bindings
                        "    if preserved == 2 and clearedCount == 0",
                        "        return 1",
                        "    return 0",
                        "",
                        "let c = compiletime(testResetPreservesBindings())",
                        "init",
                        "    if c == 1",
                        "        testSuccess()");
    }

    @Test
    public void testCompiletimeSQLiteExecMultiStatementAndNulls() {
        test().withStdLib()
                .executeProg(true)
                .runCompiletimeFunctions(true)
                .executeProgOnlyAfterTransforms()
                .lines("package Test",
                        "@extern native sqlite_open(string path) returns int",
                        "@extern native sqlite_prepare(int conn, string q) returns int",
                        "@extern native sqlite_step(int stmt) returns boolean",
                        "@extern native sqlite_column_int(int stmt, int idx) returns int",
                        "@extern native sqlite_column_is_null(int stmt, int idx) returns boolean",
                        "@extern native sqlite_exec(int conn, string q)",
                        "@extern native sqlite_bind_int(int stmt, int idx, int value)",
                        "@extern native sqlite_finalize(int stmt)",
                        "@extern native sqlite_close(int conn)",
                        "",
                        "function testExecMultiAndNulls() returns int",
                        "    let db = sqlite_open(\":memory:\")",
                        // multi-statement exec must create BOTH tables (only the first runs
                        // under a naive Statement.execute)
                        "    sqlite_exec(db, \"CREATE TABLE A (id INTEGER); CREATE TABLE B (id INTEGER, name TEXT)\")",
                        // multi-statement DML: both inserts must run
                        "    sqlite_exec(db, \"INSERT INTO A VALUES (1); INSERT INTO A VALUES (2)\")",
                        "    let ca = sqlite_prepare(db, \"SELECT COUNT(*) FROM A\")",
                        "    int countA = 0",
                        "    if sqlite_step(ca)",
                        "        countA = sqlite_column_int(ca, 0)",
                        "    sqlite_finalize(ca)",
                        // rebind WITHOUT an intervening sqlite_reset must force re-execution,
                        // so both id 3 and id 4 get inserted (4 rows total in A)
                        "    let ins = sqlite_prepare(db, \"INSERT INTO A VALUES (?)\")",
                        "    sqlite_bind_int(ins, 1, 3)",
                        "    let b1 = sqlite_step(ins)",
                        "    sqlite_bind_int(ins, 1, 4)",
                        "    let b2 = sqlite_step(ins)",
                        "    sqlite_finalize(ins)",
                        "    let ca2 = sqlite_prepare(db, \"SELECT COUNT(*) FROM A\")",
                        "    int countA2 = 0",
                        "    if sqlite_step(ca2)",
                        "        countA2 = sqlite_column_int(ca2, 0)",
                        "    sqlite_finalize(ca2)",
                        // NULL detection: a genuine SQL NULL must be distinguishable
                        "    sqlite_exec(db, \"INSERT INTO B VALUES (7, NULL)\")",
                        "    let q = sqlite_prepare(db, \"SELECT id, name FROM B WHERE id = 7\")",
                        "    boolean idNotNull = false",
                        "    boolean nameIsNull = false",
                        "    if not b1 and not b2 and sqlite_step(q)",
                        "        idNotNull = not sqlite_column_is_null(q, 0)",
                        "        nameIsNull = sqlite_column_is_null(q, 1)",
                        "    sqlite_finalize(q)",
                        "    sqlite_close(db)",
                        "    if countA == 2 and countA2 == 4 and idNotNull and nameIsNull",
                        "        return 1",
                        "    return 0",
                        "",
                        "let c = compiletime(testExecMultiAndNulls())",
                        "init",
                        "    if c == 1",
                        "        testSuccess()");
    }

    // The Lua pipeline drops the functions nothing reaches before the compile-time functions run (TreeShaker). What
    // the run executes or evaluates is not reached from main, and has to survive that.

    private TestConfig luaAndJassCompiletime() {
        return test().testLua(true).luaOnly(false).executeProg(true).executeProgOnlyAfterTransforms()
            .runCompiletimeFunctions(true);
    }

    @Test
    public void compiletimeExpressionInAFunctionNothingCallsIsStillEvaluated() {
        luaAndJassCompiletime().lines("package Test",
            "native testSuccess()",
            "function compiletime(int i) returns int",
            "    return i",
            "@compiletime int counter = 0",
            "function bump() returns int",
            "    counter++",
            "    return counter",
            "function neverCalled() returns int",
            "    return compiletime(bump())",
            "init",
            "    if counter == 1",
            "        testSuccess()");
    }

    @Test
    public void compiletimeExpressionInAMethodOfAnUnusedClassIsStillEvaluated() {
        luaAndJassCompiletime().lines("package Test",
            "native testSuccess()",
            "function compiletime(int i) returns int",
            "    return i",
            "@compiletime int counter = 0",
            "function bump() returns int",
            "    counter++",
            "    return counter",
            "class NeverCreated",
            "    function neverCalled() returns int",
            "        return compiletime(bump())",
            "init",
            "    if counter == 1",
            "        testSuccess()");
    }

    @Test
    public void compiletimeExpressionInAFunctionNothingCallsEvaluatesWhatOnlyItCalls() {
        luaAndJassCompiletime().lines("package Test",
            "native testSuccess()",
            "function compiletime(int i) returns int",
            "    return i",
            "@compiletime int state = 0",
            "function deepest() returns int",
            "    state += 40",
            "    return state",
            "function middle() returns int",
            "    return deepest() + 2",
            "function neverCalled() returns int",
            "    return compiletime(middle())",
            "init",
            "    if state == 40",
            "        testSuccess()");
    }

    @Test
    public void compiletimeFunctionRunsTheOverrideNothingNames() {
        luaAndJassCompiletime().lines("package Test",
            "native testSuccess()",
            "abstract class Base",
            "    abstract function value() returns int",
            "class Impl extends Base",
            "    override function value() returns int",
            "        return helper()",
            "function helper() returns int",
            "    return 42",
            "@compiletime int result",
            "@compiletime function fill()",
            "    Base b = new Impl()",
            "    result = b.value()",
            "init",
            "    if result == 42",
            "        testSuccess()");
    }

    @Test
    public void compiletimeFunctionRunsTheTypeClassImplementationOnlyItNames() {
        luaAndJassCompiletime().lines("package Test",
            "native testSuccess()",
            "interface ToIndex<T:>",
            "    function toIndex(T x) returns int",
            "class A",
            "implements ToIndex<A>",
            "    function toIndex(A x) returns int",
            "        return 42",
            "function foo<Q: ToIndex>(Q x) returns int",
            "    return Q.toIndex(x)",
            "@compiletime int result",
            "@compiletime function fill()",
            "    result = foo(new A)",
            "init",
            "    if result == 42",
            "        testSuccess()");
    }
}
