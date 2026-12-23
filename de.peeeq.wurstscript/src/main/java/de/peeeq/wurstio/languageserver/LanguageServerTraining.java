package de.peeeq.wurstio.languageserver;

import java.io.File;

/** Build the pinned standard library as an editor workspace to train the release JVM. */
public final class LanguageServerTraining {
    private LanguageServerTraining() {}

    public static void main(String[] args) {
        var manager = new ModelManagerImpl(new File(args[0]), new BufferManager());
        manager.buildProject();
        if (manager.getModel() == null || manager.hasErrors()) {
            throw new IllegalStateException("Language server training failed: " + manager.getFirstErrorDescription());
        }
    }
}
