package de.peeeq.wurstio.languageserver;

import de.peeeq.wurstscript.ast.Element;
import de.peeeq.wurstscript.ast.ExprFunctionCall;
import de.peeeq.wurstscript.ast.WPackage;
import de.peeeq.wurstscript.types.WurstTypeInt;
import de.peeeq.wurstscript.types.WurstTypeString;
import de.peeeq.wurstscript.validation.WurstValidator;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;

public class SemanticValidationTests {
    @Test
    public void callsShareDeclarationSignaturesButInferTheirOwnTypes() throws IOException {
        Path root = Files.createTempDirectory("wurst-signatures");
        Path file = Files.createDirectory(root.resolve("wurst")).resolve("Calls.wurst");
        Files.writeString(file, """
            package Calls
            import NoWurst
            function consume(int x)
            function identity<T:>(T x) returns T
                return x
            public function run(int i, string s)
                consume(i)
                consume(i)
                identity(i)
                identity(s)
            """);
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        manager.buildProject();
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        List<ExprFunctionCall> calls = new ArrayList<>();
        manager.getCompilationUnit(WFile.create(file)).accept(new Element.DefaultVisitor() {
            @Override
            public void visit(ExprFunctionCall call) {
                calls.add(call);
            }
        });
        assertEquals(calls.size(), 4);
        assertTrue(calls.get(2).attrTyp() instanceof WurstTypeInt);
        assertTrue(calls.get(3).attrTyp() instanceof WurstTypeString);
        assertSame(calls.get(0).attrFunctionSignature(), calls.get(1).attrFunctionSignature());
    }

    @Test
    public void namePreservationDoesNotTypecheckUnrelatedGlobals() throws IOException {
        Path root = Files.createTempDirectory("wurst-preservation");
        Path file = Files.createDirectory(root.resolve("wurst")).resolve("Globals.wurst");
        Files.writeString(file, "package Globals\nimport NoWurst\nMissingType value\n");
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        manager.loadProject();
        var unit = manager.getCompilationUnit(WFile.create(file));
        assertEquals(unit.getErrorHandler().getErrorCount(), 0);
        new WurstValidator(manager.getModel()).prepareNamePreservation();
        assertEquals(unit.getErrorHandler().getErrorCount(), 0, "no variable event needs a global name index");
        manager.checkProject();
        assertTrue(manager.hasErrors());
        assertTrue(manager.getFirstErrorDescription().contains("MissingType"), manager.getFirstErrorDescription());
    }

    @Test
    public void wideStatementListsKeepRepeatedReadsInSourceOrder() throws IOException {
        Path root = Files.createTempDirectory("wurst-read-list");
        Path file = Files.createDirectory(root.resolve("wurst")).resolve("Reads.wurst");
        String statements = "    consume(a, b)\n    consume(b, b)\n";
        Files.writeString(file, "package Reads\nimport NoWurst\nnative consume(int a, int b)\n"
            + "public function run(int a, int b)\n" + statements.repeat(256));
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        manager.buildProject();
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        WPackage p = manager.getCompilationUnit(WFile.create(file)).getPackages().get(0);
        List<String> reads = new ArrayList<>();
        p.attrReadVariables().forEach(def -> reads.add(def.getName()));
        assertEquals(String.join("", reads), "abbb".repeat(256));
    }
}
