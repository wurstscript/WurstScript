package de.peeeq.wurstio.languageserver.requests;

import org.wurstscript.projectconfig.WurstProjectConfigData;
import org.wurstscript.projectconfig.WurstProjectConfigReader;
import de.peeeq.wurstio.languageserver.ModelManager;
import de.peeeq.wurstio.languageserver.WFile;
import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.WLogger;
import de.peeeq.wurstscript.attributes.CompileError;
import de.peeeq.wurstscript.gui.WurstGui;
import org.eclipse.lsp4j.MessageType;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;

import static de.peeeq.wurstio.languageserver.ProjectConfigBuilder.FILE_NAME;

/**
 * CLI entry point for build-map that reuses the same backend map pipeline as the language server.
 */
public class CliBuildMap extends MapRequest {
    private final WurstGui gui;

    public CliBuildMap(WFile workspaceRoot, Optional<File> map, List<String> compileArgs, Optional<String> wc3Path, WurstGui gui) {
        super(null, map, compileArgs, workspaceRoot, wc3Path, Optional.empty());
        this.gui = gui;
    }

    @Override
    public Object execute(ModelManager modelManager) throws IOException {
        if (modelManager.hasErrors()) {
            throw errorsInTheModel(modelManager.getFirstErrorDescription());
        }

        WurstProjectConfigData projectConfig = WurstProjectConfigReader.load(workspaceRoot.getFile().toPath().resolve(FILE_NAME));
        if (projectConfig == null) {
            throw new RequestFailedException(MessageType.Error, FILE_NAME + " file doesn't exist or is invalid. " +
                "Please install your project using grill or the wurst setup tool.");
        }

        WLogger.info("cli buildMap " + map + " " + compileArgs);
        try {
            File targetMapFile = executeBuildMapPipeline(modelManager, gui, projectConfig);
            return targetMapFile.getAbsolutePath();
        } catch (ModelHasErrors e) {
            throw errorsInTheModel(e.getMessage());
        } catch (CompileError e) {
            WLogger.info(e);
            throw new RequestFailedException(MessageType.Error, "A compilation error occurred when building the map:\n" + e);
        } catch (Exception e) {
            WLogger.warning("Exception occurred", e);
            throw new RequestFailedException(MessageType.Error, "An exception was thrown when building the map:\n" + e);
        } finally {
            if (gui.getErrorCount() == 0) {
                gui.sendFinished();
            }
        }
    }

    /**
     * The CLI loads the project and does not check it (see {@link ModelManager#loadProject()}): it is checked here,
     * with the map script it is compiled with, and the compilation takes the check over. So the check reports to the
     * gui of the compilation, whose warnings Main prints. A compilation with the legacy Jass type checks checks the
     * model again and reports what it finds itself.
     * <p>
     * The warnings of the parser are reported to the gui too, after the check, which parses the libraries the project
     * imports: no check reports them, as the files were parsed into the model, and the language server shows them as
     * the diagnostics of the files instead.
     */
    @Override
    protected void checkModelWithMapScript(ModelManager modelManager, WurstGui gui, RunArgs runArgs) {
        if (!modelManager.isFullyChecked(modelManager.getModel())) {
            if (checksLikeTheModelManager(modelManager, runArgs)) {
                modelManager.checkProject(gui);
            } else {
                // A strict precheck rejects the shipped pre-1.24 Blizzard.j before the legacy
                // compiler can validate it. Load imports here and leave validation to compileMap.
                modelManager.resolveImports(gui);
            }
        }
        if (modelManager.hasErrors()) {
            throw new ModelHasErrors(modelManager);
        }
        for (CompileError warning : modelManager.getParseWarnings()) {
            gui.sendError(warning);
        }
    }

    /** The check found errors; the build fails with the message it always had for errors in the model. */
    private static final class ModelHasErrors extends RuntimeException {
        private ModelHasErrors(ModelManager modelManager) {
            super(modelManager.getFirstErrorDescription());
        }
    }

    private static RequestFailedException errorsInTheModel(String firstError) {
        return new RequestFailedException(MessageType.Error, "Fix errors in your code before building a release.\n" + firstError);
    }

    @Override
    protected File ensureWritableBuildOutput(File targetFile, boolean isFinalWrite) {
        if (!targetFile.exists()) {
            return targetFile;
        }
        try (FileChannel ignored = FileChannel.open(targetFile.toPath(), StandardOpenOption.WRITE)) {
            return targetFile;
        } catch (IOException e) {
            throw new RequestFailedException(MessageType.Warning,
                "The output map file is in use and cannot be replaced: " + targetFile.getAbsolutePath());
        }
    }
}
