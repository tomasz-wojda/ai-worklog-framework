package ai.worklog.framework

import ai.worklog.framework.adapters.JenkinsAdapter
import ai.worklog.framework.adapters.BinaryDownloadClient
import ai.worklog.framework.adapters.FormHttp
import ai.worklog.framework.adapters.JenkinsScriptConsoleClient
import ai.worklog.framework.adapters.PropertiesSupport
import ai.worklog.framework.adapters.ReadOnlyHttp
import ai.worklog.framework.adapters.ReadOnlyProcess
import ai.worklog.framework.commands.JenkinsCommands
import ai.worklog.framework.core.ConfigLoader
import ai.worklog.framework.core.ExitCodes
import ai.worklog.framework.core.FrameworkPaths
import ai.worklog.framework.core.JsonFiles
import ai.worklog.framework.core.Redaction
import ai.worklog.framework.core.Status
import ai.worklog.framework.jenkins.JenkinsOperatorReport
import ai.worklog.framework.jenkins.JenkinsCredentialSecretScript
import ai.worklog.framework.jenkins.JenkinsScriptGuard
import ai.worklog.framework.jenkins.JenkinsScriptSource
import ai.worklog.framework.jenkins.JenkinsVersioning
import ai.worklog.framework.reconciliation.Observation
import ai.worklog.framework.reconciliation.ReconciliationComparators
import ai.worklog.framework.reconciliation.ReconciliationEngine
import groovy.json.JsonSlurper
import groovy.test.GroovyTestCase

class JenkinsOperatorTest extends GroovyTestCase {
    private File repository
    private File workspace
    private File home
    private String originalTestHome

    void setUp() {
        repository = new File('..').canonicalFile
        workspace = File.createTempDir('ai-worklog-jenkins-', '-test')
        home = File.createTempDir('ai-worklog-jenkins-home-', '-test')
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

    void testEncodeJobPathNested() {
        assertEquals('job/folder/job/sub/job/job', JenkinsAdapter.encodeJobPath('folder/sub/job'))
    }

    void testControllerPublicInfoRedactsSecrets() {
        writeProperties('primary.url=https://jenkins.example\nprimary.user=bot\nprimary.token=secret-token\n')
        Map controllers = PropertiesSupport.controllers(new File(workspace, 'integrations/jenkins/jenkins.properties'))
        List publicInfo = JenkinsAdapter.controllerPublicInfo(controllers)
        assertEquals(
            [[id: 'primary', url: 'https://jenkins.example', has_user: true, has_token: true, run_scripts: false, admin_actions: false]],
            publicInfo
        )
        assertFalse JsonOutputWrapper.json(publicInfo).contains('secret-token')
        assertFalse JsonOutputWrapper.json(publicInfo).contains('bot')
    }

    void testOperatorControllersNoNetwork() {
        writeProperties('alpha.url=https://a.example\nalpha.user=u\nalpha.token=t\n')
        Map report = adapterWithMocks([:]).operatorControllers()
        assertEquals(Status.READY, report.status)
        assertEquals('alpha', report.items[0].id)
        assertNotNull report.fetched_at
    }

    void testOperatorControllersBlockedWithoutProperties() {
        Map report = adapterWithMocks([:]).operatorControllers()
        assertEquals(Status.BLOCKED, report.status)
        assertEquals(3, exitCode(report))
    }

    void testOperatorHealthQuietingDown() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            assert url.startsWith('https://jenkins.example/api/json')
            [code: 200, body: '{"mode":"NORMAL","quietingDown":true,"numExecutors":2,"nodeDescription":"controller"}', error: '']
        }
        Map report = adapter.operatorHealth('primary', 5)
        assertEquals(Status.DEGRADED, report.status)
        assertTrue report.items[0].quieting_down
        assertEquals(0, exitCode(report))
    }

    void testOperatorHealthReportsCoreVersionFromHeader() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        String body = '{"mode":"NORMAL","quietingDown":false,"numExecutors":2,"nodeDescription":"controller"}'
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 200, body: body, error: '', headers: ['x-jenkins': '2.516.3']]
        }
        Map report = adapter.operatorHealth('primary', 5)
        assertEquals(Status.READY, report.status)
        assertEquals('2.516.3', report.core_version)
        String human = JenkinsOperatorReport.fromPayload(report).renderHuman(new Redaction(repository))
        assertTrue(human.contains('  Jenkins core: 2.516.3'))
        assertTrue(JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('"core_version": "2.516.3"'))

        adapter.http.requestHandler = { method, url, headers, timeout -> [code: 200, body: body, error: ''] }
        Map bare = adapter.operatorHealth('primary', 5)
        assertFalse(bare.containsKey('core_version'))
        assertFalse(JenkinsOperatorReport.fromPayload(bare).renderHuman(new Redaction(repository)).contains('Jenkins core'))
    }

    void testOperatorHealthMissingController() {
        Map report = adapterWithMocks([:]).operatorHealth('missing', 5)
        assertEquals(Status.ERROR, report.status)
    }

    void testOperatorHealthMalformedResponse() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout -> [code: 200, body: '[]', error: ''] }
        Map report = adapter.operatorHealth('primary', 5)
        assertEquals(Status.ERROR, report.status)
        assertEquals(2, exitCode(report))
    }

    void testOperatorHealthAccessBlocked() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout -> [code: 403, body: '', error: ''] }
        Map report = adapter.operatorHealth('primary', 5)
        assertEquals(Status.BLOCKED, report.status)
    }

    void testValidateJobNameAllowsLeadingUnderscore() {
        JenkinsAdapter.validateJobName('_seed')
        shouldFail(IllegalArgumentException) {
            JenkinsAdapter.validateJobName('../bad')
        }
    }

    void testValidateJobNameAllowsLeadingTilde() {
        JenkinsAdapter.validateJobName('~seed-job')
    }

    void testOperatorJobRecentBuildLimit() {
        writeProperties(defaultProperties())
        List<String> captured = []
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            captured << url
            [code: 200, body: '''
            {
              "name": "Demo",
              "url": "https://jenkins.example/job/Demo/",
              "color": "blue",
              "buildable": true,
              "inQueue": false,
              "lastBuild": {"number": 3, "result": "SUCCESS", "timestamp": 1, "duration": 2, "building": false},
              "builds": [
                {"number": 3, "result": "SUCCESS", "timestamp": 1, "duration": 2, "building": false},
                {"number": 2, "result": "FAILURE", "timestamp": 1, "duration": 2, "building": false},
                {"number": 1, "result": "SUCCESS", "timestamp": 1, "duration": 2, "building": false}
              ]
            }
            ''', error: '']
        }
        Map report = adapter.operatorJob('primary', 'folder/sub/job', 2, false, 5)
        assertTrue captured[0].contains('job/folder/job/sub/job/job')
        assertEquals(2, report.items[0].recent_builds.size())
        assertEquals('blue', report.items[0].color)
    }

    void testOperatorJobParametersValuePresentOnly() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 200, body: '''
            {
              "name": "Demo",
              "url": "https://jenkins.example/job/Demo/",
              "color": "blue",
              "buildable": true,
              "inQueue": false,
              "actions": [{"parameterDefinitions": [{"name": "BRANCH"}, {"name": "API_TOKEN"}]}],
              "lastBuild": {
                "number": 1,
                "result": "SUCCESS",
                "actions": [{"parameters": [{"name": "BRANCH", "value": "main"}, {"name": "API_TOKEN", "value": "secret-value"}]}]
              },
              "builds": []
            }
            ''', error: '']
        }
        Map report = adapter.operatorJob('primary', 'Demo', 1, true, 5)
        List parameters = report.items[0].parameters
        assertTrue parameters.every { !it.containsKey('value') }
        assertEquals(['BRANCH', '***REDACTED***'] as Set, parameters.collect { it.name } as Set)
        assertFalse JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('secret-value')
    }

    void testOperatorPluginsRequiredBlocked() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 200, body: '{"plugins":[{"shortName":"workflow-job","version":"1.0","active":true,"enabled":true}]}', error: '']
        }
        Map report = adapter.operatorPlugins('primary', ['workflow-job', 'missing'], 5)
        assertEquals(Status.BLOCKED, report.status)
        assertEquals(['missing'], report.required.missing)
        assertEquals(3, exitCode(report))
    }

    void testOperatorPluginsSuccessExposesVerifiedRequirements() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [
                code: 200,
                body: '{"plugins":[{"shortName":"workflow-job","version":"1.0","active":true,"enabled":true}]}',
                error: ''
            ]
        }
        Map report = adapter.operatorPlugins('primary', ['workflow-job'], 5)
        assertEquals(Status.READY, report.status)
        assertEquals(
            [requested: ['workflow-job'], missing: [], inactive: []],
            report.required
        )
    }

    void testOperatorUnusedPluginsByDependencies() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        List<String> urls = []
        adapter.http.requestHandler = { method, url, headers, timeout ->
            urls << url
            [code: 200, body: JsonOutputWrapper.json([plugins: [
                [shortName: 'a', version: '1', active: true, enabled: true, dependencies: []],
                [shortName: 'b', version: '2', active: true, enabled: true,
                 dependencies: [[shortName: 'c', optional: false], [shortName: 'd', optional: true]]],
                [shortName: 'c', version: '3', active: true, enabled: true, dependencies: []],
                [shortName: 'd', version: '4', active: true, enabled: true, dependencies: []],
                [shortName: 'e', version: '5', active: false, enabled: false,
                 dependencies: [[shortName: 'f', optional: false]]],
                [shortName: 'f', version: '6', active: true, enabled: true, dependencies: []]
            ]]), error: '']
        }
        Map report = adapter.operatorUnusedPlugins('primary', false, 5)
        assertEquals(Status.READY, report.status)
        assertEquals(['a', 'b', 'e', 'f'], report.items*.short_name)
        assertEquals([mode: 'dependencies', installed: 6, candidates: 4], report.unused)
        assertEquals('4 of 6 plugins have no dependents; use --deep to check config usage', report.message)
        assertTrue(urls[0].contains('depth=2'))
        assertTrue(urls[0].contains('dependencies[shortName,optional]'))
        String human = JenkinsOperatorReport.fromPayload(report).renderHuman(new Redaction(repository))
        assertTrue(human.contains('  Unused: mode=dependencies, candidates=4 of 6'))
        assertSchemaUnused(report)
    }

    void testOperatorUnusedPluginsByDependenciesFailures() {
        writeProperties(defaultProperties())
        JenkinsAdapter forbidden = adapterWithMocks([:])
        forbidden.http.requestHandler = { method, url, headers, timeout -> [code: 403, body: '', error: ''] }
        assertEquals(Status.BLOCKED, forbidden.operatorUnusedPlugins('primary', false, 5).status)
        JenkinsAdapter malformed = adapterWithMocks([:])
        malformed.http.requestHandler = { method, url, headers, timeout -> [code: 200, body: '{"plugins":{}}', error: ''] }
        Map report = malformed.operatorUnusedPlugins('primary', false, 5)
        assertEquals(Status.ERROR, report.status)
        assertEquals('Malformed Jenkins response', report.message)
    }

    void testOperatorUnusedPluginsDeepFlagsPipelineSteps() {
        writeProperties(defaultProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adapterWithMocks([:], null, ldapClient(calls) {
            [code: 200, body: JsonOutputWrapper.json([
                status: 'ok', files_scanned: 42, truncated: false,
                plugins: [
                    usageRow('git', [], 3, []),
                    usageRow('greenballs', [], 0, []),
                    usageRow('scm-api', ['git'], 0, []),
                    usageRow('ssh-agent', [], 0, ['sshagent'])
                ]
            ]), error: '']
        })
        Map report = adapter.operatorUnusedPlugins('primary', true, 5)
        assertEquals(Status.READY, report.status)
        assertEquals(['greenballs', 'ssh-agent'], report.items*.short_name)
        assertEquals([false, true], report.items*.steps_unverifiable)
        assertEquals(['sshagent'], report.items[1].pipeline_steps)
        assertEquals(
            [mode: 'deep', installed: 4, candidates: 2, steps_unverifiable: 1, files_scanned: 42],
            report.unused
        )
        assertEquals('2 unused plugin candidates (1 provide Pipeline steps that Jenkinsfiles in SCM may use)', report.message)
        assertTrue(calls[0].form.script.toString().contains('int filesMax = 20000'))
        assertEquals(4194304, calls[0].max)
        Map rendered = (Map) new JsonSlurper().parseText(
            JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository))
        )
        assertEquals([false, true], rendered.items*.steps_unverifiable)
        String human = JenkinsOperatorReport.fromPayload(report).renderHuman(new Redaction(repository))
        assertTrue(human.contains('  Unused: mode=deep, candidates=2 of 4, steps_unverifiable=1, files_scanned=42'))
        assertSchemaUnused(report)
    }

    void testOperatorUnusedPluginsDeepTruncatedAndFailures() {
        writeProperties(defaultProperties())
        JenkinsAdapter truncated = adapterWithMocks([:], null, ldapClient([]) {
            [code: 200, body: JsonOutputWrapper.json([
                status: 'ok', files_scanned: 20000, truncated: true, plugins: [usageRow('a', [], 0, [])]
            ]), error: '']
        })
        Map partial = truncated.operatorUnusedPlugins('primary', true, 5)
        assertEquals(Status.DEGRADED, partial.status)
        assertTrue(partial.message.endsWith('; config scan truncated at 20000 files'))
        Map cases = [
            (JsonOutputWrapper.json([status: 'error', code: 'scan_failed', exception_class: 'java.io.IOException'])):
                'Plugin usage scan failed: java.io.IOException',
            'not json': 'Malformed Jenkins plugin usage response',
            (JsonOutputWrapper.json([status: 'ok', files_scanned: 1, truncated: false, plugins: [[short_name: 'a']]])):
                'Malformed Jenkins plugin usage response'
        ]
        cases.each { String body, String message ->
            JenkinsAdapter adapter = adapterWithMocks([:], null, ldapClient([]) { [code: 200, body: body, error: ''] })
            Map report = adapter.operatorUnusedPlugins('primary', true, 5)
            assertEquals(Status.ERROR, report.status)
            assertEquals(message, report.message)
        }
        JenkinsAdapter failed = adapterWithMocks([:], null, ldapClient([]) { [code: 500, body: '', error: ''] })
        assertEquals('Jenkins returned HTTP 500', failed.operatorUnusedPlugins('primary', true, 5).message)
        JenkinsAdapter forbidden = adapterWithMocks([:], null, ldapClient([]) { [code: 403, body: '', error: ''] })
        assertEquals(Status.BLOCKED, forbidden.operatorUnusedPlugins('primary', true, 5).status)
        Map unknown = adapterWithMocks([:], null, ldapClient([]) { [code: 200, body: '{}', error: ''] })
            .operatorUnusedPlugins('missing', true, 5)
        assertTrue(unknown.message.contains("Controller 'missing' not found"))
    }

    private static Map usageRow(String name, List<String> dependents, int references, List<String> steps) {
        [short_name: name, version: '1.0', active: true, enabled: true,
         dependents: dependents, config_references: references, pipeline_steps: steps]
    }

    private void assertSchemaUnused(Map report) {
        Map schema = (Map) JsonFiles.read(new File(repository, 'schemas/jenkins-operator-report.schema.json'), [:])
        Map properties = (Map) schema['properties']
        Map unusedSchema = (Map) properties['unused']
        Map unusedProperties = (Map) unusedSchema['properties']
        Map rendered = (Map) new JsonSlurper().parseText(
            JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository))
        )
        assertEquals([], (rendered.keySet() - properties.keySet()).toList())
        assertTrue(rendered.unused.keySet().containsAll((List) unusedSchema['required']))
        assertEquals([], (rendered.unused.keySet() - unusedProperties.keySet()).toList())
        assertTrue(rendered.unused.mode in (List) unusedProperties['mode']['enum'])
        rendered.unused.findAll { it.key != 'mode' }.each { assertTrue(it.value instanceof Integer && it.value >= 0) }
    }

    void testJenkinsVersionVectors() {
        Map vectors = (Map) JsonFiles.read(
            new File(repository, 'shared/jenkins-version-vectors.json'),
            [:]
        )
        vectors.comparisons.each { item ->
            int actual = JenkinsVersioning.compare(
                item.left.toString(),
                item.right.toString()
            )
            assertEquals(item.expected as int, actual <=> 0)
        }
        vectors.warnings.each { item ->
            assertEquals(
                item.expected as boolean,
                JenkinsVersioning.warningMatches(
                    [versions: [[pattern: item.pattern]]],
                    item.version.toString()
                )
            )
        }
    }

    void testOperatorPluginVulnerabilitiesClassifiesAllStatuses() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout, maxCharacters ->
            if (url.contains('/pluginManager/api/json')) {
                return [
                    code: 200,
                    body: JsonOutputWrapper.json([
                        plugins: [
                            'fixable',
                            'unfixable',
                            'core-blocked',
                            'dependency-blocked'
                        ].collect { name ->
                            [
                                shortName: name,
                                version: '1.0',
                                active: true,
                                enabled: true
                            ]
                        }
                    ]),
                    error: '',
                    headers: ['x-jenkins': '2.500']
                ]
            }
            List names = [
                'fixable',
                'unfixable',
                'core-blocked',
                'dependency-blocked'
            ]
            Map updateCenter = [
                updateCenterVersion: '2026-09-22',
                warnings: names.withIndex().collect { name, index ->
                    [
                        id: "SECURITY-${index + 1}",
                        type: 'plugin',
                        name: name,
                        message: "${name} issue",
                        url: "https://advisory.example/#SECURITY-${index + 1}",
                        versions: [[pattern: '1[.]0', lastVersion: '1.0']]
                    ]
                },
                plugins: [
                    fixable: [version: '2.0', requiredCore: '2.400'],
                    unfixable: [version: '1.0', requiredCore: '2.400'],
                    'core-blocked': [version: '2.0', requiredCore: '2.600'],
                    'dependency-blocked': [
                        version: '2.0',
                        requiredCore: '2.400',
                        dependencies: [[
                            name: 'missing-dependency',
                            version: '3.0',
                            optional: false
                        ]]
                    ]
                ]
            ]
            [
                code: 200,
                body: JsonOutputWrapper.json(updateCenter),
                error: '',
                headers: [:]
            ]
        }
        Map report = adapter.operatorPluginVulnerabilities(
            'primary',
            [],
            [],
            5
        )
        Map statuses = report.items.collectEntries {
            [(it.short_name): it.remediation_status]
        }
        assertEquals(Status.READY, report.status)
        assertEquals([
            'core-blocked': 'BLOCKED',
            'dependency-blocked': 'BLOCKED',
            fixable: 'REMEDIABLE',
            unfixable: 'UNFIXABLE'
        ], statuses)
        assertEquals(4, report.summary.affected)
    }

    void testOperatorCredentialsProjection() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            assert url.contains('/credentials/store/system/domain/_/')
            [code: 200, body: '''
            {
              "credentials": [{
                "id": "github-token",
                "typeName": "StringCredentialsImpl",
                "displayName": "github-token",
                "description": "GitHub token",
                "secretValue": "must-not-appear"
              }]
            }
            ''', error: '']
        }
        Map report = adapter.operatorCredentials('primary', '_', 5)
        Map item = report.items[0]
        assertEquals(['id', 'type_name', 'display_name', 'description'] as Set, item.keySet())
        assertEquals('_', report.domain)
        assertFalse JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('must-not-appear')
    }

    void testCredentialSecretScriptEncodesInputsAndSupportsSecretShapes() {
        String domain = "domain'; println 'unsafe"
        String credentialId = "id'; println 'unsafe"
        String script = JenkinsCredentialSecretScript.render(
            domain,
            credentialId,
            1024
        )
        assertFalse(script.contains(domain))
        assertFalse(script.contains(credentialId))
        assertTrue(script.contains('hudson.util.Secret'))
        assertTrue(script.contains('SecretBytes'))
        assertTrue(script.contains('InputStream'))
        assertTrue(script.contains('KeyStore'))
        assertTrue(script.contains('Character.isISOControl'))
        assertTrue(script.contains('unsupported_credential_type'))
        assertTrue(script.contains('get.*(secret|password|passphrase'))
    }

    void testCredentialSecretScriptExtractsPluginTextAndBinaryValues() {
        String script = JenkinsCredentialSecretScript.render(
            '_',
            'credential-1',
            1024
        )
            .replace(
                'import com.cloudbees.plugins.credentials.SystemCredentialsProvider\n',
                ''
            )
            .replace(
                'def provider = SystemCredentialsProvider.getInstance()',
                'def provider = binding.getVariable("provider")'
            )
        Binding binding = new Binding([
            provider: new FakeCredentialProvider(
                new FakeCredential('credential-1')
            )
        ])
        Map captured = captureStreams {
            new GroovyShell(binding).evaluate(script)
            0
        }
        assertEquals(0, captured.code)
        Map payload = (Map) new JsonSlurper().parseText(captured.out)
        assertEquals(payload.toString(), 'ok', payload.status)
        assertEquals('credential-1', payload.id)
        Map components = payload.components.collectEntries {
            [(it.name): it]
        }
        assertEquals('plain-secret', components.secretToken.value)
        assertEquals('text', components.secretToken.encoding)
        assertEquals(
            'YmFkG3NlY3JldA==',
            components.password.value
        )
        assertEquals('base64', components.password.encoding)
        assertEquals('AAEC', components.content.value)
        assertEquals('base64', components.content.encoding)
        assertEquals('private-one', components['privateKeys[0]'].value)
        assertEquals('private-two', components['privateKeys[1]'].value)
    }

    void testScriptConsoleClientUsesCrumbAndFormPost() {
        ReadOnlyHttp readHttp = new ReadOnlyHttp()
        readHttp.requestHandler = { method, url, headers, timeout ->
            assertEquals('GET', method)
            assertTrue(url.endsWith('/crumbIssuer/api/json'))
            assertTrue(headers.Authorization.toString().startsWith('Basic '))
            [
                code: 200,
                body: '{"crumbRequestField":"Jenkins-Crumb","crumb":"crumb-1"}',
                error: ''
            ]
        }
        FormHttp formHttp = new FormHttp()
        formHttp.requestHandler = {
            url,
            headers,
            form,
            timeout,
            maxCharacters ->
            assertTrue(url.endsWith('/scriptText'))
            assertEquals('crumb-1', headers['Jenkins-Crumb'])
            assertEquals('println 1', form.script)
            assertEquals(2048, maxCharacters)
            [code: 200, body: '{"status":"ok"}', error: '']
        }
        Map response = new JenkinsScriptConsoleClient(
            readHttp,
            formHttp
        ).execute(
            'https://jenkins.example/',
            'bot',
            'secret-token',
            'println 1',
            5,
            2048
        )
        assertEquals(200, response.code)
    }

    void testOperatorCredentialSecretReturnsLabelledComponents() {
        writeProperties(defaultProperties())
        JenkinsScriptConsoleClient client = scriptClient {
            [
                code: 200,
                body: JsonOutputWrapper.json([
                    status: 'ok',
                    id: 'credential-1',
                    credential_type:
                        'com.example.CustomCredential',
                    components: [
                        [
                            name: 'password',
                            encoding: 'text',
                            value: 'plain-secret'
                        ],
                        [
                            name: 'file',
                            encoding: 'base64',
                            value: 'AAEC'
                        ]
                    ]
                ]),
                error: ''
            ]
        }
        JenkinsAdapter adapter = adapterWithMocks(
            [:],
            null,
            client
        )
        Map report = adapter.operatorCredentialSecret(
            'primary',
            '_',
            'credential-1',
            5
        )
        assertEquals(Status.READY, report.status)
        assertEquals('credential-1', report.credential_id)
        assertEquals(
            ['password', 'file'],
            report.secret_components*.name
        )
        assertEquals(
            ['text', 'base64'],
            report.secret_components*.encoding
        )
    }

    void testOperatorCredentialSecretFailsClosedForUnsupportedType() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks(
            [:],
            null,
            scriptClient {
                [
                    code: 200,
                    body: '{"status":"error","code":"unsupported_credential_type"}',
                    error: ''
                ]
            }
        )
        Map report = adapter.operatorCredentialSecret(
            'primary',
            '_',
            'credential-1',
            5
        )
        assertEquals(Status.ERROR, report.status)
        assertEquals(
            'Credential type has no supported secret accessor',
            report.message
        )
    }

    void testOperatorCredentialSecretMapsAmbiguousAndOversizedErrors() {
        writeProperties(defaultProperties())
        [
            credential_ambiguous:
                "Credential 'credential-1' is ambiguous",
            secret_too_large:
                'Credential secret exceeds the terminal output limit',
            extraction_failed:
                'Credential secret extraction failed'
        ].each { code, message ->
            JenkinsAdapter adapter = adapterWithMocks(
                [:],
                null,
                scriptClient {
                    [
                        code: 200,
                        body: JsonOutputWrapper.json([
                            status: 'error',
                            code: code
                        ]),
                        error: ''
                    ]
                }
            )
            Map report = adapter.operatorCredentialSecret(
                'primary',
                '_',
                'credential-1',
                5
            )
            assertEquals(Status.ERROR, report.status)
            assertEquals(message, report.message)
        }
    }

    void testOperatorCredentialSecretRejectsMalformedSecretPayload() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks(
            [:],
            null,
            scriptClient {
                [
                    code: 200,
                    body: JsonOutputWrapper.json([
                        status: 'ok',
                        id: 'credential-1',
                        credential_type: 'com.example.Credential',
                        components: [[
                            name: 'password\u001B',
                            encoding: 'text',
                            value: 'must-not-appear'
                        ]]
                    ]),
                    error: ''
                ]
            }
        )
        Map report = adapter.operatorCredentialSecret(
            'primary',
            '_',
            'credential-1',
            5
        )
        assertEquals(Status.ERROR, report.status)
        assertEquals(
            'Malformed Jenkins credential response',
            report.message
        )
        assertFalse(report.message.contains('must-not-appear'))
    }

    void testOperatorCredentialSecretBlocksUnauthorizedScriptConsole() {
        writeProperties(defaultProperties())
        ReadOnlyHttp readHttp = new ReadOnlyHttp()
        readHttp.requestHandler = { method, url, headers, timeout ->
            [code: 403, body: 'forbidden-secret', error: '']
        }
        JenkinsAdapter adapter = adapterWithMocks(
            [:],
            null,
            new JenkinsScriptConsoleClient(
                readHttp,
                new FormHttp()
            )
        )
        Map report = adapter.operatorCredentialSecret(
            'primary',
            '_',
            'credential-1',
            5
        )
        assertEquals(Status.BLOCKED, report.status)
        assertFalse(report.message.contains('forbidden-secret'))
    }

    void testCredentialSecretCommandRequiresIdAndInteractiveTerminal() {
        writeProperties(defaultProperties())
        Map missingId = captureStreams {
            JenkinsCommands.run(
                'credentials',
                ['primary', '--show-secretValue'],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { true }
            )
        }
        assertEquals(1, missingId.code)
        assertTrue(missingId.err.contains('requires --id'))
        Map nonInteractive = captureStreams {
            JenkinsCommands.run(
                'credentials',
                [
                    'primary',
                    '--id',
                    'credential-1',
                    '--show-secretValue'
                ],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { false }
            )
        }
        assertEquals(1, nonInteractive.code)
        assertTrue(
            nonInteractive.err.contains('requires an interactive terminal')
        )
        Map idOnly = captureStreams {
            JenkinsCommands.run(
                'credentials',
                ['primary', '--id', 'credential-1'],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { true }
            )
        }
        assertEquals(1, idOnly.code)
        assertTrue(idOnly.err.contains('--id requires --show-secretValue'))
    }

    void testCredentialSecretCommandRejectsJsonWithoutNetwork() {
        writeProperties(defaultProperties())
        Map captured = captureStreams {
            JenkinsCommands.run(
                'credentials',
                [
                    'primary',
                    '--id',
                    'credential-1',
                    '--show-secretValue',
                    '--json'
                ],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { true }
            )
        }
        assertEquals(1, captured.code)
        assertTrue(captured.err.contains('cannot be combined with --json'))
        assertFalse(captured.out.trim().startsWith('{'))
    }

    void testCredentialSecretCommandRendersRawTerminalValues() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks(
            [:],
            null,
            scriptClient {
                [
                    code: 200,
                    body: JsonOutputWrapper.json([
                        status: 'ok',
                        id: 'credential-1',
                        credential_type:
                            'com.example.CustomCredential',
                        components: [
                            [
                                name: 'password',
                                encoding: 'text',
                                value: 'plain-secret'
                            ],
                            [
                                name: 'file',
                                encoding: 'base64',
                                value: 'AAEC'
                            ]
                        ]
                    ]),
                    error: ''
                ]
            }
        )
        Map captured = captureStreams {
            JenkinsCommands.run(
                'credentials',
                [
                    'primary',
                    '--domain',
                    '_',
                    '--id',
                    'credential-1',
                    '--show-secretValue'
                ],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { true },
                adapter
            )
        }
        assertEquals(0, captured.code)
        assertTrue(captured.out.contains('password (text):'))
        assertTrue(captured.out.contains('plain-secret'))
        assertTrue(captured.out.contains('file (base64):'))
        assertTrue(captured.out.contains('AAEC'))
    }

    void testOperatorSeedRecentFailure() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 200, body: '''
            {
              "name": "Seed",
              "url": "https://jenkins.example/job/Seed/",
              "color": "red",
              "buildable": true,
              "inQueue": false,
              "lastBuild": {"number": 4, "result": "FAILURE", "timestamp": 1, "duration": 2, "building": false},
              "builds": [{"number": 4, "result": "FAILURE", "timestamp": 1, "duration": 2, "building": false}]
            }
            ''', error: '']
        }
        Map report = adapter.operatorSeed('primary', 'Seed', 5, 3)
        assertEquals('seed', report.operation)
        assertTrue report.items[0].recent_failure
        assertEquals(Status.DEGRADED, report.status)
    }

    void testOperatorSyntaxCheckSuccess() {
        File script = new File(workspace, 'syntax_check.sh')
        script.setText('#!/bin/sh\nexit 0\n', 'UTF-8')
        script.setExecutable(true)
        File target = new File(workspace, 'Jenkinsfile.groovy')
        target.setText('pipeline { agent any; stages {} }', 'UTF-8')
        JsonFiles.write(new File(workspace, '.ai-worklog/config.json'), [
            adapters: [jenkins: [syntax_check_script: script.absolutePath]]
        ])
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.process.executeHandler = { command, timeout ->
            assert new File(command[0] as String).canonicalFile == script.canonicalFile
            [code: 0, out: 'SYNTAX OK', err: '']
        }
        Map report = adapter.operatorSyntaxCheck([target.absolutePath], 5)
        assertEquals(Status.READY, report.status)
    }

    void testOperatorSyntaxCheckMissingScript() {
        File target = new File(workspace, 'Jenkinsfile.groovy')
        target.setText('pipeline {}', 'UTF-8')
        Map report = adapterWithMocks([:]).operatorSyntaxCheck([target.absolutePath], 5)
        assertEquals(Status.BLOCKED, report.status)
    }

    void testOperatorSyntaxCheckTimeout() {
        File script = new File(workspace, 'syntax_check.sh')
        script.setText('#!/bin/sh\nexit 0\n', 'UTF-8')
        script.setExecutable(true)
        File target = new File(workspace, 'Jenkinsfile.groovy')
        target.setText('pipeline {}', 'UTF-8')
        JsonFiles.write(new File(workspace, '.ai-worklog/config.json'), [
            adapters: [jenkins: [syntax_check_script: script.absolutePath]]
        ])
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.process.executeHandler = { command, timeout -> [code: 124, out: '', err: 'Timed out'] }
        Map report = adapter.operatorSyntaxCheck([target.absolutePath], 1)
        assertEquals(Status.BLOCKED, report.status)
        assertEquals('Syntax check timed out', report.message)
    }

    void testReportJsonRedactsSecrets() {
        Map payload = [
            operation: 'job',
            controller: 'primary',
            fetched_at: '2026-01-01T00:00:00Z',
            status: Status.READY,
            items: [[token: 'abc123-secret-value']]
        ]
        String rendered = JenkinsOperatorReport.fromPayload(payload).renderJson(new Redaction(repository))
        assertFalse rendered.contains('abc123-secret-value')
    }

    void testHumanOutputFormat() {
        Map payload = [
            operation: 'health',
            controller: 'primary',
            fetched_at: '2026-01-01T00:00:00Z',
            status: Status.READY,
            message: 'Controller is reachable',
            items: [[mode: 'NORMAL', quieting_down: false]]
        ]
        String output = JenkinsOperatorReport.fromPayload(payload).renderHuman(new Redaction(repository))
        assertTrue output.startsWith('Jenkins health\n')
        assertTrue output.contains('  Controller: primary\n')
        assertTrue output.contains('  Fetched: 2026-01-01T00:00:00Z\n')
        assertTrue output.contains('  Status: ready\n')
        assertTrue output.contains('  Message: Controller is reachable\n')
        assertTrue output.contains("  - {'mode': 'NORMAL', 'quieting_down': False}\n")
    }

    void testHumanOutputRedactsEmbeddedSecrets() {
        Map payload = [
            operation: 'syntax-check',
            fetched_at: '2026-01-01T00:00:00Z',
            status: Status.ERROR,
            message: 'token=message-secret',
            items: [[stdout: 'password=output-secret']]
        ]
        String output = JenkinsOperatorReport.fromPayload(payload).renderHuman(new Redaction(repository))
        assertFalse output.contains('message-secret')
        assertFalse output.contains('output-secret')
        assertTrue output.contains('***REDACTED***')
    }

    void testObserveJenkinsEnrichedDetails() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = new JenkinsAdapter(new FrameworkPaths(workspace), new ReadOnlyHttp(), ReconciliationEngine.defaultRules())
        adapter.http.requestHandler = { method, url, headers, timeout ->
            assert url.contains('job/folder/job/job')
            [code: 200, body: '''
            {
              "color": "blue",
              "builds": [{"number": 10, "result": "SUCCESS", "timestamp": 100, "duration": 50, "building": false}],
              "lastBuild": {"number": 10, "result": "SUCCESS", "timestamp": 100, "duration": 50, "building": false}
            }
            ''', error: '']
        }
        Observation observation = adapter.observe(
            [builds: [[controller: 'primary', job: 'folder/job', number: 10, result: 'SUCCESS']]],
            [[controller: 'primary', job: 'folder/job']]
        )[0]
        assertEquals(Status.READY, observation.status)
        assertEquals('blue', observation.details.color)
        assertTrue observation.details.fetched_at.endsWith('Z')
        assertEquals(100, observation.details.last_build.timestamp)
        assertFalse observation.details.last_build.building
    }

    void testObserveUnresolvedContradiction() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = new JenkinsAdapter(new FrameworkPaths(workspace), new ReadOnlyHttp(), ReconciliationEngine.defaultRules())
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 404, body: '{"error":"not found"}', error: '']
        }
        List<Observation> observations = adapter.observe(
            [builds: [[controller: 'primary', job: 'Missing_Job', number: 1, result: 'SUCCESS']]],
            [[controller: 'primary', job: 'Missing_Job']]
        )
        assertEquals(Status.DEGRADED, observations[0].status)
        List contradictions = ReconciliationComparators.compareState(
            [builds: [[job: 'Missing_Job', number: 1, result: 'SUCCESS']]],
            observations,
            ReconciliationEngine.defaultRules()
        )
        assertEquals('jenkins_job_unresolved', contradictions[0].code)
    }

    void testCliControllersJson() {
        writeProperties('primary.url=https://jenkins.example\nprimary.user=bot\nprimary.token=secret\n')
        int code = JenkinsCommands.run('controllers', ['--json'], repository, new FrameworkPaths(workspace), ConfigLoader.load(workspace))
        assertEquals(0, code)
    }

    void testCliInvalidControllerExitCode() {
        int code = JenkinsCommands.run('health', ['../bad'], repository, new FrameworkPaths(workspace), ConfigLoader.load(workspace))
        assertEquals(1, code)
    }

    void testCliInvalidJobJsonEnvelope() {
        writeProperties(defaultProperties())
        int code = JenkinsCommands.run('job', ['primary', '../bad', '--json'], repository, new FrameworkPaths(workspace), ConfigLoader.load(workspace))
        assertEquals(1, code)
    }

    void testOperatorNodesProjection() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            assert url.contains('/computer/api/json')
            [code: 200, body: '''
            {
              "computer": [{
                "displayName": "agent-1",
                "description": "Linux agent",
                "numExecutors": 2,
                "idle": false,
                "offline": false,
                "temporarilyOffline": false,
                "busyExecutors": 1,
                "assignedLabels": [{"name": "linux"}, {"name": "docker"}],
                "monitorData": {"secret": "must-not-appear"},
                "executors": [{"currentExecutable": {"secret": "hidden"}}]
              }]
            }
            ''', error: '']
        }
        Map report = adapter.operatorNodes('primary', 5)
        Map item = report.items[0]
        assertEquals(['display_name', 'description', 'num_executors', 'idle', 'offline', 'temporarily_offline', 'busy_executors', 'assigned_labels'] as Set, item.keySet())
        assertEquals(['docker', 'linux'], item.assigned_labels)
        assertFalse JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('must-not-appear')
        assertEquals(Status.READY, report.status)
    }

    void testOperatorQueueLimitAndSort() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            assert url.contains('/queue/api/json')
            [code: 200, body: '''
            {
              "items": [
                {"id": 2, "why": "Waiting", "stuck": false, "inQueueSince": 200, "blocked": false, "buildable": true,
                 "task": {"name": "Beta", "url": "https://jenkins.example/job/Beta/", "color": "blue"},
                 "actions": [{"parameters": [{"name": "TOKEN", "value": "secret"}]}]},
                {"id": 1, "why": "Blocked", "stuck": true, "inQueueSince": 100, "blocked": true, "buildable": false,
                 "task": {"name": "Alpha", "url": "https://jenkins.example/job/Alpha/", "color": "red"}}
              ]
            }
            ''', error: '']
        }
        Map report = adapter.operatorQueue('primary', 1, 5)
        assertEquals(1, report.items.size())
        assertEquals(1, report.items[0].id)
        assertEquals(Status.DEGRADED, report.status)
        assertFalse JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('secret')
    }

    void testOperatorQueueEmptyReady() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 200, body: '{"items": []}', error: '']
        }
        Map report = adapter.operatorQueue('primary', 50, 5)
        assertEquals(Status.READY, report.status)
        assertEquals([], report.items)
        assertEquals(0, exitCode(report))
    }

    void testOperatorJobsBrowseAndQuery() {
        writeProperties(defaultProperties())
        List<String> captured = []
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            captured << url
            if (url.contains('/api/json?tree=') && !url.contains('/job/')) {
                return [code: 200, body: '''
                {
                  "jobs": [
                    {"name": "Alpha", "url": "https://jenkins.example/job/Alpha/", "color": "blue", "buildable": true, "inQueue": false, "_class": "hudson.model.FreeStyleProject"},
                    {"name": "folder", "url": "https://jenkins.example/job/folder/", "color": "blue", "buildable": true, "inQueue": false, "_class": "com.cloudbees.hudson.plugins.folder.Folder"}
                  ]
                }
                ''', error: '']
            }
            if (url.contains('/job/folder/api/json')) {
                return [code: 200, body: '''
                {
                  "jobs": [
                    {"name": "Nested", "url": "https://jenkins.example/job/folder/job/Nested/", "color": "blue", "buildable": true, "inQueue": false, "_class": "hudson.model.FreeStyleProject"}
                  ]
                }
                ''', error: '']
            }
            [code: 404, body: '{}', error: '']
        }
        Map browse = adapter.operatorJobs('primary', null, null, 100, 5)
        assertEquals(['Alpha', 'folder/Nested'] as Set, browse.items.collect { it.full_path } as Set)
        Map filtered = adapter.operatorJobs('primary', null, 'nested', 100, 5)
        assertEquals(['folder/Nested'], filtered.items.collect { it.full_path })
        assertEquals('jobs', filtered.operation)
        assertEquals('nested', filtered.query)
    }

    void testOperatorJobsFolderNotFound() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 404, body: '{}', error: '']
        }
        Map report = adapter.operatorJobs('primary', 'missing', null, 100, 5)
        assertEquals(Status.ERROR, report.status)
        assertTrue report.message.contains("Folder 'missing' not found")
        assertEquals(1, exitCode(report))
    }

    void testOperatorJobsInvalidQuery() {
        writeProperties(defaultProperties())
        shouldFail(IllegalArgumentException) {
            adapterWithMocks([:]).operatorJobs('primary', null, 'a' * 129, 100, 5)
        }
    }

    void testOperatorArtifactsSelectors() {
        writeProperties(defaultProperties())
        List<String> captured = []
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            captured << url
            [code: 200, body: '''
            {
              "number": 7,
              "url": "https://jenkins.example/job/Demo/7/",
              "result": "SUCCESS",
              "artifacts": [
                {"fileName": "report.txt", "relativePath": "out/report.txt", "content": "secret-content"}
              ]
            }
            ''', error: '']
        }
        Map byNumber = adapter.operatorArtifacts('primary', 'Demo', '7', 5)
        assertTrue captured[0].contains('/job/Demo/7/api/json')
        assertEquals(7, byNumber.items[0].resolved_build_number)
        assertEquals('7', byNumber.build_selector)
        Map alias = adapter.operatorArtifacts('primary', 'Demo', 'last-successful', 5)
        assertTrue captured[1].contains('/lastSuccessfulBuild/api/json')
        assertFalse JenkinsOperatorReport.fromPayload(byNumber).renderJson(new Redaction(repository)).contains('secret-content')
    }

    void testOperatorArtifactsTruncated() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            List artifacts = (1..201).collect { idx ->
                [fileName: "file-${idx}.txt", relativePath: "out/file-${idx}.txt"]
            }
            [code: 200, body: groovy.json.JsonOutput.toJson([
                number: 1, url: 'https://jenkins.example/job/Demo/1/', result: 'SUCCESS', artifacts: artifacts
            ]), error: '']
        }
        Map report = adapter.operatorArtifacts('primary', 'Demo', '1', 5)
        assertEquals(Status.DEGRADED, report.status)
        assertEquals(200, report.items[0].artifacts.size())
        assertTrue report.items[0].truncated
        assertEquals(201, report.items[0].artifact_count)
    }

    void testDownloadArtifactNumericBuildWritesExpectedDestination() {
        List<String> downloads = []
        BinaryDownloadClient binary = binaryClient([1, 2, 3] as byte[], downloads)
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            [[fileName: 'report.bin', relativePath: 'out/report.bin']],
            7,
            binary
        )
        Map report = adapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.bin',
            true,
            false
        )
        File target = new File(workspace, 'tmp/services/jenkins/primary/Demo/7/out/report.bin')
        assertEquals(Status.READY, report.status)
        assertEquals([1, 2, 3], target.bytes.toList())
        assertEquals('tmp/services/jenkins/primary/Demo/7/out/report.bin', report.items[0].local_path)
        assertEquals(1, downloads.size())
    }

    void testDownloadArtifactAliasAndNestedPathsUseResolvedBuild() {
        List<String> downloads = []
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            [[fileName: 'result.zip', relativePath: 'dist/packages/result.zip']],
            42,
            binaryClient([4] as byte[], downloads)
        )
        Map report = adapter.operatorDownloadArtifact(
            'primary',
            'folder/sub/job',
            'last-successful',
            'dist/packages/result.zip',
            true,
            false
        )
        assertEquals(42, report.items[0].resolved_build_number)
        assertEquals(
            'tmp/services/jenkins/primary/folder/sub/job/42/dist/packages/result.zip',
            report.items[0].local_path
        )
        assertTrue(downloads[0].contains('/job/folder/job/sub/job/job/42/artifact/dist/packages/result.zip'))
    }

    void testDownloadArtifactMatchIsExactAndCaseSensitive() {
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            [[fileName: 'Report.txt', relativePath: 'out/Report.txt']],
            7,
            binaryClient([1] as byte[], [])
        )
        Map report = adapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.txt',
            false,
            false
        )
        assertEquals(Status.ERROR, report.status)
        assertEquals('Artifact not found: out/report.txt', report.message)
    }

    void testDownloadArtifactCanSelectBeyondReportLimit() {
        List artifacts = (1..201).collect { int index ->
            [fileName: "file-${index}.txt", relativePath: "out/file-${index}.txt"]
        }
        List<String> downloads = []
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            artifacts,
            7,
            binaryClient([1] as byte[], downloads)
        )
        Map report = adapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/file-201.txt',
            true,
            false
        )
        assertEquals(Status.READY, report.status)
        assertEquals(1, downloads.size())
    }

    void testDownloadArtifactDryRunDoesNotCreateOrFetchContent() {
        List<String> downloads = []
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            [[fileName: 'report.txt', relativePath: 'out/report.txt']],
            7,
            binaryClient([1] as byte[], downloads)
        )
        Map report = adapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.txt',
            false,
            false
        )
        assertEquals(Status.READY, report.status)
        assertTrue(report.items[0].dry_run)
        assertFalse(report.items[0].applied)
        assertEquals([], downloads)
        assertFalse(new File(workspace, 'tmp').exists())
    }

    void testDownloadArtifactRefusesExistingFileWithoutContentGet() {
        File target = new File(workspace, 'tmp/services/jenkins/primary/Demo/7/out/report.txt')
        target.parentFile.mkdirs()
        target.text = 'existing'
        List<String> downloads = []
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            [[fileName: 'report.txt', relativePath: 'out/report.txt']],
            7,
            binaryClient([1] as byte[], downloads)
        )
        Map report = adapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.txt',
            true,
            false
        )
        assertEquals(Status.ERROR, report.status)
        assertTrue(report.message.contains('already exists'))
        assertEquals([], downloads)
        assertEquals('existing', target.text)
    }

    void testDownloadArtifactForceReplacesExistingFile() {
        File target = new File(workspace, 'tmp/services/jenkins/primary/Demo/7/out/report.txt')
        target.parentFile.mkdirs()
        target.bytes = [9] as byte[]
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            [[fileName: 'report.txt', relativePath: 'out/report.txt']],
            7,
            binaryClient([1, 2] as byte[], [])
        )
        Map report = adapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.txt',
            true,
            true
        )
        assertEquals([1, 2], target.bytes.toList())
        assertTrue(report.items[0].replaced)
    }

    void testDownloadArtifactRejectsUnsafePaths() {
        ['/absolute', '../outside', 'out\\file', 'out//file', 'out/../file', "out/\u0000file"].each {
            String unsafe ->
            JenkinsAdapter adapter = adapterWithArtifactResponse(
                [[fileName: 'file', relativePath: unsafe]],
                7,
                binaryClient([1] as byte[], [])
            )
            shouldFail(IllegalArgumentException) {
                adapter.operatorDownloadArtifact('primary', 'Demo', '7', unsafe, false, false)
            }
        }
    }

    void testDownloadArtifactRejectsSymbolicLinkParent() {
        File outside = File.createTempDir('ai-worklog-download-outside-', '-test')
        try {
            File services = new File(workspace, 'tmp/services')
            services.mkdirs()
            java.nio.file.Files.createSymbolicLink(
                new File(services, 'jenkins').toPath(),
                outside.toPath()
            )
            JenkinsAdapter adapter = adapterWithArtifactResponse(
                [[fileName: 'report.txt', relativePath: 'out/report.txt']],
                7,
                binaryClient([1] as byte[], [])
            )
            assertTrue(shouldFail(IllegalArgumentException) {
                adapter.operatorDownloadArtifact(
                    'primary',
                    'Demo',
                    '7',
                    'out/report.txt',
                    false,
                    false
                )
            }.contains('symbolic link'))
        } finally {
            outside.deleteDir()
        }
    }

    void testDownloadArtifactReportJsonPreservesFieldsAndBooleans() {
        JenkinsAdapter adapter = adapterWithArtifactResponse(
            [[fileName: 'report.txt', relativePath: 'out/report.txt']],
            7,
            binaryClient([1] as byte[], [])
        )
        Map payload = adapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.txt',
            false,
            true
        )
        String json = JenkinsOperatorReport.fromPayload(payload).renderJson(new Redaction(repository))
        Map parsed = (Map) new JsonSlurper().parseText(json)
        assertEquals('download-artifact', parsed.operation)
        assertEquals(false, parsed.items[0].applied)
        assertEquals(true, parsed.items[0].dry_run)
        assertEquals(true, parsed.items[0].force)
        assertEquals('tmp/services/jenkins/primary/Demo/7/out/report.txt', parsed.items[0].local_path)
    }

    void testDownloadArtifactMapsAuthenticationAndSizeFailures() {
        BinaryDownloadClient blocked = new BinaryDownloadClient(requestHandler: { url, headers, timeout ->
            [code: 401, error: 'HTTP 401', content_length: -1]
        })
        JenkinsAdapter blockedAdapter = adapterWithArtifactResponse(
            [[fileName: 'report.txt', relativePath: 'out/report.txt']],
            7,
            blocked
        )
        Map blockedReport = blockedAdapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.txt',
            true,
            false
        )
        assertEquals(Status.BLOCKED, blockedReport.status)
        assertEquals(3, exitCode(blockedReport))

        BinaryDownloadClient oversized = new BinaryDownloadClient(requestHandler: { url, headers, timeout ->
            [
                code: 200,
                stream: new ByteArrayInputStream([1] as byte[]),
                content_length: 1073741825L
            ]
        })
        JenkinsAdapter oversizedAdapter = adapterWithArtifactResponse(
            [[fileName: 'report.txt', relativePath: 'out/report.txt']],
            7,
            oversized
        )
        Map oversizedReport = oversizedAdapter.operatorDownloadArtifact(
            'primary',
            'Demo',
            '7',
            'out/report.txt',
            true,
            false
        )
        assertEquals(Status.ERROR, oversizedReport.status)
        assertEquals(2, exitCode(oversizedReport))
        assertFalse(new File(workspace, 'tmp/services/jenkins/primary/Demo/7/out/report.txt').exists())
    }

    void testOperatorViewsListAndDetail() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            if (url.contains('/view/All/api/json')) {
                return [code: 200, body: '''
                {
                  "name": "All",
                  "url": "https://jenkins.example/view/All/",
                  "description": "All jobs",
                  "jobs": [{"name": "Demo", "url": "https://jenkins.example/job/Demo/", "color": "blue", "buildable": true, "inQueue": false}]
                }
                ''', error: '']
            }
            [code: 200, body: '''
            {
              "views": [
                {"name": "All", "url": "https://jenkins.example/view/All/", "description": "All jobs"}
              ]
            }
            ''', error: '']
        }
        Map listed = adapter.operatorViews('primary', null, 5)
        assertEquals('All', listed.items[0].name)
        Map detail = adapter.operatorViews('primary', 'All', 5)
        assertEquals('All', detail.view)
        assertEquals('Demo', detail.items[0].jobs[0].name)
    }

    void testOperatorWhoamiIdentityOnly() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            assert url.contains('/whoAmI/api/json')
            [code: 200, body: '''
            {
              "name": "bot",
              "authenticated": true,
              "authorities": ["admin"],
              "anonymous": false
            }
            ''', error: '']
        }
        Map report = adapter.operatorWhoami('primary', 5)
        assertEquals(['name', 'authenticated'] as Set, report.items[0].keySet())
        assertFalse JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('admin')
    }

    void testOperatorCredentialDomainsMetadataOnly() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            assert url.contains('/credentials/store/system/api/json')
            [code: 200, body: '''
            {
              "domains": [{
                "domainName": "_",
                "displayName": "Global",
                "description": "Global domain",
                "url": "https://jenkins.example/credentials/store/system/domain/_/",
                "credentials": [{"id": "secret-id", "secretValue": "must-not-appear"}]
              }]
            }
            ''', error: '']
        }
        Map report = adapter.operatorCredentialDomains('primary', 5)
        assertEquals(['domain_name', 'display_name', 'description', 'url'] as Set, report.items[0].keySet())
        assertFalse JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('must-not-appear')
    }

    void testOperatorCredentialDomainsMapShape() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [code: 200, body: '''
            {
              "domains": {
                "_": {
                  "_class": "com.cloudbees.plugins.credentials.CredentialsStoreAction$DomainWrapper",
                  "displayName": "Global",
                  "description": "Credentials that should be available everywhere."
                }
              }
            }
            ''', error: '']
        }
        Map report = adapter.operatorCredentialDomains('primary', 5)
        assertEquals 1, report.items.size()
        assertEquals('_', report.items[0].domain_name)
        assertEquals('Global', report.items[0].display_name)
        assertEquals(
            'Credentials that should be available everywhere.',
            report.items[0].description
        )
        assertEquals(['domain_name', 'display_name', 'description', 'url'] as Set, report.items[0].keySet())
    }

    void testOperatorNodesAccessBlocked() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout -> [code: 401, body: '', error: ''] }
        Map report = adapter.operatorNodes('primary', 5)
        assertEquals(Status.BLOCKED, report.status)
        assertEquals(3, exitCode(report))
    }

    void testOperatorNodesMalformed() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:])
        adapter.http.requestHandler = { method, url, headers, timeout -> [code: 200, body: '[]', error: ''] }
        Map report = adapter.operatorNodes('primary', 5)
        assertEquals(Status.ERROR, report.status)
        assertEquals(2, exitCode(report))
    }

    void testCliMissingControllerJson() {
        Map captured = captureStreams {
            JenkinsCommands.run(
                'nodes',
                ['--json'],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace)
            )
        }
        assertEquals(1, captured.code)
        assertEquals('error', new JsonSlurper().parseText(captured.out).status)
        assertTrue(captured.err.contains('Missing controller'))
        assertTrue(captured.err.contains('Usage: ai-worklog service jenkins nodes <controller>'))
    }

    void testCliArtifactsInvalidSelector() {
        writeProperties(defaultProperties())
        Map captured = captureStreams {
            JenkinsCommands.run(
                'artifacts',
                ['primary', 'Demo', 'bad-selector', '--json'],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace)
            )
        }
        assertEquals(1, captured.code)
        assertTrue(captured.err.contains('last-successful | last-completed | BUILD_NUMBER'))
        assertTrue(captured.out.contains('"operation": "artifacts"'))
    }

    void testCliUsageErrorWritesOnlyToStandardError() {
        Map captured = captureStreams {
            JenkinsCommands.run(
                'artifacts',
                [],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace)
            )
        }
        assertEquals(1, captured.code)
        assertEquals('', captured.out)
        assertTrue(captured.err.contains('Missing controller'))
        assertTrue(captured.err.contains('<controller> <job> <build_selector>'))
    }

    void testValidateBuildSelector() {
        JenkinsAdapter.validateBuildSelector('42')
        JenkinsAdapter.validateBuildSelector('last-successful')
        JenkinsAdapter.validateBuildSelector('last-completed')
        shouldFail(IllegalArgumentException) {
            JenkinsAdapter.validateBuildSelector('0')
        }
        shouldFail(IllegalArgumentException) {
            JenkinsAdapter.validateBuildSelector('latest')
        }
    }

    void testExitCodeMissingInput() {
        Map payload = [
            operation: 'health',
            fetched_at: '2026-01-01T00:00:00Z',
            status: Status.ERROR,
            message: 'Missing controller',
            items: []
        ]
        assertEquals(1, exitCode(payload))
    }

    private JenkinsAdapter adapterWithArtifactResponse(
        List artifacts,
        int buildNumber,
        BinaryDownloadClient binaryDownload
    ) {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:], binaryDownload)
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [
                code: 200,
                body: groovy.json.JsonOutput.toJson([
                    number: buildNumber,
                    url: "https://jenkins.example/job/Demo/${buildNumber}/",
                    result: 'SUCCESS',
                    artifacts: artifacts
                ]),
                error: ''
            ]
        }
        adapter
    }

    void testJobExportDefaultWritesConfigUnderServicesRoot() {
        List<String> downloads = []
        List<Map> headers = []
        BinaryDownloadClient binary = new BinaryDownloadClient(requestHandler: { url, requestHeaders, timeout ->
            downloads << url
            headers << requestHeaders
            byte[] content = '<project/>'.bytes
            [code: 200, stream: new ByteArrayInputStream(content), content_length: content.length, error: '']
        })
        Map report = adapterWithJobResponse(200, binary).operatorJobExport(
            'primary',
            'folder/sub/myjob',
            null,
            true,
            false
        )
        File target = new File(workspace, 'tmp/services/jenkins/primary/folder/sub/myjob/config.xml')
        assertEquals(Status.READY, report.status)
        assertEquals('Job config exported', report.message)
        assertEquals('<project/>', target.text)
        assertEquals('tmp/services/jenkins/primary/folder/sub/myjob/config.xml', report.items[0].local_path)
        assertEquals('workspace', report.items[0].destination_mode)
        assertEquals(1, downloads.size())
        assertTrue(downloads[0].endsWith('/job/folder/job/sub/job/myjob/config.xml'))
        assertEquals('application/xml', headers[0].Accept)
    }

    void testJobExportCwdWritesFlattenedFileName() {
        File cwd = File.createTempDir('ai-worklog-job-export-cwd-', '-test')
        try {
            List<String> downloads = []
            Map report = adapterWithJobResponse(200, binaryClient('<flow/>'.bytes, downloads)).operatorJobExport(
                'primary',
                'folder/sub/myjob',
                cwd,
                true,
                false
            )
            File target = new File(cwd.canonicalFile, 'folder_sub_myjob_config.xml')
            assertEquals(Status.READY, report.status)
            assertEquals('<flow/>', target.text)
            assertEquals(target.path, report.items[0].local_path)
            assertEquals('cwd', report.items[0].destination_mode)
            assertEquals('folder_sub_myjob_config.xml', report.items[0].file_name)
            assertEquals(1, downloads.size())
            assertFalse(new File(workspace, 'tmp').exists())
        } finally {
            cwd.deleteDir()
        }
    }

    void testJobExportDryRunDoesNotFetchConfigOrCreateFiles() {
        File cwd = File.createTempDir('ai-worklog-job-export-dry-', '-test')
        try {
            List<String> downloads = []
            JenkinsAdapter adapter = adapterWithJobResponse(200, binaryClient([1] as byte[], downloads))
            Map workspaceReport = adapter.operatorJobExport('primary', 'Demo', null, false, false)
            Map cwdReport = adapter.operatorJobExport('primary', 'Demo', cwd, false, false)
            [workspaceReport, cwdReport].each { Map report ->
                assertEquals(Status.READY, report.status)
                assertEquals('Job config export planned', report.message)
                assertTrue(report.items[0].dry_run)
                assertFalse(report.items[0].applied)
            }
            assertEquals([], downloads)
            assertFalse(new File(workspace, 'tmp').exists())
            assertEquals([], cwd.list().toList())
        } finally {
            cwd.deleteDir()
        }
    }

    void testJobExportPreservesRawBytes() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream()
        buffer.write('<?xml version="1.1"?>\r\n<secret>{AQAAABAAAAAQ+abc==}</secret>\r\n'.getBytes('UTF-8'))
        buffer.write(0xE9)
        buffer.write(0x0A)
        byte[] content = buffer.toByteArray()
        adapterWithJobResponse(200, binaryClient(content, [])).operatorJobExport(
            'primary',
            'Demo',
            null,
            true,
            false
        )
        File target = new File(workspace, 'tmp/services/jenkins/primary/Demo/config.xml')
        assertEquals(content.toList(), target.bytes.toList())
    }

    void testJobExportRefusesExistingFileWithoutForce() {
        File target = new File(workspace, 'tmp/services/jenkins/primary/Demo/config.xml')
        target.parentFile.mkdirs()
        target.text = 'existing'
        List<String> downloads = []
        Map report = adapterWithJobResponse(200, binaryClient([1] as byte[], downloads)).operatorJobExport(
            'primary',
            'Demo',
            null,
            true,
            false
        )
        assertEquals(Status.ERROR, report.status)
        assertTrue(report.message.contains('already exists'))
        assertEquals([], downloads)
        assertEquals('existing', target.text)
    }

    void testJobExportForceReplacesExistingFile() {
        File target = new File(workspace, 'tmp/services/jenkins/primary/Demo/config.xml')
        target.parentFile.mkdirs()
        target.text = 'existing'
        Map report = adapterWithJobResponse(200, binaryClient('<new/>'.bytes, [])).operatorJobExport(
            'primary',
            'Demo',
            null,
            true,
            true
        )
        assertEquals(Status.READY, report.status)
        assertEquals('<new/>', target.text)
        assertTrue(report.items[0].replaced)
    }

    void testJobExportRejectsSymbolicLinks() {
        File outside = File.createTempDir('ai-worklog-job-export-outside-', '-test')
        File cwd = File.createTempDir('ai-worklog-job-export-link-', '-test')
        try {
            File services = new File(workspace, 'tmp/services')
            services.mkdirs()
            java.nio.file.Files.createSymbolicLink(new File(services, 'jenkins').toPath(), outside.toPath())
            JenkinsAdapter adapter = adapterWithJobResponse(200, binaryClient([1] as byte[], []))
            assertTrue(shouldFail(IllegalArgumentException) {
                adapter.operatorJobExport('primary', 'Demo', null, false, false)
            }.contains('symbolic link'))
            java.nio.file.Files.createSymbolicLink(
                new File(cwd, 'Demo_config.xml').toPath(),
                new File(outside, 'target.xml').toPath()
            )
            assertTrue(shouldFail(IllegalArgumentException) {
                adapter.operatorJobExport('primary', 'Demo', cwd, true, true)
            }.contains('symbolic link'))
            assertFalse(new File(outside, 'target.xml').exists())
        } finally {
            outside.deleteDir()
            cwd.deleteDir()
        }
    }

    void testJobExportMissingJobReturnsError() {
        List<String> downloads = []
        Map report = adapterWithJobResponse(404, binaryClient([1] as byte[], downloads)).operatorJobExport(
            'primary',
            'Missing',
            null,
            true,
            false
        )
        assertEquals(Status.ERROR, report.status)
        assertEquals("Job 'Missing' not found", report.message)
        assertEquals([], downloads)
    }

    void testJobExportMapsBlockedAndMissingConfig() {
        [401, 403].each { int code ->
            Map report = adapterWithJobResponse(code, binaryClient([1] as byte[], [])).operatorJobExport(
                'primary',
                'Demo',
                null,
                true,
                false
            )
            assertEquals(Status.BLOCKED, report.status)
            assertEquals("Jenkins returned HTTP ${code}".toString(), report.message)
        }
        BinaryDownloadClient forbidden = new BinaryDownloadClient(requestHandler: { url, headers, timeout ->
            [code: 403, error: 'HTTP 403', content_length: -1]
        })
        Map blocked = adapterWithJobResponse(200, forbidden).operatorJobExport('primary', 'Demo', null, true, false)
        assertEquals(Status.BLOCKED, blocked.status)
        assertEquals('Jenkins returned HTTP 403', blocked.message)
        BinaryDownloadClient missing = new BinaryDownloadClient(requestHandler: { url, headers, timeout ->
            [code: 404, error: 'HTTP 404', content_length: -1]
        })
        Map notFound = adapterWithJobResponse(200, missing).operatorJobExport('primary', 'Demo', null, true, true)
        assertEquals(Status.ERROR, notFound.status)
        assertEquals('Job config not found: Demo', notFound.message)
    }

    void testJobExportRejectsInvalidJobNames() {
        JenkinsAdapter adapter = adapterWithJobResponse(200, binaryClient([1] as byte[], []))
        ['../x', 'a//b', 'a/./b', '/abs'].each { String unsafe ->
            shouldFail(IllegalArgumentException) {
                adapter.operatorJobExport('primary', unsafe, null, false, false)
            }
        }
        assertFalse(new File(workspace, 'tmp').exists())
    }

    void testJobExportReportJsonPreservesFields() {
        Map payload = adapterWithJobResponse(200, binaryClient([1] as byte[], [])).operatorJobExport(
            'primary',
            'folder/Demo',
            null,
            false,
            true
        )
        String json = JenkinsOperatorReport.fromPayload(payload).renderJson(new Redaction(repository))
        Map parsed = (Map) new JsonSlurper().parseText(json)
        assertEquals('job-export', parsed.operation)
        assertEquals('folder/Demo', parsed.job)
        assertEquals(true, parsed.items[0].dry_run)
        assertEquals(false, parsed.items[0].applied)
        assertEquals(true, parsed.items[0].force)
        assertEquals('workspace', parsed.items[0].destination_mode)
        assertEquals('tmp/services/jenkins/primary/folder/Demo/config.xml', parsed.items[0].local_path)
    }

    private JenkinsAdapter adapterWithJobResponse(int code, BinaryDownloadClient binaryDownload) {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:], binaryDownload)
        adapter.http.requestHandler = { method, url, headers, timeout ->
            [
                code: code,
                body: code == 200 ?
                    groovy.json.JsonOutput.toJson([name: 'Demo', url: 'https://jenkins.example/job/Demo/']) :
                    '',
                error: ''
            ]
        }
        adapter
    }

    private static BinaryDownloadClient binaryClient(byte[] content, List<String> downloads) {
        new BinaryDownloadClient(requestHandler: { url, headers, timeout ->
            downloads << url
            [
                code: 200,
                stream: new ByteArrayInputStream(content),
                content_length: content.length,
                error: ''
            ]
        })
    }

    void testControllersReportRunScriptsFlag() {
        writeProperties(
            'a.url=u\na.run_scripts=true\n' +
            'b.url=u\nb.run_scripts= TRUE \n' +
            'c.url=u\n' +
            'd.url=u\nd.run_scripts=false\n' +
            'e.url=u\ne.run_scripts=yes\n'
        )
        Map report = adapterWithMocks([:]).operatorControllers()
        assertEquals(
            [a: true, b: true, c: false, d: false, e: false],
            report.items.collectEntries { [(it.id): it.run_scripts] }
        )
    }

    void testControllerPublicInfoAdminActionsFlag() {
        writeProperties(
            'a.url=u\na.admin_actions=true\n' +
            'b.url=u\nb.admin_actions= TRUE \n' +
            'c.url=u\n' +
            'd.url=u\nd.admin_actions=false\n' +
            'e.url=u\ne.admin_actions=yes\n'
        )
        Map report = adapterWithMocks([:]).operatorControllers()
        assertEquals(
            [a: true, b: true, c: false, d: false, e: false],
            report.items.collectEntries { [(it.id): it.admin_actions] }
        )
    }

    void testRunScriptDisabledControllerBlockedWithoutNetwork() {
        ['', 'primary.run_scripts=false\n', 'primary.run_scripts=yes\n'].each { String flag ->
            List<Map> calls = []
            writeProperties(defaultProperties() + flag)
            JenkinsAdapter adapter = adapterWithMocks([:], null, recordingScriptClient(calls, [code: 200, body: 'x', error: '']))
            [false, true].each { boolean apply ->
                Map report = adapter.operatorRunScript('primary', inlineSource('println 1'), apply)
                assertEquals(Status.BLOCKED, report.status)
                assertEquals(
                    "Script execution disabled for controller 'primary'; set primary.run_scripts=true",
                    report.message
                )
                assertEquals(3, exitCode(report))
            }
            assertEquals([], calls)
        }
    }

    void testRunScriptDryRunReportsSourceHashWithoutNetwork() {
        List<Map> calls = []
        writeProperties(runScriptProperties())
        Map source = JenkinsScriptSource.read(null, 'println 1', null, 1024L)
        Map report = adapterWithMocks([:], null, recordingScriptClient(calls, [code: 200, body: 'x', error: '']))
            .operatorRunScript('primary', source, false)
        assertEquals(Status.READY, report.status)
        assertEquals('Script execution planned', report.message)
        Map item = report.items[0]
        assertEquals('inline', item.source)
        assertEquals(9, item.bytes)
        assertEquals(source.sha256, item.sha256)
        assertTrue(item.dry_run)
        assertFalse(item.applied)
        assertFalse(item.containsKey('output'))
        assertEquals([], calls)
    }

    void testRunScriptApplyPostsScriptAndReturnsOutput() {
        List<Map> calls = []
        writeProperties(runScriptProperties())
        JenkinsAdapter adapter = guardedAdapter(recordingScriptClient(calls, [code: 200, body: guardedBody('hello\n'), error: '']))
        Map report = adapter.operatorRunScript('primary', inlineSource('println "hello"'), true)
        assertEquals(Status.READY, report.status)
        assertEquals('Script executed', report.message)
        assertEquals('hello\n', report.items[0].output)
        assertEquals(6, report.items[0].output_bytes)
        assertEquals('ok', report.items[0].script_status)
        assertFalse(report.items[0].containsKey('exception_class'))
        assertTrue(report.items[0].applied)
        assertFalse(report.items[0].dry_run)
        assertFalse(report.items[0].truncated)
        assertEquals(1, calls.size())
        assertTrue(calls[0].url.toString().endsWith('/scriptText'))
        assertTrue(calls[0].form.script.contains(encodedSource('println "hello"')))
        assertTrue(calls[0].form.script.contains("'__AIWL_TESTNONCE__'"))
        assertTrue(calls[0].form.script.contains("addStarImports('jenkins', 'jenkins.model', 'hudson', 'hudson.model')"))
    }

    void testRunScriptDetectsScriptException() {
        writeProperties(runScriptProperties())
        String trace = 'before\ngroovy.lang.MissingPropertyException: No such property: x\n\tat Script1.run(Script1.groovy:1)\n'
        JenkinsAdapter adapter = guardedAdapter(recordingScriptClient([], [
            code: 200,
            body: trace + '\n__AIWL_TESTNONCE__ status=error class=groovy.lang.MissingPropertyException\n',
            error: ''
        ]))
        Map report = adapter.operatorRunScript('primary', inlineSource('println "before"; x'), true)
        assertEquals(Status.ERROR, report.status)
        assertEquals('Script raised groovy.lang.MissingPropertyException', report.message)
        assertEquals(2, exitCode(report))
        assertEquals('error', report.items[0].script_status)
        assertEquals('groovy.lang.MissingPropertyException', report.items[0].exception_class)
        assertEquals(trace, report.items[0].output)
        assertTrue(report.items[0].applied)
        String human = JenkinsOperatorReport.fromPayload(report).renderHuman(new Redaction(repository))
        assertTrue(human.contains('  Script status: error'))
        assertTrue(human.contains('  Exception: groovy.lang.MissingPropertyException'))
        assertFalse(JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository)).contains('error_kind'))
    }

    void testRunScriptMissingTrailerDegraded() {
        writeProperties(runScriptProperties())
        JenkinsAdapter adapter = guardedAdapter(recordingScriptClient([], [code: 200, body: 'partial\n', error: '']))
        Map report = adapter.operatorRunScript('primary', inlineSource('x'), true)
        assertEquals(Status.DEGRADED, report.status)
        assertEquals('Script executed; completion not confirmed', report.message)
        assertEquals('unknown', report.items[0].script_status)
        assertEquals('partial\n', report.items[0].output)
        assertFalse(report.items[0].truncated)
        assertEquals(0, exitCode(report))
    }

    void testRunScriptTruncatesOutput() {
        writeProperties(runScriptProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adapterWithMocks(
            [:],
            null,
            recordingScriptClient(calls, [code: 200, body: 'abcdefghij', error: ''])
        )
        adapter.operatorRules.script_console = [output_max_bytes: 4]
        Map report = adapter.operatorRunScript('primary', inlineSource('x'), true)
        assertEquals(Status.DEGRADED, report.status)
        assertEquals('Script executed; output truncated', report.message)
        assertEquals('abcd', report.items[0].output)
        assertEquals(4, report.items[0].output_bytes)
        assertTrue(report.items[0].truncated)
        assertEquals('unknown', report.items[0].script_status)
        assertEquals(4 + JenkinsScriptGuard.TRAILER_RESERVE_BYTES + 1, calls[0].max)
    }

    void testRunScriptMapsBlockedAndErrorStatuses() {
        writeProperties(runScriptProperties())
        [401: Status.BLOCKED, 403: Status.BLOCKED, 500: Status.ERROR].each { int code, Status expected ->
            Map report = adapterWithMocks([:], null, recordingScriptClient([], [code: code, body: '', error: "HTTP ${code}"]))
                .operatorRunScript('primary', inlineSource('x'), true)
            assertEquals(expected, report.status)
            assertEquals("Jenkins returned HTTP ${code}".toString(), report.message)
        }
        Map failed = adapterWithMocks([:], null, recordingScriptClient([], [code: 0, body: '', error: 'refused']))
            .operatorRunScript('primary', inlineSource('x'), true)
        assertEquals(Status.ERROR, failed.status)
        assertEquals('Script execution failed', failed.message)
    }

    void testRunScriptMissingControllerAndCredentials() {
        writeProperties('partial.url=https://jenkins.example\npartial.run_scripts=true\n')
        JenkinsAdapter adapter = adapterWithMocks([:], null, recordingScriptClient([], [code: 200, body: '', error: '']))
        Map missing = adapter.operatorRunScript('absent', inlineSource('x'), true)
        assertEquals(Status.ERROR, missing.status)
        assertEquals("Controller 'absent' not found", missing.message)
        Map partial = adapter.operatorRunScript('partial', inlineSource('x'), true)
        assertEquals(Status.BLOCKED, partial.status)
        assertEquals('Controller credentials unavailable', partial.message)
    }

    void testCliRunScriptRequiresExactlyOneSource() {
        writeProperties(runScriptProperties())
        File script = File.createTempFile('run-script-', '.groovy')
        script.text = 'println 1'
        try {
            [
                ['primary'],
                ['primary', script.path, '--script', 'println 2'],
                ['primary', '-', '--script', 'println 2']
            ].each { List<String> arguments ->
                Map captured = captureStreams {
                    JenkinsCommands.run(
                        'run-script',
                        new ArrayList<>(arguments),
                        repository,
                        new FrameworkPaths(workspace),
                        ConfigLoader.load(workspace),
                        { true },
                        null,
                        new ByteArrayInputStream(new byte[0])
                    )
                }
                assertEquals(1, captured.code)
                assertTrue(captured.err.contains('run-script requires exactly one of <script_file>, - (stdin), or --script'))
            }
        } finally {
            script.delete()
        }
    }

    void testCliRunScriptReadsStdin() {
        writeProperties(runScriptProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = guardedAdapter(recordingScriptClient(calls, [code: 200, body: guardedBody('42\n'), error: '']))
        Map captured = captureStreams {
            JenkinsCommands.run(
                'run-script',
                ['primary', '-', '--apply', '--json'],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { true },
                adapter,
                new ByteArrayInputStream('println 42'.getBytes('UTF-8'))
            )
        }
        assertEquals(0, captured.code)
        Map parsed = (Map) new JsonSlurper().parseText(captured.out)
        assertEquals('run-script', parsed.operation)
        assertEquals('stdin', parsed.items[0].source)
        assertEquals('42\n', parsed.items[0].output)
        assertEquals(true, parsed.items[0].applied)
        assertEquals('ok', parsed.items[0].script_status)
        assertTrue(calls[0].form.script.contains(encodedSource('println 42')))
    }

    void testCliRunScriptHumanOutputPrintsOutputBlock() {
        writeProperties(runScriptProperties())
        JenkinsAdapter adapter = guardedAdapter(
            recordingScriptClient([], [code: 200, body: guardedBody('line one\nline two'), error: ''])
        )
        File script = File.createTempFile('run-script-', '.groovy')
        script.text = 'println "line one"'
        try {
            Map captured = captureStreams {
                JenkinsCommands.run(
                    'run-script',
                    ['primary', script.path, '--apply'],
                    repository,
                    new FrameworkPaths(workspace),
                    ConfigLoader.load(workspace),
                    { true },
                    adapter,
                    new ByteArrayInputStream(new byte[0])
                )
            }
            assertEquals(0, captured.code)
            assertTrue(captured.out.contains("  Source: file ${script.path}"))
            assertTrue(captured.out.contains('  Applied: true'))
            assertTrue(captured.out.contains('  Script status: ok'))
            assertTrue(captured.out.contains("  Output:${System.lineSeparator()}line one\nline two${System.lineSeparator()}"))
        } finally {
            script.delete()
        }
    }

    void testPluginInstallDisabledControllerBlockedWithoutNetwork() {
        ['', 'primary.admin_actions=false\n', 'primary.admin_actions=yes\n'].each { String flag ->
            writeProperties(defaultProperties() + flag)
            List<Map> calls = []
            List<String> gets = []
            JenkinsAdapter adapter = adminAdapter(calls, { url -> [code: 200, body: '', error: ''] }, gets) { url ->
                [code: 200, body: pluginsBody(), error: '']
            }
            [false, true].each { boolean apply ->
                Map report = adapter.operatorPluginInstall('primary', ['git'], apply, 5)
                assertEquals(Status.BLOCKED, report.status)
                assertEquals(
                    "Admin actions disabled for controller 'primary'; set primary.admin_actions=true",
                    report.message
                )
                assertEquals(3, exitCode(report))
            }
            assertEquals([], calls)
            assertEquals([], gets)
        }
    }

    void testPluginInstallDryRunClassifiesPlugins() {
        writeProperties(adminProperties())
        List<Map> calls = []
        List<String> gets = []
        JenkinsAdapter adapter = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, gets) { url ->
            [code: 200, body: pluginsBody(), error: '']
        }
        Map report = adapter.operatorPluginInstall('primary', ['git', 'bouncycastle-api', 'new-plugin', 'git'], false, 5)
        assertEquals(Status.READY, report.status)
        assertEquals('Plugin install planned', report.message)
        assertEquals(
            [
                [name: 'bouncycastle-api', installed_version: '2.30', has_update: true, action: 'upgrade', applied: false, dry_run: true],
                [name: 'git', installed_version: '5.0', has_update: false, action: 'current', applied: false, dry_run: true],
                [name: 'new-plugin', installed_version: null, has_update: false, action: 'install', applied: false, dry_run: true]
            ],
            report.items
        )
        assertEquals([], calls)
        assertEquals(1, gets.size())
        assertTrue(gets[0].contains('/pluginManager/api/json?depth=1&tree=plugins[shortName,version,hasUpdate]'))
    }

    void testPluginInstallApplyPostsOnlyChangedPlugins() {
        writeProperties(adminProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 200, body: pluginsBody(), error: '']
        }
        Map report = adapter.operatorPluginInstall('primary', ['git', 'bouncycastle-api', 'new-plugin'], true, 5)
        assertEquals(Status.READY, report.status)
        assertEquals('Plugin install queued; run safe-restart to activate', report.message)
        assertEquals(1, calls.size())
        assertTrue(calls[0].url.toString().endsWith('/pluginManager/install'))
        assertEquals(['plugin.bouncycastle-api.default': 'on', 'plugin.new-plugin.default': 'on'], calls[0].form)
        assertEquals([true, false, true], report.items*.applied)
        assertEquals([false, false, false], report.items*.dry_run)
        assertEquals(0, exitCode(report))
    }

    void testPluginInstallAllCurrentSkipsPost() {
        writeProperties(adminProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 200, body: pluginsBody(), error: '']
        }
        Map report = adapter.operatorPluginInstall('primary', ['git'], true, 5)
        assertEquals(Status.READY, report.status)
        assertEquals('All requested plugins are current', report.message)
        assertEquals([], calls)
    }

    void testPluginInstallMapsBlockedAndErrorStatuses() {
        writeProperties(adminProperties())
        [
            403: [Status.BLOCKED, 'Jenkins returned HTTP 403'],
            500: [Status.ERROR, 'Jenkins returned HTTP 500'],
            0: [Status.ERROR, 'Plugin install request failed']
        ].each { int code, List expected ->
            JenkinsAdapter adapter = adminAdapter([], { url -> [code: code, body: '', error: 'x'] }, []) { url ->
                [code: 200, body: pluginsBody(), error: '']
            }
            Map report = adapter.operatorPluginInstall('primary', ['new-plugin'], true, 5)
            assertEquals(expected[0], report.status)
            assertEquals(expected[1], report.message)
            assertFalse(report.items[0].applied)
        }
        JenkinsAdapter forbidden = adminAdapter([], { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 403, body: '', error: '']
        }
        assertEquals(Status.BLOCKED, forbidden.operatorPluginInstall('primary', ['git'], false, 5).status)
    }

    void testPluginInstallRejectsInvalidPluginName() {
        writeProperties(adminProperties())
        String message = shouldFail(IllegalArgumentException) {
            adapterWithMocks([:]).operatorPluginInstall('primary', ['../x'], false, 5)
        }
        assertEquals('Invalid plugin name: ../x', message)
    }

    void testSafeRestartDryRunListsRunningBuilds() {
        writeProperties(adminProperties())
        List<Map> calls = []
        List<String> gets = []
        JenkinsAdapter idle = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, gets) { url ->
            [code: 200, body: computersBody([]), error: '']
        }
        Map planned = idle.operatorSafeRestart('primary', false, 5)
        assertEquals(Status.READY, planned.status)
        assertEquals('Safe restart planned', planned.message)
        assertEquals(0, planned.items[0].running_count)
        assertTrue(gets[0].contains('/computer/api/json?depth=2&tree=computer[displayName,executors[currentExecutable[url,fullDisplayName]]'))

        JenkinsAdapter busy = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 200, body: busyComputersBody(), error: '']
        }
        Map refused = busy.operatorSafeRestart('primary', false, 5)
        assertEquals(Status.DEGRADED, refused.status)
        assertEquals('Safe restart would be refused: 3 builds running', refused.message)
        assertEquals(0, exitCode(refused))
        assertEquals(3, refused.items[0].running_count)
        assertEquals(
            ['https://jenkins.example/job/a/1/', 'https://jenkins.example/job/p/7/', 'agent-1: PlaceholderExecutable'],
            refused.items[0].running_builds
        )
        assertTrue(refused.items[0].dry_run)
        assertEquals([], calls)
    }

    void testSafeRestartApplyRefusesWhileBuildsRun() {
        writeProperties(adminProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 200, body: computersBody(['https://jenkins.example/job/a/1/']), error: '']
        }
        Map report = adapter.operatorSafeRestart('primary', true, 5)
        assertEquals(Status.BLOCKED, report.status)
        assertEquals('Safe restart refused: 1 builds running', report.message)
        assertEquals(3, exitCode(report))
        assertFalse(report.items[0].applied)
        assertFalse(report.items[0].quiet_down)
        assertEquals([], calls)
    }

    void testSafeRestartApplyQuietsDownThenRestartsWhenIdle() {
        writeProperties(adminProperties())
        List<Map> calls = []
        List<String> gets = []
        JenkinsAdapter adapter = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, gets) { url ->
            [code: 200, body: computersBody([]), error: '']
        }
        Map report = adapter.operatorSafeRestart('primary', true, 5)
        assertEquals(Status.READY, report.status)
        assertEquals('Safe restart scheduled; no builds running', report.message)
        assertEquals(2, calls.size())
        assertTrue(calls[0].url.toString().endsWith('/quietDown'))
        assertTrue(calls[1].url.toString().endsWith('/safeRestart'))
        assertEquals(2, gets.size())
        assertTrue(report.items[0].applied)
        assertFalse(report.items[0].dry_run)
        assertTrue(report.items[0].quiet_down)
    }

    void testSafeRestartApplyLeavesQuietDownWhenBuildStartsBetweenChecks() {
        writeProperties(adminProperties())
        List<Map> calls = []
        List<String> gets = []
        JenkinsAdapter adapter = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, gets) { url ->
            [code: 200, body: computersBody(gets.size() == 1 ? [] : ['https://jenkins.example/job/late/3/']), error: '']
        }
        Map report = adapter.operatorSafeRestart('primary', true, 5)
        assertEquals(Status.BLOCKED, report.status)
        assertEquals('Safe restart refused: 1 builds started; controller left in quiet-down', report.message)
        assertEquals(3, exitCode(report))
        assertEquals(1, calls.size())
        assertTrue(calls[0].url.toString().endsWith('/quietDown'))
        assertTrue(report.items[0].quiet_down)
        assertFalse(report.items[0].applied)
        assertEquals(['https://jenkins.example/job/late/3/'], report.items[0].running_builds)
    }

    void testSafeRestartDisabledAndErrorStatuses() {
        writeProperties(defaultProperties())
        List<Map> calls = []
        List<String> gets = []
        JenkinsAdapter disabled = adminAdapter(calls, { url -> [code: 302, body: '', error: ''] }, gets) { url ->
            [code: 200, body: computersBody([]), error: '']
        }
        Map blocked = disabled.operatorSafeRestart('primary', true, 5)
        assertEquals(Status.BLOCKED, blocked.status)
        assertEquals("Admin actions disabled for controller 'primary'; set primary.admin_actions=true", blocked.message)
        assertEquals([], calls)
        assertEquals([], gets)

        writeProperties(adminProperties())
        JenkinsAdapter forbidden = adminAdapter([], { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 403, body: '', error: '']
        }
        assertEquals(Status.BLOCKED, forbidden.operatorSafeRestart('primary', false, 5).status)
        JenkinsAdapter failing = adminAdapter([], { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 500, body: '', error: '']
        }
        Map degraded = failing.operatorSafeRestart('primary', false, 5)
        assertEquals(Status.DEGRADED, degraded.status)
        assertEquals('Jenkins returned HTTP 500', degraded.message)

        List<Map> quietCalls = []
        JenkinsAdapter quietFails = adminAdapter(quietCalls, { url -> [code: 500, body: '', error: ''] }, []) { url ->
            [code: 200, body: computersBody([]), error: '']
        }
        Map quietError = quietFails.operatorSafeRestart('primary', true, 5)
        assertEquals(Status.ERROR, quietError.status)
        assertEquals('Jenkins returned HTTP 500', quietError.message)
        assertEquals(1, quietCalls.size())

        JenkinsAdapter restartFails = adminAdapter([], { url ->
            url.endsWith('/quietDown') ? [code: 302, body: '', error: ''] : [code: 500, body: '', error: '']
        }, []) { url ->
            [code: 200, body: computersBody([]), error: '']
        }
        Map restartError = restartFails.operatorSafeRestart('primary', true, 5)
        assertEquals(Status.ERROR, restartError.status)
        assertEquals('Jenkins returned HTTP 500; controller left in quiet-down', restartError.message)
        assertEquals(2, exitCode(restartError))
        assertTrue(restartError.items[0].quiet_down)
    }

    void testCliPluginsInstallDryRunJson() {
        writeProperties(adminProperties())
        JenkinsAdapter adapter = adminAdapter([], { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 200, body: pluginsBody(), error: '']
        }
        Map captured = captureStreams {
            JenkinsCommands.run(
                'plugins',
                ['install', 'primary', 'git', 'new-plugin', '--json'],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { true },
                adapter
            )
        }
        assertEquals(0, captured.code)
        Map parsed = (Map) new JsonSlurper().parseText(captured.out)
        assertEquals('plugin-install', parsed.operation)
        assertEquals(['current', 'install'], parsed.items*.action)
        assertEquals([true, true], parsed.items*.dry_run)
    }

    void testCliSafeRestartDryRunJson() {
        writeProperties(adminProperties())
        JenkinsAdapter adapter = adminAdapter([], { url -> [code: 302, body: '', error: ''] }, []) { url ->
            [code: 200, body: computersBody([]), error: '']
        }
        Map captured = captureStreams {
            JenkinsCommands.run(
                'safe-restart',
                ['primary', '--json'],
                repository,
                new FrameworkPaths(workspace),
                ConfigLoader.load(workspace),
                { true },
                adapter
            )
        }
        assertEquals(0, captured.code)
        Map parsed = (Map) new JsonSlurper().parseText(captured.out)
        assertEquals('safe-restart', parsed.operation)
        assertEquals(0, parsed.items[0].running_count)
        assertEquals([], parsed.items[0].running_builds)
        assertEquals(false, parsed.items[0].quiet_down)
    }

    private JenkinsAdapter adminAdapter(
        List<Map> calls,
        Closure<Map> postResponse,
        List<String> gets,
        Closure<Map> getResponse
    ) {
        ReadOnlyHttp crumbHttp = new ReadOnlyHttp()
        crumbHttp.requestHandler = { method, url, headers, timeout -> [code: 404, body: '', error: ''] }
        FormHttp formHttp = new FormHttp()
        formHttp.requestHandler = { url, headers, form, timeout, maxCharacters ->
            calls << [url: url, form: form, max: maxCharacters]
            postResponse.call(url.toString())
        }
        JenkinsAdapter adapter = adapterWithMocks([:], null, new JenkinsScriptConsoleClient(crumbHttp, formHttp))
        adapter.http.requestHandler = { method, url, headers, timeout ->
            gets << url.toString()
            getResponse.call(url.toString())
        }
        adapter
    }

    private static String pluginsBody() {
        groovy.json.JsonOutput.toJson([plugins: [
            [shortName: 'bouncycastle-api', version: '2.30', hasUpdate: true],
            [shortName: 'git', version: '5.0', hasUpdate: false]
        ]])
    }

    private static String computersBody(List<String> runningUrls) {
        groovy.json.JsonOutput.toJson([computer: [[
            displayName: 'Built-In Node',
            executors: runningUrls.collect { [currentExecutable: [url: it, fullDisplayName: it]] } +
                [[currentExecutable: null]],
            oneOffExecutors: []
        ]]])
    }

    private static String busyComputersBody() {
        groovy.json.JsonOutput.toJson([computer: [
            [
                displayName: 'Built-In Node',
                executors: [
                    [currentExecutable: [url: 'https://jenkins.example/job/a/1/', fullDisplayName: 'a #1']],
                    [currentExecutable: null]
                ],
                oneOffExecutors: [
                    [currentExecutable: [url: 'https://jenkins.example/job/p/7/', fullDisplayName: 'p #7']],
                    [currentExecutable: [url: 'https://jenkins.example/job/p/7/', fullDisplayName: 'p #7']]
                ]
            ],
            [
                displayName: 'agent-1',
                executors: [[currentExecutable: [_class: 'PlaceholderExecutable']]],
                oneOffExecutors: []
            ]
        ]])
    }

    private JenkinsAdapter guardedAdapter(JenkinsScriptConsoleClient client) {
        JenkinsAdapter adapter = adapterWithMocks([:], null, client)
        adapter.scriptNonce = { 'TESTNONCE' }
        adapter
    }

    private static String guardedBody(String output) {
        output + '\n__AIWL_TESTNONCE__ status=ok\n'
    }

    private static String encodedSource(String source) {
        Base64.encoder.encodeToString(source.getBytes('UTF-8'))
    }

    private static String adminProperties() {
        defaultProperties() + 'primary.admin_actions=true\n'
    }

    private static Map inlineSource(String script) {
        JenkinsScriptSource.read(null, script, null, 1048576L)
    }

    private static String runScriptProperties() {
        defaultProperties() + 'primary.run_scripts=true\n'
    }

    private static JenkinsScriptConsoleClient recordingScriptClient(List<Map> calls, Map response) {
        ReadOnlyHttp readHttp = new ReadOnlyHttp()
        readHttp.requestHandler = { method, url, headers, timeout ->
            [code: 404, body: '', error: '']
        }
        FormHttp formHttp = new FormHttp()
        formHttp.requestHandler = { url, headers, form, timeout, maxCharacters ->
            calls << [url: url, form: form, max: maxCharacters]
            response
        }
        new JenkinsScriptConsoleClient(readHttp, formHttp)
    }

    void testOperatorLdapSearchReturnsUsers() {
        writeProperties(defaultProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adapterWithMocks([:], null, ldapClient(calls) {
            [code: 200, body: JsonOutputWrapper.json([
                status: 'ok',
                realm: 'hudson.security.LDAPSecurityRealm',
                truncated: false,
                items: [
                    [login: 'mkwiatkowski', display_name: 'Mariusz Kwiatkowski', mail: 'm@example.com',
                     dn: 'CN=Mariusz Kwiatkowski,OU=Users,DC=example', server: 'ldaps://ldap.example', jenkins_user: false],
                    [login: 'pbakiera', display_name: null, mail: null,
                     dn: 'CN=Pawel Bakiera,OU=Users,DC=example', server: 'ldaps://ldap.example', jenkins_user: true]
                ]
            ]), error: '']
        })
        Map report = adapter.operatorLdapSearch('primary', 'mkwiat*|pbakier*', 50, 5)
        assertEquals(Status.READY, report.status)
        assertEquals('mkwiat*|pbakier*', report.query)
        assertEquals('2 LDAP users matched', report.message)
        assertEquals(['mkwiatkowski', 'pbakiera'], report.items*.login)
        Map rendered = (Map) new JsonSlurper().parseText(
            JenkinsOperatorReport.fromPayload(report).renderJson(new Redaction(repository))
        )
        assertEquals([false, true], rendered.items*.jenkins_user)
        assertEquals('mkwiat*|pbakier*', rendered.query)
        String script = calls[0].form.script.toString()
        assertFalse(script.contains('mkwiat*|pbakier*'))
        assertFalse(script.contains('__TERMS__'))
        assertTrue(script.contains('int limit = 50'))
    }

    void testOperatorLdapSearchTruncatedIsDegraded() {
        writeProperties(defaultProperties())
        JenkinsAdapter adapter = adapterWithMocks([:], null, ldapClient([]) {
            [code: 200, body: JsonOutputWrapper.json([
                status: 'ok', realm: 'hudson.security.LDAPSecurityRealm', truncated: true,
                items: [[login: 'a1', display_name: 'A', mail: null, dn: 'CN=A', server: 'ldap://x', jenkins_user: false]]
            ]), error: '']
        })
        Map report = adapter.operatorLdapSearch('primary', 'daszew', 1, 5)
        assertEquals(Status.DEGRADED, report.status)
        assertEquals('LDAP results truncated at 1; refine --query or raise --limit', report.message)
    }

    void testOperatorLdapSearchErrorsAndBlocks() {
        writeProperties(defaultProperties())
        Map cases = [
            (JsonOutputWrapper.json([status: 'error', code: 'realm_not_ldap', realm: 'hudson.security.HudsonPrivateSecurityRealm'])):
                'Controller security realm is not LDAP (hudson.security.HudsonPrivateSecurityRealm)',
            (JsonOutputWrapper.json([status: 'error', code: 'search_failed', exception_class: 'javax.naming.CommunicationException'])):
                'LDAP search failed: javax.naming.CommunicationException',
            'not json': 'Malformed Jenkins LDAP response',
            (JsonOutputWrapper.json([status: 'ok', truncated: false, items: [[login: 'a', display_name: null, mail: null, dn: 5, server: 'x', jenkins_user: false]]])):
                'Malformed Jenkins LDAP response'
        ]
        cases.each { String body, String message ->
            JenkinsAdapter adapter = adapterWithMocks([:], null, ldapClient([]) { [code: 200, body: body, error: ''] })
            Map report = adapter.operatorLdapSearch('primary', 'daszew', 50, 5)
            assertEquals(Status.ERROR, report.status)
            assertEquals(message, report.message)
        }
        JenkinsAdapter forbidden = adapterWithMocks([:], null, ldapClient([]) { [code: 403, body: '', error: ''] })
        assertEquals(Status.BLOCKED, forbidden.operatorLdapSearch('primary', 'daszew', 50, 5).status)
        Map unknown = adapterWithMocks([:], null, ldapClient([]) { [code: 200, body: '{}', error: ''] })
            .operatorLdapSearch('missing', 'daszew', 50, 5)
        assertEquals(Status.ERROR, unknown.status)
        assertTrue(unknown.message.contains("Controller 'missing' not found"))
    }

    void testOperatorLdapSearchRejectsInvalidQueryBeforeRequest() {
        writeProperties(defaultProperties())
        List<Map> calls = []
        JenkinsAdapter adapter = adapterWithMocks([:], null, ldapClient(calls) { [code: 200, body: '{}', error: ''] })
        shouldFail(IllegalArgumentException) {
            adapter.operatorLdapSearch('primary', '*', 50, 5)
        }
        assertEquals([], calls)
    }

    private static JenkinsScriptConsoleClient ldapClient(List<Map> calls, Closure<Map> response) {
        ReadOnlyHttp readHttp = new ReadOnlyHttp()
        readHttp.requestHandler = { method, url, headers, timeout ->
            [code: 404, body: '', error: '']
        }
        FormHttp formHttp = new FormHttp()
        formHttp.requestHandler = { url, headers, form, timeout, maxCharacters ->
            calls << [url: url, form: form, max: maxCharacters]
            response.call()
        }
        new JenkinsScriptConsoleClient(readHttp, formHttp)
    }

    private static JenkinsScriptConsoleClient scriptClient(
        Closure<Map> response
    ) {
        ReadOnlyHttp readHttp = new ReadOnlyHttp()
        readHttp.requestHandler = { method, url, headers, timeout ->
            [code: 404, body: '', error: '']
        }
        FormHttp formHttp = new FormHttp()
        formHttp.requestHandler = {
            url,
            headers,
            form,
            timeout,
            maxCharacters ->
            response.call()
        }
        new JenkinsScriptConsoleClient(readHttp, formHttp)
    }

    private JenkinsAdapter adapterWithMocks(
        Map config,
        BinaryDownloadClient binaryDownload = null,
        JenkinsScriptConsoleClient scriptConsole = null
    ) {
        new JenkinsAdapter(
            new FrameworkPaths(workspace),
            new ReadOnlyHttp(),
            [:],
            repository,
            config ?: ConfigLoader.load(workspace),
            new ReadOnlyProcess(new Redaction(repository)),
            binaryDownload,
            scriptConsole
        )
    }

    private void writeProperties(String content) {
        new File(workspace, 'integrations/jenkins/jenkins.properties').setText(content, 'UTF-8')
    }

    private static String defaultProperties() {
        'primary.url=https://jenkins.example\nprimary.user=bot\nprimary.token=secret-token\n'
    }

    private int exitCode(Map payload) {
        JenkinsOperatorReport.exitCodeFor(JenkinsOperatorReport.fromPayload(payload), new ExitCodes(repository))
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

    private static class JsonOutputWrapper {
        static String json(Object value) {
            groovy.json.JsonOutput.toJson(value)
        }
    }

    static class FakeCredentialProvider {
        final Map domainCredentialsMap

        FakeCredentialProvider(FakeCredential credential) {
            domainCredentialsMap = [
                (new FakeDomain()): [credential]
            ]
        }
    }

    static class FakeDomain {
        String name
    }

    static class FakeCredential {
        final String id

        FakeCredential(String id) {
            this.id = id
        }

        String getSecretToken() {
            'plain-secret'
        }

        String getPassword() {
            'bad\u001Bsecret'
        }

        InputStream getContent() {
            new ByteArrayInputStream([0, 1, 2] as byte[])
        }

        List<String> getPrivateKeys() {
            ['private-one', 'private-two']
        }
    }
}
