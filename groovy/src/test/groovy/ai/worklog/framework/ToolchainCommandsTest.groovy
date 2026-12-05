package ai.worklog.framework

import ai.worklog.framework.commands.ToolchainCommands
import groovy.test.GroovyTestCase

class ToolchainCommandsTest extends GroovyTestCase {
    private File repository

    void setUp() {
        repository = new File('..').canonicalFile
    }

    void testCheckArgumentIsRejected() {
        Map captured = captureStreams { ToolchainCommands.run('check', [], repository, [:]) }
        assertEquals(1, captured.code)
        assertEquals('Usage: ai-worklog toolchain', captured.out.trim())
    }

    void testListArgumentIsRejected() {
        Map captured = captureStreams { ToolchainCommands.run('list', [], repository, [:]) }
        assertEquals(1, captured.code)
        assertEquals('Usage: ai-worklog toolchain', captured.out.trim())
    }

    void testBareCommandReportsVerdict() {
        Map captured = captureStreams { ToolchainCommands.run(null, [], repository, [:]) }
        String verdict = captured.out.readLines().find { it.startsWith('Toolchain: ') }
        assertNotNull(verdict)
        assertTrue(verdict in ['Toolchain: READY', 'Toolchain: BLOCKED'])
        assertEquals(verdict == 'Toolchain: READY' ? 0 : 1, captured.code)
    }

    private static Map captureStreams(Closure<Integer> work) {
        PrintStream originalOut = System.out
        ByteArrayOutputStream stdout = new ByteArrayOutputStream()
        try {
            System.setOut(new PrintStream(stdout))
            int code = work()
            [code: code, out: stdout.toString('UTF-8')]
        } finally {
            System.setOut(originalOut)
        }
    }
}
