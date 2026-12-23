package de.peeeq.wurstio;

import de.peeeq.wurstio.languageserver.BodyOnlyEdit;
import de.peeeq.wurstio.utils.FileReading;
import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.ast.CompilationUnit;
import de.peeeq.wurstscript.ast.WurstModel;
import de.peeeq.wurstscript.attributes.CompileError;
import de.peeeq.wurstscript.gui.WurstGui;
import de.peeeq.wurstscript.gui.WurstGuiCliImpl;
import de.peeeq.wurstscript.translation.imtojass.IncrementalJass;
import de.peeeq.wurstscript.translation.imtranslation.ImTranslator;
import org.eclipse.jdt.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.util.*;

/** One serial Grill worker. Never retain a compiler, IM or compile-time result. */
final class CheckedProject {
    private static final class Source {
        final byte[] bytes;
        final CompilationUnit unit;

        Source(byte[] bytes, CompilationUnit unit) {
            this.bytes = bytes;
            this.unit = unit;
        }
    }

    private final Map<String, Source> sources = new LinkedHashMap<>();
    final ImTranslator.MethodImplementations implementations = new ImTranslator.MethodImplementations();
    final IncrementalJass jass = new IncrementalJass();
    private List<String> arguments = List.of();
    private List<String> roots = List.of();
    private Map<String, String> libraries = Map.of();
    private @Nullable WurstModel checked;
    private List<CompileError> warnings = List.of();
    private final Map<String, CompilationUnit> edited = new LinkedHashMap<>();

    void discard() {
        checked = null;
        implementations.clear();
        jass.clear();
        arguments = List.of();
        roots = List.of();
        libraries = Map.of();
        sources.clear();
        edited.clear();
        warnings = List.of();
    }

    CompilationUnit parse(WurstCompilerJassImpl compiler, File file) throws IOException {
        byte[] bytes = Files.readAllBytes(file.toPath());
        String path = file.getAbsolutePath();
        try (Reader reader = FileReading.getFileReader(file, bytes)) {
            CompilationUnit unit = compiler.parse(path, reader);
            // CLI project units have no CuInfo filename. Record the input here without changing
            // the merge order, which the ordinary compiler derives from CuInfo.
            sources.put(path, new Source(bytes, unit));
            return unit;
        }
    }

    @Nullable WurstModel load(WurstCompilerJassImpl compiler, RunArgs args) {
        // The worker command line is fixed, but Main merges workspace options again on each request.
        List<String> effectiveArgs = args.arguments();
        List<String> inputs = compiler.collectInputs().stream().map(File::getAbsolutePath).toList();
        compiler.useCheckedProject(this);
        edited.clear();
        WurstModel previous = checked;
        if (previous != null && arguments.equals(effectiveArgs) && roots.equals(inputs) && sameLibraries(compiler, args)
                && refresh(previous, args)) {
            return previous;
        }
        discard();
        arguments = effectiveArgs;
        roots = inputs;
        WurstModel model = compiler.parseInputs();
        libraries = compiler.libraryPaths();
        return model;
    }

    private boolean sameLibraries(WurstCompilerJassImpl compiler, RunArgs args) {
        if (libraries.isEmpty()) {
            return true;
        }
        // An added file can shadow a previously imported package even if no loaded file changed.
        if (args.getAdditionalLibDirs().stream().anyMatch(dir -> !dir.isDirectory())) {
            return false;
        }
        compiler.getLibs();
        return libraries.equals(compiler.libraryPaths());
    }

    private boolean refresh(WurstModel model, RunArgs args) {
        // Compare content, not modification times. Only project body edits can keep the import
        // graph and declaration identities. The CLI still owns file and library discovery.
        Set<String> direct = new HashSet<>(roots);
        if (sources.size() != model.size()) {
            return false;
        }
        boolean common = false;
        for (var entry : sources.entrySet()) {
            String path = entry.getKey();
            File file = new File(path);
            common |= file.getName().endsWith("common.j");
            try {
                byte[] bytes = Files.readAllBytes(file.toPath());
                if (Arrays.equals(bytes, entry.getValue().bytes)) {
                    continue;
                }
                CompilationUnit unit = entry.getValue().unit;
                if (!direct.contains(path) || !path.endsWith(".wurst")) {
                    return false;
                }
                // Failed speculative parses must not publish diagnostics twice. The full load
                // below reports them in the usual order if this edit cannot be applied.
                var probe = new WurstGuiCliImpl(args.isCompactOutput());
                var parser = new WurstCompilerJassImpl(null, probe, null, args);
                parser.setHasCommonJ(common);
                try (Reader reader = FileReading.getFileReader(file, bytes)) {
                    var fresh = parser.parse(path, reader);
                    if (!probe.getErrorsAndWarnings().isEmpty() || !BodyOnlyEdit.applies(unit, fresh)) {
                        return false;
                    }
                    BodyOnlyEdit.apply(unit, fresh);
                }
                unit.clearAttributes();
                edited.put(path, unit);
                entry.setValue(new Source(bytes, unit));
            } catch (IOException | CompileError cannotRefresh) {
                // Let the regular input path diagnose unreadable or malformed files.
                return false;
            }
        }
        if (!edited.isEmpty()) {
            model.clearAttributesLocal();
        }
        return true;
    }

    void check(WurstCompilerJassImpl compiler, WurstModel model, WurstGui gui, TimeTaker timer) {
        if (checked == null) {
            timer.measure("Typecheck program", () -> compiler.checkProg(model));
        } else {
            for (var warning : warnings) {
                if (!edited.containsKey(warning.getSource().getFile())) {
                    gui.sendBuildDiagnostic(warning);
                }
            }
            if (edited.isEmpty()) {
                timer.measure("Reuse checked model", () -> compiler.adoptCheckedModel(model));
            } else {
                timer.measure("Check edited bodies", () -> compiler.checkProg(model, edited.values()));
            }
        }
        if (gui.getErrorCount() == 0) {
            checked = model;
            warnings = List.copyOf(gui.getWarningList());
        }
    }
}
