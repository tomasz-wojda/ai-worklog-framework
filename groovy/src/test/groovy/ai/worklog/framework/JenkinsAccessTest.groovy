package ai.worklog.framework

import ai.worklog.framework.adapters.FormHttp
import ai.worklog.framework.adapters.JenkinsAdapter
import ai.worklog.framework.adapters.JenkinsScriptConsoleClient
import ai.worklog.framework.adapters.ReadOnlyHttp
import ai.worklog.framework.adapters.ReadOnlyProcess
import ai.worklog.framework.commands.JenkinsCommands
import ai.worklog.framework.core.ConfigLoader
import ai.worklog.framework.core.ExitCodes
import ai.worklog.framework.core.FrameworkPaths
import ai.worklog.framework.core.Redaction
import ai.worklog.framework.core.Status
import ai.worklog.framework.jenkins.JenkinsAccessScript
import ai.worklog.framework.jenkins.JenkinsOperatorReport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.test.GroovyTestCase

import java.nio.charset.StandardCharsets

class JenkinsAccessTest extends GroovyTestCase {
    private static final String ROLE_STRATEGY = 'com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy'
    private static final String LDAP_REALM = 'hudson.security.LDAPSecurityRealm'

    private File repository
    private File workspace
    private File home
    private String originalTestHome

    void setUp() {
        repository = new File('..').canonicalFile
        workspace = File.createTempDir('ai-worklog-access-', '-test')
        home = File.createTempDir('ai-worklog-access-home-', '-test')
        originalTestHome = System.getProperty('ai.worklog.test.home')
        System.setProperty('ai.worklog.test.home', home.path)
        new File(workspace, 'integrations/jenkins').mkdirs()
    }

    void tearDown() {
        if (originalTestHome) {
            System.setProperty('ai.worklog.test.home', originalTestHome)
        } else {
            System.clearProperty('ai.worklog.test.home')
        }
        workspace.deleteDir()
        home.deleteDir()
    }

    void testTemplatesCompileAndCarryLoginOnlyEncoded() {
        String read = JenkinsAccessScript.renderRead('user1', 'Folder1', [type: 'project', name: 'TeamA'], 100)
        String change = JenkinsAccessScript.renderChange(
            'grant', true, 'user1', null, ['hudson.model.Item.Read'], 'Folder1', ['hudson.model.Hudson.Administer']
        )
        [read, change].each { String script ->
            new GroovyShell().parse(script)
            assertFalse(script.contains('__PARAMS__'))
            assertFalse(script.contains('user1'))
        }
        Map readParams = params(read)
        assertEquals('user1', readParams.login)
        assertEquals([type: 'project', name: 'TeamA'], readParams.role)
        assertEquals(100, readParams.max_entries)
        assertEquals('Slave', readParams.role_types.agent)
        Map changeParams = params(change)
        assertEquals('grant', changeParams.operation)
        assertEquals('apply', changeParams.mode)
        assertEquals(['hudson.model.Item.Read'], changeParams.permissions)
        assertEquals(['hudson.model.Hudson.Administer'], changeParams.forbidden)
        assertEquals('plan', params(JenkinsAccessScript.renderChange('revoke', false, 'user1', null, [], null, [])).mode)
    }

    void testValidatorsRejectInvalidInput() {
        String pattern = '^[A-Za-z0-9._@-]{1,64}$'
        assertEquals('user.1@example', JenkinsAccessScript.validateLogin('user.1@example', pattern))
        assertEquals([type: 'agent', name: 'Builders'], JenkinsAccessScript.parseRole('agent:Builders'))
        assertEquals([type: 'project', name: 'Team A'], JenkinsAccessScript.parseRole('project:Team A'))
        assertEquals(['hudson.model.Item.Read'], JenkinsAccessScript.validatePermissions(['hudson.model.Item.Read', 'hudson.model.Item.Read']))
        assertEquals('Folder1/Job1', JenkinsAccessScript.validateItem('Folder1/Job1'))
        assertTrue(shouldFail(IllegalArgumentException) { JenkinsAccessScript.validateLogin('bad login', pattern) }.contains('Invalid login'))
        ['TeamA', 'build:TeamA', 'project:', 'project: TeamA', "project:Team\u0007A"].each { String spec ->
            assertTrue(shouldFail(IllegalArgumentException) { JenkinsAccessScript.parseRole(spec) }.contains('Invalid role'))
        }
        ['hudson', 'hudson.model Item', 'hudson..Read'].each { String permission ->
            assertTrue(shouldFail(IllegalArgumentException) {
                JenkinsAccessScript.validatePermissions([permission])
            }.contains('Invalid permission'))
        }
        assertTrue(shouldFail(IllegalArgumentException) {
            JenkinsAccessScript.validatePermissions((1..21).collect { "a.P${it}".toString() })
        }.contains('at most 20'))
        ['', ' ', '/Folder1', 'Folder1/', 'Folder1//Job1', ' Folder1'].each { String item ->
            assertTrue(shouldFail(IllegalArgumentException) { JenkinsAccessScript.validateItem(item) }.contains('Invalid item'))
        }
    }

    void testAccessListsRolesWithViaAndSummary() {
        writeProperties(defaultProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adapter(calls, [ok([
            login: 'user1', found: true, display_name: 'User One', groups: 2,
            items: [[
                kind: 'role', role_type: 'project', role_name: 'TeamA', pattern: 'TeamA.*',
                permissions: ['hudson.model.Item.Read'], members: ['GROUP:team-a', 'USER:user1'],
                via: 'user,group:team-a'
            ]],
            truncated: false
        ])])
        Map report = adapter.operatorAccess('primary', 'user1', null, 'project:TeamA', 60)
        assertEquals(Status.READY, report.status)
        assertEquals('1 access entries', report.message)
        assertEquals('role-based', report.access.strategy)
        assertEquals(2, report.access.groups)
        Map sent = params(calls[0].form.script.toString())
        assertEquals([type: 'project', name: 'TeamA'], sent.role)
        assertEquals(2000, sent.max_entries)
        Map rendered = (Map) new JsonSlurper().parseText(
            JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository))
        )
        assertEquals('user,group:team-a', rendered.items[0].via)
        assertEquals(['GROUP:team-a', 'USER:user1'], rendered.items[0].members)
        assertEquals(ROLE_STRATEGY, rendered.access.strategy_class)
        assertEquals('User One', rendered.access.display_name)
        String human = JenkinsOperatorReport.fromPayload(report).renderHuman(new Redaction(repository))
        assertTrue(human.contains('  Strategy: role-based'))
        assertTrue(human.contains("  Realm: ${LDAP_REALM}"))
        assertTrue(human.contains('  User: user1 found=true groups=2'))
        assertTrue(human.contains("'role_name': 'TeamA'"))
    }

    void testAccessReadsMatrixEntriesAndTruncates() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapter([], [ok([
            strategy: 'project-matrix', strategy_class: 'hudson.security.ProjectMatrixAuthorizationStrategy',
            item: 'Folder1',
            items: [[kind: 'matrix', scope: 'item', sid: 'USER:user1', permissions: ['hudson.model.Item.Read']]],
            truncated: true
        ])])
        Map report = adapter.operatorAccess('primary', null, 'Folder1', null, 60)
        assertEquals(Status.DEGRADED, report.status)
        assertEquals('Access entries truncated at 2000; narrow with --user, --role or --item', report.message)
        assertEquals('Folder1', report.access.item)
        assertEquals('item', report.items[0].scope)
    }

    void testAccessReadRefusalsAreUserErrors() {
        writeProperties(defaultProperties())
        Map cases = [
            (failure('item_missing', [similar: ['Folder1', 'Folder12']])):
                "Item 'FOLDER1' not found; similar: Folder1, Folder12",
            (failure('item_missing')): "Item 'FOLDER1' not found",
            (failure('item_not_matrix')): "Item 'FOLDER1' has no matrix authorization property",
            (failure('strategy_mismatch', [strategy: 'global-matrix'])):
                'Option does not fit the global-matrix controller: --role needs role-based, ' +
                    '--permission needs a matrix, --item on a matrix needs project-matrix',
            (failure('strategy_unsupported', [strategy: 'unsupported', strategy_class: 'hudson.security.FullControlOnceLoggedInAuthorizationStrategy'])):
                'Authorization strategy not supported: hudson.security.FullControlOnceLoggedInAuthorizationStrategy'
        ]
        cases.each { String body, String message ->
            Map report = adapter([], [[code: 200, body: body, error: '']]).operatorAccess('primary', null, 'FOLDER1', null, 60)
            assertEquals(Status.ERROR, report.status)
            assertEquals(message, report.message)
            assertEquals('user', report.error_kind)
            assertEquals(new ExitCodes(repository).userError, exitCode(report))
        }
        Map role = adapter([], [[code: 200, body: failure('role_missing'), error: '']])
            .operatorAccess('primary', null, null, 'global:Missing', 60)
        assertEquals('Role global:Missing not found', role.message)
        Map failed = adapter([], [[code: 200, body: failure('access_failed', [exception_class: 'java.lang.IllegalStateException']), error: '']])
            .operatorAccess('primary', null, null, null, 60)
        assertEquals('Access script failed: java.lang.IllegalStateException', failed.message)
        assertEquals(new ExitCodes(repository).systemError, exitCode(failed))
    }

    void testAccessHttpFailuresAndUnknownController() {
        writeProperties(defaultProperties())
        assertEquals(Status.BLOCKED, adapter([], [[code: 403, body: '', error: '']]).operatorAccess('primary', null, null, null, 60).status)
        Map malformed = adapter([], [[code: 200, body: 'not json', error: '']]).operatorAccess('primary', null, null, null, 60)
        assertEquals('Malformed Jenkins access response', malformed.message)
        Map badItems = adapter([], [[code: 200, body: JsonOutput.toJson([status: 'ok', items: ['x']]), error: '']])
            .operatorAccess('primary', null, null, null, 60)
        assertEquals('Malformed Jenkins access response', badItems.message)
        Map server = adapter([], [[code: 500, body: '', error: '']]).operatorAccess('primary', null, null, null, 60)
        assertEquals('Jenkins returned HTTP 500', server.message)
        List<Map> calls = []
        Map missing = adapter(calls, [ok([items: []])]).operatorAccess('missing', null, null, null, 60)
        assertTrue(missing.message.contains("Controller 'missing' not found"))
        assertEquals([], calls)
    }

    void testAccessGrantPreviewRunsPlanOnly() {
        writeProperties(adminProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adapter(calls, [ok([
            login: 'user1', found: true, groups: 0,
            items: [[kind: 'role', role_type: 'project', role_name: 'TeamA', members_before: ['USER:user2'],
                     change: '+USER:user1', applied: false, dry_run: true]]
        ])])
        Map report = adapter.operatorAccessChange('access-grant', 'primary', 'user1', 'project:TeamA', [], null, false, 60)
        assertEquals(Status.READY, report.status)
        assertEquals('Grant of project:TeamA for user1 planned; rerun with --apply', report.message)
        assertEquals(1, calls.size())
        Map sent = params(calls[0].form.script.toString())
        assertEquals('plan', sent.mode)
        assertEquals('grant', sent.operation)
        assertEquals(['hudson.model.Hudson.Administer', 'hudson.model.Hudson.RunScripts'], sent.forbidden)
        assertTrue(report.items[0].dry_run)
    }

    void testAccessGrantApplyVerifiesAfterPlan() {
        writeProperties(adminProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adapter(calls, [
            ok([items: [[kind: 'matrix', scope: 'global', sid: 'USER:user1', change: ['+hudson.model.Item.Read'], dry_run: true]]]),
            ok([items: [[kind: 'matrix', scope: 'global', sid: 'USER:user1', change: ['+hudson.model.Item.Read'],
                         permissions_after: ['hudson.model.Item.Read'], applied: true, dry_run: false, verified: true]]])
        ])
        Map report = adapter.operatorAccessChange(
            'access-grant', 'primary', 'user1', null, ['hudson.model.Item.Read'], null, true, 60
        )
        assertEquals(Status.READY, report.status)
        assertEquals('Granted hudson.model.Item.Read for user1; verified', report.message)
        assertEquals(['plan', 'apply'], calls.collect { params(it.form.script.toString()).mode })
        Map rendered = (Map) new JsonSlurper().parseText(
            JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository))
        )
        assertTrue(rendered.items[0].verified)
    }

    void testAccessChangeStopsWhenPlanRefusesOrVerifyFails() {
        writeProperties(adminProperties())
        List<Map> calls = []
        Map refused = adapter(calls, [[code: 200, body: failure('already_granted'), error: '']])
            .operatorAccessChange('access-grant', 'primary', 'user1', 'project:TeamA', [], null, true, 60)
        assertEquals("User 'user1' already granted project:TeamA", refused.message)
        assertEquals(1, calls.size())
        Map failed = adapter([], [
            ok([items: [[kind: 'role', change: '-USER:user1', dry_run: true]]]),
            [code: 200, body: failure('verify_failed', [items: [[kind: 'role', applied: true, verified: false]]]), error: '']
        ]).operatorAccessChange('access-revoke', 'primary', 'user1', 'project:TeamA', [], null, true, 60)
        assertEquals(Status.ERROR, failed.status)
        assertEquals('Change saved but verification failed for project:TeamA', failed.message)
        assertEquals(false, failed.items[0].verified)
        assertEquals(new ExitCodes(repository).systemError, exitCode(failed))
    }

    void testAccessRevokeRefusals() {
        writeProperties(adminProperties())
        Map cases = [
            (failure('not_granted')): "User 'user1' has no direct user entry in project:TeamA",
            (failure('group_entry', [via: 'group:team-a'])):
                "User 'user1' holds project:TeamA only via group:team-a; change that entry in Jenkins",
            (failure('self_revoke')): "Refused: 'user1' is the account this tool authenticates as",
            (failure('revoke_unsupported', [strategy: 'global-matrix'])):
                'access-revoke supports role-based controllers only; controller uses global-matrix',
            (failure('user_not_found')): "User 'user1' not found in security realm",
            (failure('permission_forbidden', [permissions: ['hudson.model.Hudson.Administer']])):
                'Refused: forbidden permission hudson.model.Hudson.Administer'
        ]
        cases.each { String body, String message ->
            Map report = adapter([], [[code: 200, body: body, error: '']])
                .operatorAccessChange('access-revoke', 'primary', 'user1', 'project:TeamA', [], null, false, 60)
            assertEquals(Status.ERROR, report.status)
            assertEquals(message, report.message)
            assertEquals(new ExitCodes(repository).userError, exitCode(report))
        }
    }

    void testAccessChangeBlockedWithoutAdminActions() {
        writeProperties(defaultProperties())
        List<Map> calls = []
        Map report = adapter(calls, [ok([items: []])])
            .operatorAccessChange('access-grant', 'primary', 'user1', 'project:TeamA', [], null, true, 60)
        assertEquals(Status.BLOCKED, report.status)
        assertEquals("Admin actions disabled for controller 'primary'; set primary.admin_actions=true", report.message)
        assertEquals([], calls)
        shouldFail(IllegalArgumentException) {
            adapter(calls, [ok([items: []])])
                .operatorAccessChange('access-grant', 'primary', 'user1', 'team', [], null, false, 60)
        }
        assertEquals([], calls)
    }

    void testCommandLineValidatesAccessTargets() {
        writeProperties(adminProperties())
        Map expectations = [
            'access-grant': [
                [['primary', 'user1'], 'access-grant requires exactly one of --role or --permission'],
                [['primary', 'user1', '--role', 'project:TeamA', '--permission', 'hudson.model.Item.Read'],
                 'access-grant requires exactly one of --role or --permission'],
                [['primary', 'user1', '--role', 'project:TeamA', '--item', 'Folder1'],
                 'access-grant --item requires --permission'],
                [['primary', 'bad login!', '--role', 'project:TeamA'], "Invalid login: 'bad login!'"],
                [['primary', 'user1', '--role', 'team'], "Invalid --role: 'team'"]
            ],
            'access-revoke': [
                [['primary', 'user1'], 'access-revoke requires --role'],
                [['primary', 'user1', '--permission', 'hudson.model.Item.Read'], 'Unknown option']
            ],
            'access': [
                [['primary', '--role', 'project:TeamA', '--item', 'Folder1'], 'access accepts --role or --item, not both']
            ]
        ]
        expectations.each { String action, List cases ->
            cases.each { List entry ->
                Map result = captureStreams {
                    JenkinsCommands.run(
                        action,
                        new ArrayList<String>((List<String>) entry[0]),
                        repository,
                        new FrameworkPaths(workspace),
                        ConfigLoader.load(workspace),
                        { false }
                    )
                }
                assertEquals("${action} ${entry[0]}", new ExitCodes(repository).userError, result.code)
                assertTrue("${action} ${entry[0]}: ${result.err}", result.err.contains(entry[1].toString()))
            }
        }
    }

    private JenkinsAdapter adapter(List<Map> calls, List<Map> responses) {
        ReadOnlyHttp readHttp = new ReadOnlyHttp()
        readHttp.requestHandler = { method, url, headers, timeout -> [code: 404, body: '', error: ''] }
        FormHttp formHttp = new FormHttp()
        formHttp.requestHandler = { url, headers, form, timeout, maxCharacters ->
            calls << [url: url, form: form, max: maxCharacters]
            responses[Math.min(calls.size(), responses.size()) - 1]
        }
        new JenkinsAdapter(
            new FrameworkPaths(workspace),
            new ReadOnlyHttp(),
            [:],
            repository,
            ConfigLoader.load(workspace),
            new ReadOnlyProcess(new Redaction(repository)),
            null,
            new JenkinsScriptConsoleClient(readHttp, formHttp)
        )
    }

    private static Map ok(Map body) {
        [code: 200, body: JsonOutput.toJson(context() + [status: 'ok'] + body), error: '']
    }

    private static String failure(String code, Map extra = [:]) {
        JsonOutput.toJson(context() + [status: 'error', code: code] + extra)
    }

    private static Map context() {
        [
            strategy: 'role-based', strategy_class: ROLE_STRATEGY, realm: LDAP_REALM,
            item: null, login: null, found: null, display_name: null, groups: null
        ]
    }

    private static Map params(String script) {
        String encoded = (script =~ /decode\('([A-Za-z0-9+\/=]+)'\)/)[0][1]
        (Map) new JsonSlurper().parseText(new String(Base64.decoder.decode(encoded), StandardCharsets.UTF_8))
    }

    private int exitCode(Map payload) {
        JenkinsOperatorReport.exitCodeFor(JenkinsOperatorReport.fromPayload(payload), new ExitCodes(repository))
    }

    private void writeProperties(String content) {
        new File(workspace, 'integrations/jenkins/jenkins.properties').setText(content, 'UTF-8')
    }

    private static String defaultProperties() {
        'primary.url=https://jenkins.example\nprimary.user=bot\nprimary.token=secret-token\n'
    }

    private static String adminProperties() {
        defaultProperties() + 'primary.admin_actions=true\n'
    }

    private static Map captureStreams(Closure<Integer> operation) {
        PrintStream originalOut = System.out
        PrintStream originalErr = System.err
        ByteArrayOutputStream out = new ByteArrayOutputStream()
        ByteArrayOutputStream err = new ByteArrayOutputStream()
        try {
            System.setOut(new PrintStream(out))
            System.setErr(new PrintStream(err))
            int code = operation.call()
            return [code: code, out: out.toString('UTF-8'), err: err.toString('UTF-8')]
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
    }
}
