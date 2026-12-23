package de.peeeq.wurstio;

import org.testng.annotations.Test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.testng.Assert.*;

public class TypecheckDaemonTests {
    @Test(timeOut = 60000)
    public void readsEditsAndSurvivesSourceErrors() throws Exception {
        Path dir = Files.createTempDirectory("Grill daemon ü ");
        Path source = dir.resolve("Example.wurst");
        Path script = dir.resolve("output.j");
        String token = UUID.randomUUID().toString();
        String java = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        Process worker = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", java).toString(),
            "-cp", System.getProperty("java.class.path"), "de.peeeq.wurstio.TypecheckDaemon",
            "-noPJass", "-compactOutput", "-measure", "-out", script.toString(), source.toString())
            .directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            try (var control = new DataOutputStream(worker.getOutputStream())) {
                control.writeUTF(token);
            }
            int port = new DataInputStream(worker.getInputStream()).readInt();
            String valid = "package Example\nnative consume(int i)\ninit\n    consume(1234)\n";
            Files.writeString(source, valid);
            try (Socket client = connect(port, "bad")) {
                assertEquals(client.getInputStream().read(), -1);
            }
            assertFalse(Files.exists(script));
            assertFalse(run(port, token, 0).contains("Errors:"));
            String first = Files.readString(script);
            assertTrue(run(port, token, 0).contains("Reuse checked model"));
            assertEquals(Files.readString(script), first);
            var timestamp = Files.getLastModifiedTime(source);
            Files.writeString(source, valid.replace("1234", "4321"));
            Files.setLastModifiedTime(source, timestamp);
            assertTrue(run(port, token, 0).contains("Check edited bodies"));
            assertTrue(Files.readString(script).contains("4321"));
            Files.writeString(source, valid.replace("Example", "Other"));
            assertTrue(run(port, token, 0).contains("Typecheck program"));
            Files.writeString(source, valid.replace("1234", "missingSymbol"));
            assertTrue(run(port, token, 1).contains("missingSymbol"));
            Files.delete(script);
            Files.writeString(source, valid);
            assertFalse(run(port, token, 0).contains("missingSymbol"));
            assertEquals(Files.readString(script), first);
            try (Socket client = connect(port, token)) {
                assertEquals(new DataInputStream(client.getInputStream()).readInt(), 1);
                client.getOutputStream().write(0);
            }
            assertTrue(worker.waitFor(10, TimeUnit.SECONDS));
            assertEquals(worker.exitValue(), 0);
        } finally {
            worker.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    private static Socket connect(int port, String token) throws IOException {
        Socket client = new Socket(InetAddress.getLoopbackAddress(), port);
        client.setSoTimeout(30000);
        new DataOutputStream(client.getOutputStream()).writeUTF(token);
        return client;
    }

    private static String run(int port, String token, int expected) throws IOException {
        try (Socket client = connect(port, token)) {
            var in = new DataInputStream(client.getInputStream());
            assertEquals(in.readInt(), 1);
            client.getOutputStream().write(1);
            var output = new java.io.ByteArrayOutputStream();
            int size;
            while ((size = in.readInt()) > 0) {
                output.write(in.readNBytes(size));
            }
            String text = output.toString(StandardCharsets.UTF_8);
            assertEquals(-size, expected, text);
            return text;
        }
    }
}
