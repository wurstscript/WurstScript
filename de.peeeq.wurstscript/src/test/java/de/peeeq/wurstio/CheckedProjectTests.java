package de.peeeq.wurstio;

import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.gui.WurstGuiCliImpl;
import de.peeeq.wurstscript.validation.GlobalCaches;
import org.eclipse.jdt.annotation.Nullable;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.*;

public class CheckedProjectTests {
    @Test
    public void reuseOnlyMatchingJassAfterEdits() throws IOException {
        Path root = Files.createTempDirectory("Grill emission");
        Path source = root.resolve("Emit.wurst");
        String program = """
            package Emit
            native consume(int i)
            function delta(int i) returns int
                return i + 13
            function offset(int i) returns int
                return i - 29
            init
                consume(delta(50))
                consume(offset(70))
            """;
        for (String flag : List.of("-runcompiletimefunctions", "-opt")) {
            String[] args = {"-noPJass", flag, "-out", root.resolve("result.j").toString(), source.toString()};
            CheckedProject worker = new CheckedProject();
            Files.writeString(source, program);
            Result first = compare(args, worker);
            assertTrue(first.diagnostics.isEmpty(), first.diagnostics.toString());
            assertEquals(worker.jass.reusedFunctions(), 0);
            assertEquals(compare(args, worker), first);
            int all = worker.jass.reusedFunctions();
            assertTrue(all >= 2, "Expected unchanged functions to reuse emitted Jass");
            Files.writeString(source, program.replace("i + 13", "i - 13"));
            assertNotEquals(compare(args, worker).script, first.script);
            assertTrue(worker.jass.reusedFunctions() > 0 && worker.jass.reusedFunctions() < all);
            Files.writeString(source, program.replace("delta(50)", "offset(50)"));
            assertNotEquals(compare(args, worker).script, first.script);
            Files.writeString(source, program.replace("delta", "changed"));
            compare(args, worker);
            assertEquals(worker.jass.reusedFunctions(), 0);
        }
    }

    @Test
    public void compiletimeEditChangesUneditedCaller() throws IOException {
        Path root = Files.createTempDirectory("Grill compiletime");
        Path source = root.resolve("Generated.wurst");
        String program = """
            package Generated
            native consume(int i)
            function compiletime(int i) returns int
                return i
            function generate() returns int
                return 13073
            init
                consume(compiletime(generate()))
            """;
        String[] args = {"-runcompiletimefunctions", "-noPJass", "-out", root.resolve("result.j").toString(), source.toString()};
        CheckedProject worker = new CheckedProject();
        Files.writeString(source, program);
        Result first = compare(args, worker);
        assertTrue(first.script.contains("13073"), first.diagnostics.toString());
        Files.writeString(source, program.replace("13073", "13079"));
        Result changed = compare(args, worker);
        assertTrue(changed.script.contains("13079"), changed.diagnostics.toString());
        assertFalse(changed.script.contains("13073"));
        assertEquals(compare(args, worker), changed);
    }

    @Test
    public void dispatchMatchesFreshTranslationAfterBodyAndDeclarationEdits() throws IOException {
        Path root = Files.createTempDirectory("Grill dispatch");
        Path source = root.resolve("Dispatch.wurst");
        String program = """
            package Dispatch
            native consume(int i)
            interface Reader
                function read() returns int
            class Base implements Reader
                function read() returns int
                    return 17
            class Child extends Base
                override function read() returns int
                    return 42
            init
                Reader reader = new Child()
                consume(reader.read())
            """;
        for (String flag : List.of("-noPJass", "-lua")) {
            String[] args = {flag, "-out", root.resolve("result.j").toString(), source.toString()};
            CheckedProject worker = new CheckedProject();
            Files.writeString(source, program);
            Result first = compare(args, worker);
            assertTrue(first.script.contains("42"), first.diagnostics.toString());
            Files.writeString(source, program.replace("42", "73"));
            assertTrue(compare(args, worker).script.contains("73"));
            Files.writeString(source, program.replace("    override function read() returns int\n        return 42\n", ""));
            assertTrue(compare(args, worker).script.contains("17"));
            Files.writeString(source, program);
            assertEquals(compare(args, worker), first);
        }
    }

    @Test
    public void changingWorkspaceOptionsRechecksUnchangedJass() throws IOException {
        Path root = Files.createTempDirectory("Grill options");
        Path source = root.resolve("blizzard.j");
        Files.writeString(source, "function getFadeFromSeconds takes real seconds returns integer\n"
            + "    return 128 / seconds\nendfunction\n");
        Files.writeString(root.resolve("wurst.build"), "projectName: CheckOptions\n");
        Path options = root.resolve("wurst_run.args");
        Files.writeString(options, "-noPJass\n-legacyJassChecks\n");
        CheckedProject worker = new CheckedProject();
        RunArgs cli = new RunArgs("-workspaceroot", root.toString(), "-out", root.resolve("result.j").toString(),
            source.toString());
        Result legacy = compare(workspaceArgs(root, cli), worker);
        assertTrue(legacy.diagnostics.toString().contains("Warning"));
        Files.writeString(options, "-noPJass\n");
        Result strict = compare(workspaceArgs(root, cli), worker);
        assertTrue(strict.diagnostics.toString().contains("Cannot return"));
        assertNotEquals(strict, legacy);
    }

    private String[] workspaceArgs(Path root, RunArgs cli) {
        var merged = new ArrayList<>(cli.arguments());
        merged.addAll(Main.workspaceCompileArgs(root.toString(), cli));
        return merged.toArray(String[]::new);
    }

    @Test
    public void retainOnlyWarningsFromUnchangedUnits() throws IOException {
        Path root = Files.createTempDirectory("Grill warnings");
        Path project = Files.createDirectory(root.resolve("wurst"));
        Path source = project.resolve("Example.wurst");
        String program = "package Example\nnative consumeExample(int i)\ninit\n    let unused = 42\n";
        Files.writeString(source, program);
        Files.writeString(project.resolve("Other.wurst"), program.replace("Example", "Other"));
        String[] args = {"-noPJass", "-out", root.resolve("result.j").toString(), project.toString()};
        CheckedProject worker = new CheckedProject();
        Result both = compare(args, worker);
        assertEquals(both.diagnostics.size(), 2);
        assertEquals(compare(args, worker), both);
        Files.writeString(source, program + "    consumeExample(unused)\n");
        Result one = compare(args, worker);
        assertEquals(one.diagnostics.size(), 1);
        assertTrue(one.diagnostics.getFirst().contains("Other.wurst"));
        assertEquals(compare(args, worker), one);
        Files.writeString(source, program);
        assertEquals(compare(args, worker), both);
    }

    @Test
    public void repeatedChecksMatchColdCompilations() throws IOException {
        for (String flag : List.of("-noPJass", "-lua")) {
            Path root = Files.createTempDirectory("Grill model ü ");
            Path project = Files.createDirectory(root.resolve("wurst"));
            Path libs = Files.createDirectory(root.resolve("libs"));
            Path dependency = libs.resolve("Values.wurst");
            Path source = project.resolve("Example.wurst");
            Path other = project.resolve("Other.wurst");
            Files.writeString(dependency, "package Values\npublic function amount() returns int\n    return 17\n");
            String program = "package Example\nimport Values\nnative consume(int i)\ninit\n    consume(amount() + 42)\n";
            Files.writeString(source, program);
            String[] args = {flag, "-out", root.resolve("result.j").toString(), "-lib", libs.toString(),
                project.resolve(".").toString(), "-runcompiletimefunctions"};
            CheckedProject worker = new CheckedProject();
            Result first = compare(args, worker);
            assertTrue(first.script.contains("42"));
            assertEquals(compare(args, worker), first);
            Files.writeString(source, program.replace("42", "21"));
            assertNotEquals(compare(args, worker).script, first.script);
            Files.writeString(source, program);
            assertEquals(compare(args, worker), first);
            Files.writeString(dependency, Files.readString(dependency).replace("17", "23"));
            Result changed = compare(args, worker);
            assertNotEquals(changed.script, first.script);
            Path shadow = Files.createDirectory(libs.resolve("z")).resolve("Values.wurst");
            Files.writeString(shadow, Files.readString(dependency).replace("23", "17"));
            assertEquals(compare(args, worker), first);
            Files.delete(shadow);
            assertEquals(compare(args, worker), changed);
            Files.writeString(other, "package Other\nimport Example\ninit\n    int a = missingSymbol\n");
            assertTrue(compare(args, worker).diagnostics.toString().contains("missingSymbol"));
            Files.delete(other);
            assertEquals(compare(args, worker), changed);
            Files.writeString(source, program.replace("42", "missingSymbol"));
            assertTrue(compare(args, worker).diagnostics.toString().contains("missingSymbol"));
            Files.writeString(source, program);
            assertEquals(compare(args, worker), changed);
            Files.writeString(source, program.replace("42)", ")"));
            assertFalse(compare(args, worker).diagnostics.isEmpty());
            Files.writeString(source, program);
            assertEquals(compare(args, worker), changed);
        }
    }

    private record Result(String script, List<String> diagnostics) {}

    private Result compare(String[] args, CheckedProject worker) throws IOException {
        Result warm = compile(args, worker);
        assertEquals(warm, compile(args, null));
        return warm;
    }

    private Result compile(String[] args, @Nullable CheckedProject project) throws IOException {
        var gui = new WurstGuiCliImpl(false);
        try {
            var script = new CompilationProcess(gui, new RunArgs(args), project).doCompilation(null, true);
            if (gui.getErrorCount() > 0 && project != null) {
                project.discard();
            }
            return new Result(String.valueOf(script), gui.getErrorsAndWarnings().stream()
                .map(Object::toString).sorted().toList());
        } finally {
            GlobalCaches.clearAll();
        }
    }
}
