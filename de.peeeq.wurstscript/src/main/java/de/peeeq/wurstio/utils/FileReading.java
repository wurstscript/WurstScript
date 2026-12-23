package de.peeeq.wurstio.utils;

import com.google.common.base.Charsets;
import de.peeeq.wurstscript.WLogger;
import org.mozilla.universalchardet.UniversalDetector;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.file.Files;

public class FileReading {

    private static final UniversalDetector detector = new UniversalDetector();

    /** Detect and decode the same bytes that a retained project uses for change detection. */
    public static Reader getFileReader(File file, byte[] bytes) throws IOException {
        var input = new ByteArrayInputStream(bytes);
        Charset encoding = detect(file, input);
        input.reset();
        return new InputStreamReader(input, encoding.newDecoder());
    }

    /**
     * get a reader for a file and guess the charset using jchardet
     */
    public static Reader getFileReader(File file) throws IOException {
        try (InputStream fis = Files.newInputStream(file.toPath())) {
            return Files.newBufferedReader(file.toPath(), detect(file, fis));
        }
    }

    private static Charset detect(File file, InputStream fis) throws IOException {
        try {
            byte[] buf = new byte[4096];

            int nread;
            while ((nread = fis.read(buf)) > 0 && !detector.isDone()) {
                detector.handleData(buf, 0, nread);
            }
            detector.dataEnd();

            String encoding = detector.getDetectedCharset();

            if (encoding == null) {
                WLogger.severe("Could not get encoding for " + file.getAbsolutePath());
                return Charsets.UTF_8;
            } else {
                return Charset.forName(encoding);
            }
        } finally {
            detector.reset();
        }
    }

}
