package de.peeeq.wurstio.languageserver;

import de.peeeq.wurstio.WurstCompilerJassImpl;
import de.peeeq.wurstio.languageserver.requests.BuildMap;
import de.peeeq.wurstio.languageserver.requests.CleanProject;
import de.peeeq.wurstio.languageserver.requests.MapRequest;
import de.peeeq.wurstio.languageserver.requests.RequestFailedException;
import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.attributes.CompileError;
import de.peeeq.wurstscript.gui.WurstGui;
import de.peeeq.wurstscript.gui.WurstGuiLogger;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.wurstscript.projectconfig.WurstProjectConfigData;
import org.testng.annotations.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.testng.Assert.*;

public class LegacyJassModelTests {
    private static final String SOURCE = """
        package Example
        import NoWurst
        public function value() returns int
            return 1
        """;

    private static Path project(String patch) throws IOException {
        Path root = Files.createTempDirectory("legacyJass");
        setPatch(root, patch);
        Files.writeString(Files.createDirectory(root.resolve("wurst")).resolve("Example.wurst"), SOURCE);
        Path build = Files.createDirectory(root.resolve("_build"));
        Files.writeString(build.resolve("common.j"), "type trigger extends handle\ntype event extends handle\n");
        // Pre-1.24 Blizzard.j returns a trigger from a function declared to return event.
        Files.writeString(build.resolve("blizzard.j"), """
            function legacy takes trigger t returns event
                return t
            endfunction
            """);
        return root;
    }

    private static void setPatch(Path root, String patch) throws IOException {
        Files.writeString(root.resolve("wurst.build"), "projectName: Legacy\nwc3Patch: " + patch + "\n");
    }

    private static void edit(ModelManagerImpl manager, String value) {
        WFile file = WFile.create(manager.getProjectPath().toPath().resolve("wurst/Example.wurst"));
        manager.reconcile(manager.syncCompilationUnitContent(file, SOURCE.replace("return 1", "return " + value)));
    }

    @Test
    public void legacyCoreDoesNotHideWurstErrorsOrPoisonStrictBuilds() throws IOException {
        Path root = project("v1.23a");
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        manager.buildProject();
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        assertTrue(manager.isFullyChecked(manager.getModel()));

        // A caller which explicitly needs strict checks cannot adopt the editor's legacy result.
        WurstGui gui = new WurstGuiLogger();
        RunArgs strict = RunArgs.defaults();
        MapRequest.checkModel(manager, new WurstCompilerJassImpl(root.toFile(), gui, null, strict), manager.getModel(), strict);
        assertTrue(gui.getErrorList().toString().contains("Cannot return trigger"), gui.getErrorList().toString());

        edit(manager, "true");
        assertTrue(manager.getFirstErrorDescription().contains("Cannot return boolean"), manager.getFirstErrorDescription());
        assertThrows(RequestFailedException.class, () -> build(root, manager));
        edit(manager, "2");
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        build(root, manager);
    }

    @Test
    public void abortedRecheckCannotRelabelALegacyCheckAsStrict() throws IOException {
        Path root = project("v1.23a");
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        manager.buildProject();
        assertTrue(manager.isFullyChecked(manager.getModel()));
        setPatch(root, "v1.26a");
        WurstGui gui = new WurstGuiLogger();
        gui.sendError(new CompileError(manager.getModel().get(0), "import failure"));
        manager.checkProject(gui);
        assertFalse(manager.isFullyChecked(manager.getModel()));
        manager.checkProject();
        assertTrue(manager.getFirstErrorDescription().contains("Cannot return trigger"), manager.getFirstErrorDescription());
    }

    @Test
    public void incrementalJassEditsStillCheckNamesUnderLegacyRules() throws IOException {
        Path root = project("v1.23a");
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        manager.buildProject();
        WFile file = WFile.create(root.resolve("wurst/Extra.j"));
        String source = "function extra takes nothing returns integer\n    return 1.5\nendfunction\n";
        manager.reconcile(manager.syncCompilationUnitContent(file, source));
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        manager.reconcile(manager.syncCompilationUnitContent(file, source.replace("1.5", "missing()")));
        assertTrue(manager.getFirstErrorDescription().contains("missing"), manager.getFirstErrorDescription());
        manager.reconcile(manager.syncCompilationUnitContent(file, source));
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
    }

    @Test
    public void cleanAfterInstallingTheTargetCoreClearsStaleDiagnostics() throws IOException {
        Path root = project("v1.26a");
        Path blizzard = root.resolve("_build/blizzard.j");
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        List<PublishDiagnosticsParams> reports = new ArrayList<>();
        manager.onCompilationResult(reports::add);
        manager.buildProject();
        assertTrue(manager.getFirstErrorDescription().contains("Cannot return trigger"), manager.getFirstErrorDescription());

        // Installing the matching core fixes the return type. There is no new warning to replace the old error.
        Files.writeString(blizzard, Files.readString(blizzard).replace("return t\n", "return null\n"));
        reports.clear();
        new CleanProject().execute(manager);
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        assertTrue(reports.stream().anyMatch(report -> WFile.create(report.getUri()).equals(WFile.create(blizzard))
            && report.getDiagnostics().isEmpty()), reports.toString());
        build(root, manager);
    }

    @Test
    public void changingTargetRechecksUneditedCoreAndBuildGate() throws IOException {
        Path root = project("v1.24a");
        ModelManagerImpl manager = new ModelManagerImpl(root.toFile(), new BufferManager());
        manager.buildProject();
        assertTrue(manager.getFirstErrorDescription().contains("Cannot return trigger"), manager.getFirstErrorDescription());
        setPatch(root, "v1.23a");
        build(root, manager);
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        setPatch(root, "v1.26a");
        edit(manager, "2");
        assertTrue(manager.getFirstErrorDescription().contains("Cannot return trigger"), manager.getFirstErrorDescription());
        setPatch(root, "v1.23a");
        edit(manager, "3");
        assertFalse(manager.hasErrors(), manager.getFirstErrorDescription());
        Files.delete(root.resolve("wurst.build"));
        manager.refreshValidationSettings();
        assertTrue(manager.getFirstErrorDescription().contains("Cannot return trigger"), manager.getFirstErrorDescription());
    }

    // Exercise BuildMap's diagnostics gate and model handoff without map I/O or game discovery.
    private static void build(Path root, ModelManagerImpl manager) throws IOException {
        new BuildMap(null, WFile.create(root), Optional.empty(), Optional.empty(), List.of()) {
            @Override
            protected WurstGui createGui(ModelManager modelManager, String title) {
                return new WurstGuiLogger();
            }

            @Override
            protected File executeBuildMapPipeline(ModelManager modelManager, WurstGui gui, WurstProjectConfigData config) {
                WurstCompilerJassImpl compiler = new WurstCompilerJassImpl(root.toFile(), gui, null, runArgs);
                MapRequest.checkModel(modelManager, compiler, modelManager.getModel(), runArgs);
                assertEquals(gui.getErrorCount(), 0, gui.getErrorList().toString());
                return root.toFile();
            }
        }.execute(manager);
    }
}
