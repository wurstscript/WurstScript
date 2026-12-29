package tests.wurstscript.tests;

public class WurstLanguageServerTest extends WurstScriptTest {
    protected CompletionTestData input(String... lines) {
        return input(true, lines);
    }

    protected CompletionTestData input(boolean newLineAtEnd, String... lines) {
        StringBuilder buffer = new StringBuilder();
        int completionLine = -1;
        int completionColumn = -1;
        int lineNr = 0;
        for (String line : lines) {
            lineNr++;
            int cursorIndex = line.indexOf('|');
            if (cursorIndex >= 0) {
                completionLine = lineNr;
                completionColumn = cursorIndex + 1;
                buffer.append(line, 0, cursorIndex).append(line, cursorIndex + 1, line.length());
            } else {
                buffer.append(line);
            }
            if (newLineAtEnd || lineNr < lines.length) {
                buffer.append("\n");
            }
        }

        return new CompletionTestData(buffer.toString(), completionLine - 1, completionColumn - 1);
    }

    static class CompletionTestData {
        String buffer;
        final int line;
        final int column;

        public CompletionTestData(String buffer, int line, int column) {
            this.buffer = buffer;
            this.line = line;
            this.column = column;
        }
    }
}
