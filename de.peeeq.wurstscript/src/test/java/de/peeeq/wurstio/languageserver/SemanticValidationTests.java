package de.peeeq.wurstio.languageserver;

import de.peeeq.wurstscript.ast.WPackage;
import de.peeeq.wurstscript.validation.WurstValidator;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class SemanticValidationTests {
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
