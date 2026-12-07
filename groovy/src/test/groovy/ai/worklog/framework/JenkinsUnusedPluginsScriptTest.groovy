package ai.worklog.framework

import ai.worklog.framework.jenkins.JenkinsUnusedPluginsScript
import groovy.test.GroovyTestCase

class JenkinsUnusedPluginsScriptTest extends GroovyTestCase {
    void testRenderedScriptCompilesWithFileBound() {
        String script = JenkinsUnusedPluginsScript.render(1234)
        new GroovyShell().parse(script)
        assertFalse(script.contains('__FILES_MAX__'))
        assertTrue(script.contains('int filesMax = 1234'))
    }

    void testTemplateIsReadOnly() {
        String script = JenkinsUnusedPluginsScript.render(10)
        ['.write', '.delete', '.execute(', 'doDelete', '.save(', 'Files.newOutputStream'].each {
            assertFalse("script must not contain ${it}", script.contains(it))
        }
    }
}
