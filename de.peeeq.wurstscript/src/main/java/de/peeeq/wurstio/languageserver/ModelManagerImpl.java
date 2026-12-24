package de.peeeq.wurstio.languageserver;

import com.google.common.collect.*;
import de.peeeq.wurstio.ModelChangedException;
import de.peeeq.wurstio.WurstCompilerJassImpl;
import de.peeeq.wurstio.utils.FileUtils;
import de.peeeq.wurstscript.RunArgs;
import de.peeeq.wurstscript.SyntacticSugar;
import de.peeeq.wurstscript.WLogger;
import de.peeeq.wurstscript.ast.*;
import de.peeeq.wurstscript.attributes.CofigOverridePackages;
import de.peeeq.wurstscript.attributes.CompileError;
import de.peeeq.wurstscript.attributes.names.FuncLink;
import de.peeeq.wurstscript.attributes.names.NameLink;
import de.peeeq.wurstscript.gui.WurstGui;
import de.peeeq.wurstscript.gui.WurstGuiLogger;
import de.peeeq.wurstscript.translation.imtranslation.IncrementalImTranslation;
import de.peeeq.wurstscript.utils.Utils;
import de.peeeq.wurstscript.validation.GlobalCaches;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.lsp4j.PublishDiagnosticsParams;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * keeps a version of the model which is always the most recent one
 */
public class ModelManagerImpl implements ModelManager {

    @Override
    public void reportBuildDiagnostics(List<CompileError> diagnostics) {
        Set<WFile> affected = new LinkedHashSet<>(buildDiagnostics.keySet());
        buildDiagnostics.clear();
        for (CompileError diagnostic : diagnostics) {
            WFile file = WFile.create(diagnostic.getSource().getFile());
            buildDiagnostics.computeIfAbsent(file, ignored -> new ArrayList<>()).add(diagnostic);
            affected.add(file);
        }
        for (WFile file : affected) {
            List<CompileError> combined = new ArrayList<>(otherErrors.getOrDefault(file,
                parseErrors.getOrDefault(file, Collections.emptyList())));
            combined.addAll(buildDiagnostics.getOrDefault(file, Collections.emptyList()));
            PublishDiagnosticsParams params = Convert.createDiagnostics("", file, combined);
            // A build checks the code again (a copy of the model, or the model with the map script swapped in), so
            // its diagnostics repeat the ones the editor shows: the file lists each diagnostic once.
            params.setDiagnostics(new ArrayList<>(new LinkedHashSet<>(params.getDiagnostics())));
            publish(params);
        }
    }

    private final BufferManager bufferManager;
    private final IncrementalImTranslation incrementalImTranslation = new IncrementalImTranslation();

    @Override
    public IncrementalImTranslation incrementalImTranslation() {
        return incrementalImTranslation;
    }
    private volatile @Nullable WurstModel model;
    private final File projectPath;
    private boolean legacyJassTypeChecks;
    // dependency project folders discovered in _build/dependencies
    private final Set<File> dependencies = Sets.newLinkedHashSet();
    private final List<Consumer<PublishDiagnosticsParams>> onCompilationResultListeners = new ArrayList<>();
    // compile errors for each file
    private final Map<WFile, List<CompileError>> parseErrors = new LinkedHashMap<>();
    // other errors for each file
    private final Map<WFile, List<CompileError>> otherErrors = new LinkedHashMap<>();
    // Map-build diagnostics must not change the editor model's typecheck/error state.
    private final Map<WFile, List<CompileError>> buildDiagnostics = new LinkedHashMap<>();

    // hashcode for each compilation unit content as string
    private final Map<WFile, Integer> fileHashcodes = new HashMap<>();

    // file for each compilation unit; also read by lookups from other threads
    private final Map<CompilationUnit, WFile> compilationunitFile = Collections.synchronizedMap(new WeakHashMap<>());

    // Guards the compilation unit list of the model: the language worker adds, replaces, removes and purges
    // units while other threads look them up (getCompilationUnit). Every change to that list is made here,
    // under this lock, and the lock is held only around the list operations.
    private final Object modelLock = new Object();

    // The compilation units which were added, replaced or invalidated, or whose check was planned, and which
    // no check has validated since. A check which stops before validation (an import which does not resolve)
    // leaves its units here, so the next check takes them along. Guarded by modelLock.
    private final Set<CompilationUnit> uncheckedUnits = Collections.newSetFromMap(new IdentityHashMap<>());

    // The units which an edit of nothing but bodies replaced in place (BodyOnlyEdit) and which nothing invalidated
    // since, checked or not: the other units were not invalidated, and their attributes point into these units'
    // module instantiations, so a check of such a unit keeps the instantiations, and a change of such a unit does
    // not affect what depends on it. Guarded by modelLock.
    private final Set<CompilationUnit> bodyEdited = Collections.newSetFromMap(new IdentityHashMap<>());

    public ModelManagerImpl(File projectPath, BufferManager bufferManager) {
        this.projectPath = projectPath;
        this.bufferManager = bufferManager;
    }

    private WurstModel newModel(CompilationUnit cu, WurstGui gui) {
        try {
            CompilationUnit commonJ = compileFromJar(gui, "common.j");
            CompilationUnit blizzardJ = compileFromJar(gui, "blizzard.j");
            return Ast.WurstModel(blizzardJ, commonJ, cu);
        } catch (IOException e) {
            WLogger.severe(e);
            return Ast.WurstModel(cu);
        }
    }

    @Override
    public Changes removeCompilationUnit(WFile resource) {
        WurstModel model2 = model;
        List<CompilationUnit> toRemove = new ArrayList<>();
        boolean jassNamesRemoved = false;
        if (model2 != null) {
            for (CompilationUnit compilationUnit : model2) {
                if (wFile(compilationUnit).equals(resource)) {
                    toRemove.add(compilationUnit);
                }
            }
            GlobalCaches.clearLookupCacheFor(toRemove);
            toRemove.forEach(SyntacticSugar::restoreDirectFieldIterations);
            Set<String> removedPackages = toRemove.stream()
                .flatMap(cu -> cu.getPackages().stream())
                .map(WPackage::getName)
                .collect(Collectors.toSet());
            jassNamesRemoved = toRemove.stream().anyMatch(ModelManagerImpl::declaresJassNames);
            if (!toRemove.isEmpty()) {
                Set<CompilationUnit> dependents =
                    calculateCUsToUpdate(Collections.emptyList(), removedPackages, jassNamesRemoved, model2);
                dependents.removeAll(toRemove);
                // what used the removed units resolves its names again, as after a replacement: a check of the
                // whole model before the reconciliation must not find the bindings into the removed units
                clearCompilationUnits(dependents);
                synchronized (modelLock) {
                    model2.removeAll(toRemove);
                    uncheckedUnits.removeAll(toRemove);
                    uncheckedUnits.addAll(dependents);
                    bodyEdited.removeAll(toRemove);
                }
            }
        }

        // Always clear state and diagnostics for removed files.
        clearFileState(resource);
        reportErrors("remove cu ", resource, Collections.emptyList());

        toRemove.forEach(compilationunitFile::remove);

        return new Changes(
            java.util.Collections.singletonList(resource),
            toRemove.stream()
                .flatMap(cu -> cu.getPackages().stream())
                .map(WPackage::getName)
                .collect(Collectors.toList()),
            jassNamesRemoved
        );
    }

    @Override
    public void clean() {
        incrementalImTranslation.clear();
        fileHashcodes.clear();
        parseErrors.clear();
        model = null;
        synchronized (modelLock) {
            uncheckedUnits.clear();
            bodyEdited.clear();
        }
        dependencies.clear();
        WLogger.info("Clean done.");
    }

    /**
     * reads the whole directory, which leaves every unit unchecked
     */
    @Override
    public void loadProject() {
        try {
            readDependencies();

            if (!projectPath.exists()) {
                throw new RuntimeException("Folder " + projectPath + " does not exist!");
            }

            File wurstFolder = new File(projectPath, "wurst");
            if (!wurstFolder.exists()) {
                System.err.println("No wurst folder found, using complete directory instead.");
                wurstFolder = projectPath;
            }
            List<WFile> files = new ArrayList<>();
            collectLoadedSources(wurstFolder, files);
            loadRoots = new HashMap<>();
            try {
                parseProjectFilesAhead(files);
                for (WFile file : files) {
                    processWurstFile(file);
                }
            } finally {
                finishLoad();
            }
        } catch (Exception e) {
            WLogger.severe(e);
            throw new ModelManagerException(e);
        }
    }

    @Override
    public boolean usesLegacyJassTypeChecks() {
        return legacyJassTypeChecks;
    }

    private boolean projectUsesLegacyJass() {
        return WurstBuildConfig.fromBuildFile(projectPath.toPath().resolve(ProjectConfigBuilder.FILE_NAME)).isPre124();
    }

    @Override
    public void refreshValidationSettings() {
        // A client may only watch source files, so a change to wurst.build need not have triggered an edit.
        if (legacyJassTypeChecks != projectUsesLegacyJass()) {
            checkProject();
        }
    }

    @Override
    public void checkProject(WurstGui gui) {
        try {
            boolean legacy = projectUsesLegacyJass();
            if (legacy != legacyJassTypeChecks) {
                // Import errors can stop a full check before validation starts. Never relabel a previous check.
                synchronized (modelLock) {
                    if (model != null) {
                        uncheckedUnits.addAll(model);
                    }
                    legacyJassTypeChecks = legacy;
                }
            }
            resolveImports(gui);

            doTypeCheck(gui);
        } catch (Exception e) {
            WLogger.severe(e);
            throw new ModelManagerException(e);
        }
    }

    private static boolean isLoadedSource(File f) {
        return f.getName().endsWith(".wurst") || f.getName().endsWith(".jurst") || f.getName().endsWith(".j");
    }

    // ---------------------------------------------------------------- parsing ahead

    /**
     * The files of a project and of its libraries are parsed by several threads before the load asks for them. Parsing
     * is the part of a load which depends on nothing but the text of one file, so it is the only part which moves: the
     * load stays the sequential walk it was (the files are added to the model in the same order, the imports are
     * resolved depth first as before). Within one load we reuse a disk read while the file's metadata is unchanged.
     * If the file changes or an editor buffer supersedes it, compare the new text with the parsed text character
     * by character. Different texts can have the same hash.
     * <p>
     * The number of threads is {@code -Dwurst.parseThreads=n}, by default the number of processors up to 8; 1 parses
     * nothing ahead.
     */
    private record ParsedAhead(String contents, CompilationUnit cu, WurstGui gui) {
    }

    private int parseThreads = Integer.getInteger("wurst.parseThreads",
        Math.min(8, Runtime.getRuntime().availableProcessors()));
    private final Map<WFile, ParsedAhead> aheadParses = new HashMap<>();
    private final Map<WFile, DiskSource> aheadSources = new HashMap<>();
    private @Nullable Map<File, WFile> loadRoots;
    private int parsesTakenAhead = 0;

    private void finishLoad() {
        aheadParses.clear();
        aheadSources.clear();
        loadRoots = null;
    }

    // Only shared between the two stages of a single load. A changed or replaced file needs
    // a fresh read, and a buffer opened during parsing always takes precedence over disk.
    private record DiskSource(BasicFileAttributes attributes, String text) {
        boolean matches(BasicFileAttributes current) {
            return attributes.lastModifiedTime().equals(current.lastModifiedTime())
                && attributes.size() == current.size()
                && Objects.equals(attributes.fileKey(), current.fileKey());
        }
    }

    private String readAhead(WFile file) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(file.getPath(), BasicFileAttributes.class);
        String text = readSource(file);
        aheadSources.put(file, new DiskSource(attributes, text));
        return text;
    }

    private String diskContents(WFile file) throws IOException {
        DiskSource source = aheadSources.remove(file);
        if (source != null && source.matches(Files.readAttributes(file.getPath(), BasicFileAttributes.class))) {
            return source.text();
        }
        return readSource(file);
    }

    String readSource(WFile file) throws IOException {
        return new String(Files.readAllBytes(file.getPath()), UTF_8);
    }

    /** 1 parses every file when the load comes to it, as a load did before files were parsed ahead. */
    public void setParseThreads(int threads) {
        this.parseThreads = Math.max(1, threads);
    }

    /** How many files the loads took the parse of from a parse made ahead, for the tests. */
    int parsesTakenAhead() {
        return parsesTakenAhead;
    }

    /** How many parses made ahead no load has taken (or dropped) yet, for the tests. */
    int pendingAheadParses() {
        return aheadParses.size();
    }

    private ParsedAhead parse(WFile file, String contents) {
        WurstGui gui = new WurstGuiLogger();
        WurstCompilerJassImpl comp = getCompiler(gui);
        CompilationUnit cu = comp.parse(file.toString(), new StringReader(contents));
        return new ParsedAhead(contents, cu, gui);
    }

    /**
     * Parses the sources by {@link #parseThreads} threads and keeps the results for the load. A source which the load
     * would not parse again (the model has this text of the file already) is left out.
     * A parse which fails fails the load, as it would when the load came to the file.
     */
    void parseAhead(Map<WFile, String> sources) {
        if (parseThreads <= 1) {
            return;
        }
        List<Map.Entry<WFile, String>> todo = new ArrayList<>();
        for (Map.Entry<WFile, String> source : sources.entrySet()) {
            Integer known = fileHashcodes.get(source.getKey());
            if (known == null || known != contentHash(source.getValue())) {
                todo.add(source);
            }
        }
        int threads = Math.min(parseThreads, todo.size());
        if (threads <= 1) {
            for (Map.Entry<WFile, String> source : todo) {
                aheadParses.put(source.getKey(), parse(source.getKey(), source.getValue()));
            }
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "wurst-parse");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<ParsedAhead>> parses = new ArrayList<>(todo.size());
            for (Map.Entry<WFile, String> source : todo) {
                parses.add(pool.submit(() -> parse(source.getKey(), source.getValue())));
            }
            for (int i = 0; i < todo.size(); i++) {
                aheadParses.put(todo.get(i).getKey(), parses.get(i).get());
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new ModelManagerException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelManagerException(e);
        } finally {
            pool.shutdownNow();
        }
    }

    private void collectLoadedSources(File dir, List<WFile> out) {
        for (File f : getFiles(dir)) {
            if (f.isDirectory()) {
                collectLoadedSources(f, out);
            } else if (isLoadedSource(f)) {
                out.add(WFile.create(f));
            }
        }
    }

    /** The files of the project folder, in the order the load reads them. */
    private void parseProjectFilesAhead(List<WFile> files) {
        if (parseThreads <= 1) {
            return;
        }
        Map<WFile, String> sources = new LinkedHashMap<>();
        for (WFile file : files) {
            try {
                sources.put(file, bufferManager.getTextDocumentVersion(file) >= 0
                    ? bufferManager.getBuffer(file) : readAhead(file));
            } catch (IOException e) {
                // the load reads the file again, and reports what it finds
                WLogger.debug("not parsing " + file + " ahead: " + e);
            }
        }
        parseAhead(sources);
    }

    /**
     * The libraries which the imports of the model need, level by level: the files of the packages which the model
     * imports and does not have, then the files which those import. This is the closure the depth first resolution of
     * the imports loads, found without loading anything. A package which a file provides besides the one it is named
     * after is known only once the file is parsed, so a library may be parsed ahead which the resolution does not load;
     * that is dropped with the others when the load is done.
     */
    private void parseLibrariesAhead(WurstCompilerJassImpl comp, WurstModel m) {
        if (parseThreads <= 1) {
            return;
        }
        Set<String> known = new HashSet<>();
        List<String> wanted = new ArrayList<>();
        for (CompilationUnit cu : m) {
            for (WPackage p : cu.getPackages()) {
                known.add(p.getName());
                for (WImport imp : p.getImports()) {
                    wanted.add(imp.getPackagename());
                }
            }
        }
        Set<String> scheduled = new HashSet<>();
        Map<String, File> libs = null;
        while (!wanted.isEmpty()) {
            Map<WFile, String> level = new LinkedHashMap<>();
            for (String name : wanted) {
                if (known.contains(name) || !scheduled.add(name)) {
                    continue;
                }
                if (libs == null) {
                    // only when an import is missing, as the resolution does
                    libs = comp.getLibs();
                }
                File file = libs.get(name);
                if (file == null) {
                    continue;
                }
                try {
                    WFile source = WFile.create(file);
                    level.put(source, readAhead(source));
                } catch (IOException e) {
                    // the load reads the file again, and reports what it finds
                    WLogger.debug("not parsing " + file + " ahead: " + e);
                }
            }
            if (level.isEmpty()) {
                return;
            }
            parseAhead(level);
            wanted = new ArrayList<>();
            for (WFile file : level.keySet()) {
                ParsedAhead parsed = aheadParses.get(file);
                if (parsed != null) {
                    for (WPackage p : parsed.cu().getPackages()) {
                        known.add(p.getName());
                    }
                }
            }
            for (WFile file : level.keySet()) {
                ParsedAhead parsed = aheadParses.get(file);
                if (parsed != null) {
                    for (WPackage p : parsed.cu().getPackages()) {
                        for (WImport imp : p.getImports()) {
                            wanted.add(imp.getPackagename());
                        }
                    }
                }
            }
        }
    }

    private void addImportedLibs(WurstCompilerJassImpl comp, WurstModel m) {
        loadRoots = new HashMap<>();
        try {
            parseLibrariesAhead(comp, m);
            comp.addImportedLibs(m, this::addCompilationUnit);
        } finally {
            finishLoad();
        }
    }

    private File[] getFiles(File dir) {
        File[] res = dir.listFiles();
        if (res == null) {
            return new File[0];
        }
        Arrays.sort(res, Comparator.comparing(File::getName));
        return res;
    }

    private void processWurstFile(WFile f) {
        WLogger.debug("processing file " + f);
        replaceCompilationUnit(f);
    }

    private void readDependencies() {
        dependencies.clear();
        WurstCompilerJassImpl.addDependenciesFromFolder(projectPath, dependencies);
    }

    @Override
    public void refreshDependencies() {
        readDependencies();
    }

    @Override
    public synchronized Changes syncDependencyCompilationUnits() {
        readDependencies();

        WurstModel model2 = model;
        if (model2 == null) {
            return Changes.empty();
        }

        Set<WFile> expectedDependencyFiles = getDependencyWurstFiles().stream()
            .map(WFile::create)
            .collect(Collectors.toSet());

        List<WFile> loadedDependencyFiles = model2.stream()
            .map(this::wFile)
            .filter(this::isUnderDependenciesFolder)
            .collect(Collectors.toList());

        Changes changes = Changes.empty();

        for (WFile loadedFile : loadedDependencyFiles) {
            if (!expectedDependencyFiles.contains(loadedFile)) {
                changes = changes.mergeWith(removeCompilationUnit(loadedFile));
            }
        }

        for (WFile dependencyFile : expectedDependencyFiles) {
            changes = changes.mergeWith(syncCompilationUnit(dependencyFile));
        }

        return changes;
    }

    private String getCanonicalPath(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            WLogger.info(e);
            // fall back to absolute path
            return f.getAbsolutePath();
        }
    }

    private List<CompilationUnit> getCompilationUnits(List<WFile> fileNames) {
        WurstModel model2 = model;
        if (model2 == null) {
            return Collections.emptyList();
        }
        List<CompilationUnit> list = new ArrayList<>();
        synchronized (modelLock) {
            for (CompilationUnit cu : model2) {
                if (fileNames.contains(wFile(cu))) {
                    list.add(cu);
                }
            }
        }
        return list;
    }

    private List<WFile> getfileNames(Collection<CompilationUnit> compilationUnits) {
        List<WFile> list = new ArrayList<>();
        for (CompilationUnit compilationUnit : compilationUnits) {
            WFile wFile = wFile(compilationUnit);
            list.add(wFile);
        }
        return list;
    }

    /**
     * clear the attributes and module instantiations for all compilation units in the given collection
     */
    private void clearCompilationUnits(Collection<CompilationUnit> toCheck) {
        clearCompilationUnits(toCheck, false);
    }

    /**
     * @param forCheck the units are cleared for a check of their own, which keeps the module instantiations of a
     *                 unit edited in place: the units which were not invalidated point into them. Any other clearing
     *                 invalidates a unit completely, and those which point into it are cleared with it.
     */
    private void clearCompilationUnits(Collection<CompilationUnit> toCheck, boolean forCheck) {
        WurstModel model2 = model;
        if (model2 == null) {
            return;
        }
        model2.clearAttributesLocal();
        for (CompilationUnit cu : toCheck) {
            boolean keepInstantiations = false;
            synchronized (modelLock) {
                if (forCheck) {
                    keepInstantiations = bodyEdited.contains(cu);
                } else {
                    bodyEdited.remove(cu);
                }
            }
            clearCompilationUnit(cu, keepInstantiations);
        }
    }

    private void clearCompilationUnit(CompilationUnit cu, boolean keepInstantiations) {
        SyntacticSugar.restoreDirectFieldIterations(cu);
        cu.clearAttributes();
        if (keepInstantiations) {
            return;
        }
        // clear module instantiations
        for (WPackage p : cu.getPackages()) {
            for (WEntity elem : p.getElements()) {
                if (elem instanceof ClassOrModuleInstanciation classOrModuleInstanciation) {
                    clearModuleInstantiation(classOrModuleInstanciation);
                }
            }
        }
    }

    private void clearModuleInstantiation(ClassOrModuleInstanciation elem) {
        elem.getP_moduleInstanciations().clear();
        for (ClassDef innerClass : elem.getInnerClasses()) {
            clearModuleInstantiation(innerClass);
        }
    }

    /**
     * check whether p imports something from 'toCheck'
     */
    private boolean imports(WPackage p, Set<String> packageNames, boolean onlyPublic, HashSet<WPackage> visited) {
        if (visited.contains(p)) {
            return false;
        }
        visited.add(p);
        for (WImport imp : p.getImports()) {
            if ((!onlyPublic || imp.getIsPublic()) && packageNames.contains(imp.getPackagename())) {
                return true;
            } else {
                WPackage importedPackage = imp.attrImportedPackage();
                if ((!onlyPublic || imp.getIsPublic())
                        && importedPackage != null
                        && imports(importedPackage, packageNames, true, visited)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void doTypeCheck(WurstGui gui) {
        WurstCompilerJassImpl comp = getCompiler(gui);
        long time = System.currentTimeMillis();
        if (gui.getErrorCount() > 0) {
            reportErrorsForProject("build project, doTypecheck, early", gui);
            WLogger.info("finished typechecking* in " + (System.currentTimeMillis() - time) + "ms");
            return;
        }
        @Nullable
        WurstModel model2 = model;
        if (model2 == null) {
            return;
        }

        try {
            model2.clearAttributes();
            addImportedLibs(comp, model2);
            synchronized (modelLock) {
                uncheckedUnits.addAll(model2);
            }
            if (comp.checkProg(model2)) {
                synchronized (modelLock) {
                    uncheckedUnits.clear();
                }
            }
        } catch (CompileError e) {
            gui.sendError(e);
        }
        WLogger.info("finished typechecking in " + (System.currentTimeMillis() - time) + "ms");
        reportErrorsForProject("build project, doTypecheck, end", gui);
    }

    private CompilationUnit addCompilationUnit(File file) {
        WFile wFile = WFile.create(file);
        try {
            return replaceCompilationUnit(wFile, diskContents(wFile), true);
        } catch (IOException e) {
            WLogger.severe(e);
            return null;
        }
    }

    private void reportErrorsForProject(String extra, WurstGui gui) {
        Multimap<WFile, CompileError> typeErrors = ArrayListMultimap.create();
        for (CompileError e : gui.getErrorsAndWarnings()) {
            typeErrors.put(WFile.create(e.getSource().getFile()), e);
        }
        Set<WFile> files = new LinkedHashSet<>(parseErrors.keySet());
        files.addAll(typeErrors.keySet());
        // Core files loaded by newModel have no parseErrors entry. Publish an empty list when a full
        // check clears their last diagnostic, so both the editor and hasErrors() drop it.
        otherErrors.forEach((file, diagnostics) -> {
            if (!diagnostics.isEmpty()) {
                files.add(file);
            }
        });
        for (WFile file : files) {
            List<CompileError> errors = ImmutableList.<CompileError>builder()
                .addAll(parseErrors.getOrDefault(file, Collections.emptyList()))
                .addAll(typeErrors.get(file))
                .build();
            reportErrors(extra, file, errors);
        }
    }

    private void reportErrorsForFiles(List<WFile> filenames, WurstGui gui) {
        Multimap<WFile, CompileError> typeErrors = ArrayListMultimap.create();
        for (CompileError e : gui.getErrorsAndWarnings()) {
            typeErrors.put(WFile.create(e.getSource().getFile()), e);
        }

        for (WFile file : filenames) {
            List<CompileError> errors = new ArrayList<>(parseErrors.getOrDefault(file, Collections.emptyList()));
            errors.addAll(typeErrors.get(file));
            reportErrors("partial ", file, errors);
        }
    }

    private void reportErrors(String extra, WFile filename, List<CompileError> errors) {
        buildDiagnostics.remove(filename);
        otherErrors.put(filename, ImmutableList.copyOf(errors));
        publishDiagnostics(filename, errors);
    }

    private void publishDiagnostics(WFile filename, List<CompileError> errors) {
        publish(Convert.createDiagnostics("", filename, errors));
    }

    private void publish(PublishDiagnosticsParams params) {
        for (Consumer<PublishDiagnosticsParams> consumer : onCompilationResultListeners) {
            consumer.accept(params);
        }
    }

    private WurstCompilerJassImpl getCompiler(WurstGui gui) {
        RunArgs runArgs = RunArgs.defaults();
        runArgs.setLegacyJassTypeChecks(legacyJassTypeChecks);
        runArgs.addLibDirs(dependencies);
        WurstCompilerJassImpl comp = new WurstCompilerJassImpl(projectPath, gui, null, runArgs);
        comp.setHasCommonJ(true);
        return comp;
    }

    /** How many times a unit put into the model was reconciled with the units which are there, for the tests. */
    private int reconciliations = 0;

    int reconciliations() {
        return reconciliations;
    }

    /** How many times a new version of a unit was moved into the one of the model (BodyOnlyEdit), for the tests. */
    private int bodyEdits = 0;

    int bodyEdits() {
        return bodyEdits;
    }

    /** How many units are edited in place now, for the tests. */
    int bodyEditedCount() {
        synchronized (modelLock) {
            return bodyEdited.size();
        }
    }

    /** How many units the last partial check validated, for the tests. */
    private int lastCheckedUnits = 0;

    int lastCheckedUnits() {
        return lastCheckedUnits;
    }

    /** How many units are unchecked, for the tests. */
    int uncheckedCount() {
        synchronized (modelLock) {
            return uncheckedUnits.size();
        }
    }

    /**
     * Puts a newly parsed unit into the model, and returns the unit which is in the model for it now: the one of the
     * model itself when the new one changes nothing but bodies and was moved into it (BodyOnlyEdit).
     */
    private CompilationUnit updateModel(WFile file, CompilationUnit cu, WurstGui gui) {
        compilationunitFile.put(cu, file);
        parseErrors.put(file, new ArrayList<>(gui.getErrorsAndWarnings()));

        WurstModel model2 = model;
        if (model2 == null) {
            model = newModel(cu, gui);
            synchronized (modelLock) {
                uncheckedUnits.addAll(model);
            }
        } else {
            ListIterator<CompilationUnit> it = model2.listIterator();
            boolean updated = false;
            while (it.hasNext()) {
                CompilationUnit c = it.next();
                if (wFile(c).equals(file)) {
                    if (gui.getErrorCount() == 0 && BodyOnlyEdit.applies(c, cu)) {
                        // Nothing another unit sees has changed: what it resolved to stays, and only this unit
                        // has to be checked again.
                        // before the old bodies leave the tree: the cache is keyed by their nodes
                        GlobalCaches.clearLookupCacheFor(Collections.singletonList(c));
                        BodyOnlyEdit.apply(c, cu);
                        bodyEdits++;
                        model2.clearAttributesLocal();
                        c.clearAttributes();
                        synchronized (modelLock) {
                            uncheckedUnits.add(c);
                            bodyEdited.add(c);
                        }
                        return c;
                    }
                    // get old provided packages:
                    Set<String> oldPackages = providedPackages(c);
                    reconciliations++;
                    Set<CompilationUnit> mustUpdate = calculateCUsToUpdate(Collections.singletonList(cu), oldPackages,
                        declaresJassNames(c), model2);

                    GlobalCaches.clearLookupCacheFor(Collections.singletonList(c));
                    clearCompilationUnits(mustUpdate);
                    // replace old compilationunit with new one:
                    synchronized (modelLock) {
                        it.set(cu);
                        uncheckedUnits.remove(c);
                        bodyEdited.remove(c);
                        uncheckedUnits.addAll(mustUpdate);
                    }
                    updated = true;
                    break;
                }
            }
            if (!updated) {
                // Reconciling a new unit with the others only ever makes units of the model unchecked, and the unit.
                // While every unit is unchecked, as in a load of a project and of the libraries it imports, there is
                // nothing to find: the search of the whole model would add what is in the set already.
                boolean everyUnitUnchecked;
                synchronized (modelLock) {
                    everyUnitUnchecked = uncheckedUnits.containsAll(model2);
                    model2.add(cu);
                    if (everyUnitUnchecked) {
                        uncheckedUnits.add(cu);
                    }
                }
                if (everyUnitUnchecked) {
                    // the packages and names of the model include the new unit
                    model2.clearAttributesLocal();
                } else {
                    // what imports the new packages (or sees the new Jass names) has to be checked again, and resolves
                    // its names again, as after a replacement
                    reconciliations++;
                    Set<CompilationUnit> mustUpdate = calculateCUsToUpdate(Collections.singletonList(cu),
                        Collections.emptySet(), false, model2);
                    clearCompilationUnits(mustUpdate);
                    synchronized (modelLock) {
                        uncheckedUnits.addAll(mustUpdate);
                    }
                }
            }
        }
        return cu;
    }

    private Set<String> providedPackages(CompilationUnit c) {
        Set<String> set = new HashSet<>();
        for (WPackage wPackage : c.getPackages()) {
            String name = wPackage.getName();
            set.add(name);
        }
        return set;
    }

    private CompilationUnit compileFromJar(WurstGui gui, String filename) throws IOException {
        File sourceFile = findProjectCoreJassFile(filename).orElse(null);
        if (sourceFile != null) {
            sourceFile = copyCoreJassToBuildRoot(sourceFile, filename);
        } else {
            InputStream source = this.getClass().getResourceAsStream("/" + filename);
            if (source == null) {
                WLogger.severe("could not find " + filename + " in jar");
                System.err.println("could not find " + filename + " in jar");
                sourceFile = new File("./resources/" + filename);
            } else {
                try {
                    File buildDir = getBuildDir();
                    //noinspection ResultOfMethodCallIgnored
                    buildDir.mkdirs();
                    sourceFile = new File(buildDir, filename);
                    java.nio.file.Files.copy(source, sourceFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    WLogger.info("Loaded bundled fallback " + filename);
                } finally {
                    source.close();
                }
            }
        }

        WurstCompilerJassImpl comp = getCompiler(gui);

        try (InputStreamReader reader = new FileReader(sourceFile)) {
            CompilationUnit cu = comp.parse(sourceFile.getAbsolutePath(), reader);
            cu.getCuInfo().setFile(getCanonicalPath(sourceFile));
            return cu;
        }
    }

    private Optional<File> findProjectCoreJassFile(String filename) {
        File projectCopy = new File(getBuildDir(), filename);
        if (projectCopy.exists()) {
            return Optional.of(projectCopy);
        }
        return Optional.empty();
    }

    private File copyCoreJassToBuildRoot(File sourceFile, String filename) throws IOException {
        File buildDir = getBuildDir();
        //noinspection ResultOfMethodCallIgnored
        buildDir.mkdirs();
        File buildCopy = new File(buildDir, filename);
        if (!sourceFile.getCanonicalFile().equals(buildCopy.getCanonicalFile())) {
            java.nio.file.Files.copy(sourceFile.toPath(), buildCopy.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        WLogger.info("Loaded project " + filename + " from " + sourceFile.getAbsolutePath());
        return buildCopy;
    }

    private File getBuildDir() {
        return new File(projectPath, "_build");
    }

    @Override
    public void resolveImports(WurstGui gui) {
        WurstCompilerJassImpl comp = getCompiler(gui);
        try {
            WurstModel m = model;
            if (m == null) {
                return;
            }
            m.clearAttributes();
            addImportedLibs(comp, m);
        } catch (CompileError e) {
            gui.sendError(e);
        }
    }

    private void replaceCompilationUnit(WFile filename) {
        try {
            String contents = readCompilationUnitContents(filename, true);
            if (contents == null) {
                return;
            }
            replaceCompilationUnit(filename, contents, true);
        } catch (IOException e) {
            WLogger.severe(e);
            throw new ModelManagerException(e);
        }
    }


    @Override
    public Changes syncCompilationUnitContent(WFile filename, String contents) {
        WLogger.debug("sync contents for " + filename);
        int newHash = contentHash(contents);
        Integer oldHash = fileHashcodes.get(filename);
        CompilationUnit existing = getCompilationUnit(filename);
        if (oldHash != null && oldHash == newHash && existing != null) {
            // No content change and CU still present -> skip expensive reconcile/typecheck work.
            return Changes.empty();
        }
        Set<String> oldPackages = declaredPackages(filename);
        boolean oldJassNames = declaredJassNames(filename);
        CompilationUnit replaced = replaceCompilationUnit(filename, contents, false);
        if (isBodyEdited(replaced)) {
            // its packages are the same, and nothing which imports them has to be checked again
            return new Changes(io.vavr.collection.HashSet.of(filename), io.vavr.collection.HashSet.empty(), false);
        }
        return new Changes(io.vavr.collection.HashSet.of(filename), oldPackages, oldJassNames);
    }

    private Set<String> declaredPackages(WFile f) {
        WurstModel model = this.model;
        if (model == null) {
            return Collections.emptySet();
        }
        for (CompilationUnit cu : model) {
            if (wFile(cu).equals(f)) {
                Set<String> set = new HashSet<>();
                for (WPackage wPackage : cu.getPackages()) {
                    String name = wPackage.getName();
                    set.add(name);
                }
                return set;
            }
        }
        return Collections.emptySet();
    }

    /** Whether the unit of the file declares Jass names, see {@link #declaresJassNames(CompilationUnit)}. */
    private boolean declaredJassNames(WFile f) {
        CompilationUnit cu = getCompilationUnit(f);
        return cu != null && declaresJassNames(cu);
    }

    /**
     * Whether the unit declares Jass names: a .j file, or Jass declared outside of the packages of a .wurst or .jurst
     * file. Every package sees those names without an import (the scope of the model holds the Jass declarations of
     * every unit), so a change to them concerns every unit of the model.
     */
    private static boolean declaresJassNames(CompilationUnit cu) {
        return cu.getCuInfo().getFile().endsWith(".j") || !cu.getJassDecls().isEmpty();
    }

    /**
     * The units of the model, other than the removed ones, which resolve a name to a declaration in a removed unit,
     * or which declare a Jass name a removed unit declares too: removing one of two equal Jass names changes how the
     * other resolves. The names were resolved by the last check, so this reads what it found.
     */
    private static Set<CompilationUnit> usersOfJassNames(List<CompilationUnit> removed, WurstModel model) {
        Set<CompilationUnit> removedUnits = Collections.newSetFromMap(new IdentityHashMap<>());
        removedUnits.addAll(removed);
        Set<String> removedJassNames = new HashSet<>();
        for (CompilationUnit cu : removed) {
            addJassNames(cu, removedJassNames);
        }
        Set<CompilationUnit> result = new LinkedHashSet<>();
        for (CompilationUnit cu : model) {
            if (removedUnits.contains(cu)) {
                continue;
            }
            Set<String> names = new HashSet<>();
            addJassNames(cu, names);
            names.retainAll(removedJassNames);
            if (!names.isEmpty() || resolvesInto(cu, removedUnits)) {
                result.add(cu);
            }
        }
        return result;
    }

    private static void addJassNames(CompilationUnit cu, Set<String> names) {
        for (JassToplevelDeclaration declaration : cu.getJassDecls()) {
            if (declaration instanceof JassGlobalBlock block) {
                for (GlobalVarDef global : block) {
                    names.add(global.getName());
                }
            } else if (declaration instanceof NameDef nameDef) {
                names.add(nameDef.getName());
            }
        }
    }

    private static boolean resolvesInto(CompilationUnit cu, Set<CompilationUnit> units) {
        Deque<Element> todo = new ArrayDeque<>();
        todo.push(cu);
        while (!todo.isEmpty()) {
            Element e = todo.pop();
            if (e instanceof FuncRef ref) {
                FuncLink link = ref.attrFuncLink();
                if (link != null && units.contains(link.getDef().attrCompilationUnit())) {
                    return true;
                }
            }
            if (e instanceof NameRef ref) {
                NameLink link = ref.attrNameLink();
                if (link != null && units.contains(link.getDef().attrCompilationUnit())) {
                    return true;
                }
            }
            if (e instanceof TypeRef ref) {
                TypeDef def = ref.attrTypeDef();
                if (def != null && units.contains(def.attrCompilationUnit())) {
                    return true;
                }
            }
            for (int i = 0; i < e.size(); i++) {
                todo.push(e.get(i));
            }
        }
        return false;
    }

    @Override
    public CompilationUnit replaceCompilationUnitContent(WFile filename, String contents, boolean reportErrors) {
        return replaceCompilationUnit(filename, contents, reportErrors);
    }


    @Override
    public Changes syncCompilationUnit(WFile f) {
        WLogger.debug("syncCompilationUnit File " + f);
        String contents;
        try {
            contents = readCompilationUnitContents(f, true);
            if (contents == null) {
                // A watcher can report a change for a path that has already
                // disappeared (for example, during a move). Keep the removal
                // changes so dependents of the old packages are reconciled.
                return removeCompilationUnit(f);
            }
        } catch (IOException e) {
            WLogger.severe(e);
            throw new ModelManagerException(e);
        }
        int newHash = contentHash(contents);
        Integer oldHash = fileHashcodes.get(f);
        CompilationUnit existing = getCompilationUnit(f);
        if (oldHash != null && oldHash == newHash && existing != null) {
            WLogger.trace(() -> "syncCompilationUnit no-op for " + f);
            return Changes.empty();
        }
        Set<String> oldPackages = declaredPackages(f);
        boolean oldJassNames = declaredJassNames(f);
        CompilationUnit replaced = replaceCompilationUnit(f, contents, true);
        WLogger.debug("replaced file " + f);
        if (isBodyEdited(replaced)) {
            // its packages are the same, and nothing which imports them has to be checked again
            oldPackages = Collections.emptySet();
        }
        WurstGui gui = new WurstGuiLogger();
        doTypeCheckPartial(gui, ImmutableList.of(f), oldPackages, oldJassNames);
        return new Changes(io.vavr.collection.HashSet.of(f), oldPackages, oldJassNames);
    }

    private @Nullable String readCompilationUnitContents(WFile filename, boolean preferOpenBuffer) throws IOException {
        if (preferOpenBuffer && bufferManager.getTextDocumentVersion(filename) >= 0) {
            return bufferManager.getBuffer(filename);
        }
        String contents;
        try {
            contents = diskContents(filename);
        } catch (NoSuchFileException e) {
            return null;
        } catch (FileNotFoundException e) {
            WLogger.info("Cannot read compilation unit for " + filename + "\n" + e);
            return null;
        }
        if (bufferManager.getTextDocumentVersion(filename) < 0) {
            bufferManager.updateFile(filename, contents);
        }
        return contents;
    }

    private CompilationUnit replaceCompilationUnit(WFile filename, String contents, boolean reportErrors) {
        if (!isInWurstFolder(filename) && !isAlreadyLoaded(filename)) {
            return null;
        }
        int newHash = contentHash(contents);
        if (fileHashcodes.containsKey(filename)) {
            int oldHash = fileHashcodes.get(filename);
            if (oldHash == newHash) {
                CompilationUnit existing = getCompilationUnit(filename);
                if (existing != null) {
                    // no change
                    WLogger.trace(() -> "CU " + filename + " was unchanged.");
                    return existing;
                }
                // Stale hash cache after remove/move; CU is gone, so reparse.
                WLogger.debug("CU hash unchanged but model entry missing for " + filename + ", reparsing.");
            } else {
                WLogger.debug("CU changed. oldHash = " + oldHash + " == " + newHash);
            }
        }

        WLogger.trace(() -> "replace CU " + filename);
        ParsedAhead parsed = aheadParses.remove(filename);
        if (parsed != null && parsed.contents().equals(contents)) {
            parsesTakenAhead++;
        } else {
            parsed = parse(filename, contents);
        }
        WurstGui gui = parsed.gui();
        CompilationUnit cu = parsed.cu();
        cu.getCuInfo().setFile(filename.toString());
        if (isUnderDependenciesFolder(filename)) {
            cu.getCuInfo().setLibrary(true);
        }
        cu = updateModel(filename, cu, gui);
        fileHashcodes.put(filename, newHash);
        if (reportErrors) {
            if (gui.getErrorCount() > 0) {
                WLogger.debug("found " + gui.getErrorCount() + " errors in file " + filename);
            }
            ImmutableList.Builder<CompileError> errors = ImmutableList.<CompileError>builder()
                .addAll(gui.getErrorsAndWarnings());

            if (otherErrors.containsKey(filename)) {
                errors.addAll(otherErrors.get(filename));
            }

            reportErrors("sync cu " + filename, filename, errors.build());
        }
        return cu;
    }

    private void clearFileState(WFile file) {
        parseErrors.remove(file);
        otherErrors.remove(file);
        fileHashcodes.remove(file);
    }

    @Override
    public CompilationUnit getCompilationUnit(WFile filename) {
        List<CompilationUnit> matches = getCompilationUnits(Collections.singletonList(filename));
        if (matches.isEmpty()) {
            WLogger.trace("compilation unit not found: " + filename);
            return null;
        }
        return matches.get(0);
    }

    @Override
    public WurstModel getModel() {
        return model;
    }

    @Override
    public void retainCompilationUnits(WurstModel model, Predicate<CompilationUnit> keep) {
        List<CompilationUnit> toRemove = new ArrayList<>();
        for (CompilationUnit cu : model) {
            if (!keep.test(cu)) {
                toRemove.add(cu);
            }
        }
        if (toRemove.isEmpty()) {
            return;
        }
        Set<CompilationUnit> dependents = Collections.emptySet();
        if (model == this.model) {
            // What is left has to be checked again only where it may have used what goes: what imports a removed
            // package (or one it configures), and, as Jass names are visible everywhere, what resolves a name to a
            // removed unit or declares a Jass name a removed unit declares too. A map build removes the units
            // nothing imports, a stale Jass file at most, so usually nothing is left to check again.
            GlobalCaches.clearLookupCacheFor(toRemove);
            Set<String> removedPackages = toRemove.stream()
                .flatMap(cu -> cu.getPackages().stream())
                .map(WPackage::getName)
                .collect(Collectors.toSet());
            dependents = calculateCUsToUpdate(Collections.emptyList(), removedPackages, false, model);
            if (toRemove.stream().anyMatch(ModelManagerImpl::declaresJassNames)) {
                dependents.addAll(usersOfJassNames(toRemove, model));
            }
            toRemove.forEach(dependents::remove);
            clearCompilationUnits(dependents);
        }
        synchronized (modelLock) {
            model.removeIf(cu -> !keep.test(cu));
            if (model == this.model) {
                uncheckedUnits.removeIf(cu -> !keep.test(cu));
                uncheckedUnits.addAll(dependents);
                bodyEdited.removeIf(cu -> !keep.test(cu));
            }
        }
    }

    private boolean isBodyEdited(@Nullable CompilationUnit cu) {
        synchronized (modelLock) {
            return cu != null && bodyEdited.contains(cu);
        }
    }

    @Override
    public void markFullyChecked(WurstModel checkedModel) {
        synchronized (modelLock) {
            if (checkedModel != null && checkedModel == model) {
                uncheckedUnits.clear();
            }
        }
    }

    @Override
    public boolean isFullyChecked(WurstModel checkedModel) {
        synchronized (modelLock) {
            return checkedModel != null && checkedModel == model && uncheckedUnits.isEmpty();
        }
    }

    @Override
    public boolean isChecked(WurstModel checkedModel, Collection<CompilationUnit> units) {
        synchronized (modelLock) {
            return checkedModel != null && checkedModel == model
                && units.stream().noneMatch(uncheckedUnits::contains);
        }
    }

    @Override
    public Collection<CompilationUnit> unitsToCheckForBuild(WurstModel checkedModel, Collection<CompilationUnit> units) {
        synchronized (modelLock) {
            if (checkedModel == null || checkedModel != model) {
                return units;
            }
            List<CompilationUnit> dirty = new ArrayList<>();
            for (CompilationUnit unit : units) {
                if (uncheckedUnits.contains(unit)) {
                    if (!bodyEdited.contains(unit) || unit.getJassDecls().isEmpty()) {
                        return units;
                    }
                    dirty.add(unit);
                }
            }
            return dirty;
        }
    }

    @Override
    public void markChecked(WurstModel checkedModel, Collection<CompilationUnit> units) {
        synchronized (modelLock) {
            if (checkedModel != null && checkedModel == model) {
                uncheckedUnits.removeAll(units);
            }
        }
    }

    @Override
    public boolean hasErrors() {
        return errorStream().findAny().isPresent();
    }


    @Override
    public String getFirstErrorDescription() {
        Optional<CompileError> first = errorStream().findFirst();
        return first.map(CompileError::toString).orElse("no errors");
    }


    @Override
    public List<CompileError> getParseErrors() {
        return parseErrorStream().collect(Collectors.toList());
    }

    @Override
    public List<CompileError> getParseWarnings() {
        return parseErrors.values().stream()
                .flatMap(Collection::stream)
                .filter(err -> err.getErrorType() == CompileError.ErrorType.WARNING)
                .collect(Collectors.toList());
    }

    private Stream<CompileError> parseErrorStream() {
        return parseErrors.values().stream()
                .flatMap(Collection::stream)
                .filter(err -> err.getErrorType() == CompileError.ErrorType.ERROR);
    }

    private Stream<CompileError> otherErrorStream() {
        return otherErrors.values().stream()
                .flatMap(Collection::stream)
                .filter(err -> err.getErrorType() == CompileError.ErrorType.ERROR);
    }

    private Stream<CompileError> errorStream() {
        return Streams.concat(parseErrorStream(), otherErrorStream());
    }


    @Override
    public void onCompilationResult(Consumer<PublishDiagnosticsParams> f) {
        onCompilationResultListeners.add(f);
    }

    private void doTypeCheckPartial(WurstGui gui, List<WFile> toCheckFilenames, Set<String> oldPackages,
                                    boolean oldJassNames) {
        WLogger.debug("do typecheck partial of " + toCheckFilenames);
        List<CompilationUnit> toCheck = getCompilationUnits(toCheckFilenames);

        WurstModel model2 = model;
        if (model2 == null) {
            return;
        }

        Collection<CompilationUnit> toCheckRec = calculateCUsToUpdate(toCheck, oldPackages, oldJassNames, model2);

        partialTypecheck(model2, toCheckRec, gui);
    }

    @Override
    public void reconcile(Changes changes) {
        WurstModel model2 = model;
        if (model2 == null) {
            return;
        }
        Collection<CompilationUnit> toCheck1 = new HashSet<>();
        for (CompilationUnit cu : model2) {
            if (changes.getAffectedFiles().contains(wFile(cu))) {
                toCheck1.add(cu);
            }
        }
        Set<String> oldPackageNames = changes.getAffectedPackageNames().toJavaSet();
        // A removed or replaced unit is no longer in the model, so calculateCUsToUpdate cannot see its Jass names
        // among the changed compilation units.
        boolean jassNamesChanged = changes.isJassNamesChanged() || changes.getAffectedFiles().toJavaSet().stream()
            .anyMatch(file -> file.getUriString().endsWith(".j"));
        Collection<CompilationUnit> toCheckRec = calculateCUsToUpdate(toCheck1, oldPackageNames, jassNamesChanged, model2);
        WurstGui gui = new WurstGuiLogger();
        partialTypecheck(model2, toCheckRec, gui);
    }

    private void partialTypecheck(WurstModel model2, Collection<CompilationUnit> toCheckRec, WurstGui gui) {
        // An edit to a Wurst body alone would otherwise leave the unedited Blizzard.j checked under the old rules.
        if (legacyJassTypeChecks != projectUsesLegacyJass()) {
            checkProject(gui);
            return;
        }
        WurstCompilerJassImpl comp = getCompiler(gui);
        Collection<CompilationUnit> toCheck = withUncheckedUnits(model2, toCheckRec);
        boolean validated = false;
        try {
            clearCompilationUnits(toCheck, true);
            addImportedLibs(comp, model2);
            // the libraries which were just loaded are not checked either
            toCheck = withUncheckedUnits(model2, toCheck);
            lastCheckedUnits = toCheck.size();
            validated = comp.checkProg(model2, toCheck);
        } catch (ModelChangedException e) {
            // model changed, early return
            return;
        } catch (CompileError e) {
            gui.sendError(e);
        }
        if (validated) {
            synchronized (modelLock) {
                uncheckedUnits.removeAll(toCheck);
            }
        }
        List<WFile> fileNames = getfileNames(toCheck);
        reportErrorsForFiles(fileNames, gui);
    }

    /**
     * The given units, which are unchecked from now on, and every other unit of the model which still is
     * unchecked, because an earlier check did not get to validate it.
     */
    private Collection<CompilationUnit> withUncheckedUnits(WurstModel model2, Collection<CompilationUnit> units) {
        Set<CompilationUnit> result = new TreeSet<>(Comparator.comparing(cu -> cu.getCuInfo().getFile()));
        synchronized (modelLock) {
            uncheckedUnits.addAll(units);
            Set<CompilationUnit> inModel = Collections.newSetFromMap(new IdentityHashMap<>());
            inModel.addAll(model2);
            uncheckedUnits.retainAll(inModel);
            result.addAll(uncheckedUnits);
        }
        return result;
    }


    /**
     * Calculates compilation
     *
     *
     * @param changed the set of compilation units that were changed
     * @param oldPackages packages that were provided before the update (which might have been removed now)
     * @param oldJassNames whether the units before the update (which might have been removed now) declared Jass names
     * @param model the complete AST
     * @return the set of compilation units that might be affected by the changes, including the changed compilation units
     */
    private Set<CompilationUnit> calculateCUsToUpdate(Collection<CompilationUnit> changed, Set<String> oldPackages,
                                                      boolean oldJassNames, WurstModel model) {

        Set<CompilationUnit> result = new TreeSet<>(Comparator.comparing(cu -> cu.getCuInfo().getFile()));
        result.addAll(changed);

        if (oldJassNames || changed.stream().anyMatch(cu -> declaresJassNames(cu) && !isBodyEdited(cu))) {
            // Jass names are visible everywhere, so everything must be checked again:
            result.addAll(model);
            return result;
        }

        // A changed unit which was edited in place provides what it did before, and nothing depending on it is
        // affected by its change. It still is by any other change: of what it imports, of a package it declares,
        // or of its config relative, and then its dependents are as well.
        Set<CompilationUnit> quiet = Collections.newSetFromMap(new IdentityHashMap<>());
        changed.stream().filter(this::isBodyEdited).forEach(quiet::add);

        // get packages provided by the changed CUs
        Stream<String> providedPackages = changed.stream()
                .filter(cu -> !quiet.contains(cu))
                .flatMap(cu -> cu.getPackages().stream())
                .map(WPackage::getName);

        // affected packages are new ones and old ones
        Set<String> affectedPackages = Stream.concat(providedPackages, oldPackages.stream())
                .collect(Collectors.toSet());
        affectedPackages.addAll(configRelatives(affectedPackages));
        quiet.removeIf(cu -> usesOrDeclares(cu, affectedPackages) || hasConfigRelative(cu, model));

        addPossiblyAffectedPackages(affectedPackages, model, result, quiet);

        return result;
    }

    private static boolean usesOrDeclares(CompilationUnit cu, Set<String> packageNames) {
        for (WPackage p : cu.getPackages()) {
            if (packageNames.contains(p.getName())) {
                return true;
            }
            for (WImport imp : p.getImports()) {
                if (packageNames.contains(imp.getPackagenameId().getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a package of the unit is a config package, or another unit of the model declares its config package. */
    private static boolean hasConfigRelative(CompilationUnit cu, WurstModel model) {
        Set<String> relatives = configRelatives(providedPackagesOf(cu));
        for (CompilationUnit other : model) {
            if (other != cu && providedPackagesOf(other).stream().anyMatch(relatives::contains)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> providedPackagesOf(CompilationUnit cu) {
        Set<String> names = new HashSet<>();
        for (WPackage p : cu.getPackages()) {
            names.add(p.getName());
        }
        return names;
    }


    /**
     * A config package replaces definitions of the package it configures, and that package decides which of its
     * definitions are replaced, though neither imports the other. What changes in one changes what the other,
     * and so everything importing the configured package, resolves to.
     */
    private static Set<String> configRelatives(Set<String> packageNames) {
        Set<String> result = new HashSet<>();
        for (String name : packageNames) {
            if (name.endsWith(CofigOverridePackages.CONFIG_POSTFIX)) {
                result.add(name.substring(0, name.length() - CofigOverridePackages.CONFIG_POSTFIX.length()));
            } else {
                result.add(name + CofigOverridePackages.CONFIG_POSTFIX);
            }
        }
        return result;
    }

    /**
     * Add all packages that directly or indirectly depend on the providedPackages
     */
    /**
     * @param quiet units of result whose dependents are not affected: they changed in nothing another unit sees, and
     *              nothing they depend on changed, unless a unit they depend on turns out to be affected after all
     */
    private void addPossiblyAffectedPackages(Collection<String> providedPackages, WurstModel model,
                                             Set<CompilationUnit> result, Set<CompilationUnit> quiet) {

        nextCu:
        for (CompilationUnit compilationUnit : model) {
            if (result.contains(compilationUnit)) {
                continue;
            }
            for (WPackage p : compilationUnit.getPackages()) {
                if (providedPackages.contains(p.getName())) {
                    // declares the same package: one of the files is reported for defining it twice
                    result.add(compilationUnit);
                    continue nextCu;
                }
                for (WImport imp : p.getImports()) {
                    String importedPackage = imp.getPackagenameId().getName();
                    if (providedPackages.contains(importedPackage)) {
                        result.add(compilationUnit);
                        continue nextCu;
                    }
                }
            }
        }

        addTransitiveDeps(result, model, quiet);
        // a config package is checked with the package it configures, and what follows from either
        while (addConfigRelatives(result, model)) {
            addTransitiveDeps(result, model, quiet);
        }
    }

    /**
     * Adds the units declaring the config package of a package in result, or the package a config package in result
     * configures, see {@link #configRelatives}.
     *
     * @return whether a unit was added
     */
    private boolean addConfigRelatives(Set<CompilationUnit> result, WurstModel model) {
        Set<String> declared = new HashSet<>();
        for (CompilationUnit cu : result) {
            for (WPackage p : cu.getPackages()) {
                declared.add(p.getName());
            }
        }
        Set<String> relatives = configRelatives(declared);
        boolean added = false;
        for (CompilationUnit cu : model) {
            if (!result.contains(cu) && cu.getPackages().stream().anyMatch(p -> relatives.contains(p.getName()))) {
                result.add(cu);
                added = true;
            }
        }
        return added;
    }

    /**
     * Add all compilation units that transitively depend on the units in result, except on a quiet one: what depends
     * on it sees what it saw before. A quiet unit which depends on a unit of result is affected itself, and so is
     * what depends on it.
     */
    private void addTransitiveDeps(Set<CompilationUnit> result, WurstModel model, Set<CompilationUnit> quiet) {
        Multimap<CompilationUnit, CompilationUnit> dependencyMap = calculateDirectDependencies(model);
        Set<CompilationUnit> propagated = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<CompilationUnit> todo = new ArrayDeque<>();
        for (CompilationUnit cu : result) {
            if (!quiet.contains(cu)) {
                todo.add(cu);
            }
        }
        while (!todo.isEmpty()) {
            CompilationUnit cu = todo.remove();
            if (!propagated.add(cu)) {
                continue;
            }
            for (CompilationUnit c : dependencyMap.get(cu)) {
                result.add(c);
                quiet.remove(c);
                todo.add(c);
            }
        }
    }

    /**
     * Calculates a map from a compilation unit to the compilation units that directly depend on it.
     * E.g. if package A imports C and package B imports C, then
     * result.get(C) would return A and B
     **/
    private Multimap<CompilationUnit, CompilationUnit> calculateDirectDependencies(WurstModel model) {
        Multimap<CompilationUnit, CompilationUnit> result = HashMultimap.create();
        Map<String, CompilationUnit> cuForPackage = new HashMap<>();
        for (CompilationUnit cu : model) {
            for (WPackage p : cu.getPackages()) {
                cuForPackage.put(p.getName(), cu);
            }
        }

        for (CompilationUnit cu : model) {
            for (WPackage p : cu.getPackages()) {
                for (WImport i : p.getImports()) {
                    CompilationUnit dep = cuForPackage.get(i.getPackagename());
                    if (dep != null) {
                        result.put(dep, cu);
                    }
                }
            }
        }

        return result;
    }

    @Override
    public synchronized Set<File> getDependencyWurstFiles() {
        Set<File> result = Sets.newHashSet();
        for (File dep : dependencies) {
            addDependencyWurstFiles(result, dep);
        }
        return result;
    }

    private void addDependencyWurstFiles(Set<File> result, File file) {
        if (file.isDirectory()) {
            for (File child : getFiles(file)) {
                addDependencyWurstFiles(result, child);
            }
        } else if (Utils.isWurstFile(file)) {
            result.add(file);
        }
    }

    private WFile wFile(CompilationUnit cu) {
        return compilationunitFile.computeIfAbsent(cu, c -> WFile.create(cu.getCuInfo().getFile()));
    }

    /**
     * checks if the given file is in the wurst folder, inside a dependency,
     * or a CU that has already been loaded into the model.
     */
    private boolean isInWurstFolder(WFile file) {
        return Stream.concat(Stream.of(projectPath), dependencies.stream())
            .anyMatch(p -> FileUtils.isInDirectoryTrans(file, sourceRoot(p)));
    }

    private WFile sourceRoot(File project) {
        // Canonicalising a root touches the filesystem. Resolve it once per load, even for
        // dependencies considered for every imported file. Interactive edits use fresh paths.
        if (loadRoots == null) {
            return WFile.create(new File(project, "wurst"));
        }
        return loadRoots.computeIfAbsent(project, p -> WFile.create(new File(p, "wurst")));
    }

    private boolean isAlreadyLoaded(WFile file) {
        WurstModel model2 = model;
        if (model2 == null) {
            return false;
        }
        for (CompilationUnit cu : model2) {
            if (wFile(cu).equals(file)) {
                return true;
            }
        }
        return false;
    }

    private boolean isUnderDependenciesFolder(WFile file) {
        try {
            Path filePath = file.getPath().toAbsolutePath().normalize();
            Path dependencyRoot = Paths.get(projectPath.getAbsolutePath(), "_build", "dependencies")
                .toAbsolutePath()
                .normalize();
            return filePath.startsWith(dependencyRoot) && Utils.isWurstFile(filePath.toString());
        } catch (FileNotFoundException e) {
            return false;
        }
    }


    public File getProjectPath() {
        return projectPath;
    }

    private int contentHash(String s) {
        // Normalize line endings to avoid false "changed" signals between editor buffers and disk text.
        String normalized = s.replace("\r\n", "\n").replace('\r', '\n');
        return normalized.hashCode();
    }
}
