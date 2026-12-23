package de.peeeq.wurstio;

import de.peeeq.wurstscript.validation.GlobalCaches;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Grill starts one process with a fixed CLI and working directory. Clients can request another
 * run or shutdown, never supply new compiler options or paths. Only the checked frontend is retained.
 */
public final class TypecheckDaemon {
    private static final int IDLE_MS = (int) Duration.ofMinutes(10).toMillis();
    private static final int RELEASE_MS = (int) Duration.ofSeconds(30).toMillis();

    public static void main(String[] args) throws IOException {
        // Only the launching Grill process has these pipes. Keep the token off the command line.
        String token = new DataInputStream(System.in).readUTF();
        PrintStream log = System.err;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(IDLE_MS);
            new DataOutputStream(System.out).writeInt(server.getLocalPort());
            System.out.flush();
            var frames = new Frames();
            var project = new CheckedProject();
            // Keep the stream identity stable for loggers which capture it on first use.
            try (var console = new PrintStream(frames, true, StandardCharsets.UTF_8)) {
                System.setOut(console);
                System.setErr(console);
                while (true) {
                    Socket socket;
                    try {
                        socket = server.accept();
                    } catch (SocketTimeoutException idle) {
                        if (server.getSoTimeout() != RELEASE_MS) {
                            return;
                        }
                        // Castle Fight can leave several GiB committed. Reclaim once during an idle
                        // gap, outside the request and only after dropping the compilation stack.
                        server.setSoTimeout(IDLE_MS - RELEASE_MS);
                        System.gc();
                        continue;
                    }
                    try (socket) {
                        socket.setSoTimeout(5000);
                        var in = new DataInputStream(socket.getInputStream());
                        if (!token.equals(in.readUTF())) {
                            continue;
                        }
                        var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                        out.writeInt(1); // protocol version
                        out.flush();
                        switch (in.read()) {
                            case 0 -> { return; }
                            case 1 -> {
                                if (compile(args, project, frames, out) > 1) {
                                    return;
                                }
                                server.setSoTimeout(RELEASE_MS);
                            }
                            default -> log.println("Invalid typecheck command");
                        }
                    } catch (IOException disconnected) {
                        log.println("Typecheck client disconnected: " + disconnected);
                    }
                    if (console.checkError()) {
                        return;
                    }
                }
            } finally {
                System.setErr(log);
            }
        }
    }

    private static int compile(String[] args, CheckedProject project, Frames frames, DataOutputStream out) throws IOException {
        frames.target = out;
        int status;
        try {
            status = Main.run(args, project);
            if (status != 0) {
                project.discard();
            }
        } finally {
            frames.target = null;
            GlobalCaches.clearAll();
        }
        out.writeInt(-status);
        out.flush();
        return status;
    }

    /** Positive lengths carry UTF-8 bytes. Zero or a negative integer terminates the response. */
    private static final class Frames extends OutputStream {
        private volatile DataOutputStream target;

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            DataOutputStream out = target;
            if (out != null && length > 0) {
                out.writeInt(length);
                out.write(bytes, offset, length);
                out.flush();
            }
        }
    }
}
