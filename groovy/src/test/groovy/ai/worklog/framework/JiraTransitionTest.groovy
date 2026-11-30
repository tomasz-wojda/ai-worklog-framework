package ai.worklog.framework

import ai.worklog.framework.adapters.JiraOperatorAdapter
import ai.worklog.framework.adapters.JiraTransitionAdapter
import ai.worklog.framework.adapters.JsonWriteHttp
import ai.worklog.framework.adapters.ReadOnlyHttp
import ai.worklog.framework.commands.JiraCommands
import ai.worklog.framework.core.ExitCodes
import ai.worklog.framework.core.FrameworkPaths
import ai.worklog.framework.core.Redaction
import ai.worklog.framework.core.Status
import ai.worklog.framework.jira.JiraOperatorReport
import groovy.json.JsonOutput
import groovy.test.GroovyTestCase

class JiraTransitionTest extends GroovyTestCase {
    private static final Map STATUSES = [
        'Nowe': [id: '10214', category: 'new'],
        'W trakcie': [id: '3', category: 'indeterminate'],
        'Zakończone': [id: '10219', category: 'done'],
        'Odrzucone': [id: '10216', category: 'done'],
        'ZAWIESZONE': [id: '10127', category: 'indeterminate']
    ]

    private File repository
    private File workspace
    private FrameworkPaths paths
    private Map rules

    void setUp() {
        repository = new File('..').canonicalFile
        workspace = File.createTempDir('ai-worklog-', '-jira-transition-test')
        new File(workspace, 'integrations/jira').mkdirs()
        new File(workspace, 'integrations/jira/jira.properties').text =
            'jira.url=https://jira.example\njira.token=top-secret-token\n'
        paths = new FrameworkPaths(workspace)
        rules = JiraCommands.loadRules(repository, paths)
    }

    void tearDown() {
        workspace.deleteDir()
    }

    void testTransitionsListsTargetsResolutionAndCloseCandidates() {
        Map state = jiraState('W trakcie')
        Map report = workflowAdapter(state).transitions('DEVOPS-1')
        assertEquals(Status.READY, report.status)
        assertEquals([name: 'W trakcie', id: '3', category: 'indeterminate', resolution: '', project: 'DEVOPS'],
            report.issue_status)
        assertEquals(['81', '21', '31', '71'], report.items*.id)
        Map close = report.items.find { it.id == '31' }
        assertTrue(close.close_candidate)
        assertTrue(close.resolution_required)
        assertEquals(['Zrealizowane', 'Wycofane'], close.resolution_values)
        assertFalse(report.items.find { it.id == '81' }.close_candidate)
        assertFalse(report.items.find { it.id == '21' }.close_candidate)
        assertEquals([], state.posts)
        Map rendered = JiraOperatorReport.fromPayload(report).toMap(new Redaction(repository))
        assertEquals('W trakcie', rendered.issue_status.name)
        assertFalse(rendered.containsKey('dry_run'))
        assertFalse(JsonOutput.toJson(rendered).contains('top-secret-token'))
    }

    void testTransitionDryRunThenApplyPostsOnceAndVerifies() {
        Map state = jiraState('Nowe')
        JiraTransitionAdapter adapter = workflowAdapter(state)
        Map dry = adapter.transition('DEVOPS-1', 'w trakcie', null, null, false)
        assertEquals(Status.READY, dry.status)
        assertTrue(dry.dry_run)
        assertFalse(dry.applied)
        assertEquals('11', dry.items[0].transition_id)
        assertEquals([], state.posts)
        Map applied = adapter.transition('DEVOPS-1', 'W trakcie', null, null, true)
        assertEquals(Status.READY, applied.status)
        assertTrue(applied.applied)
        assertEquals(1, state.posts.size())
        assertEquals('https://jira.example/rest/api/2/issue/DEVOPS-1/transitions', state.posts[0].url)
        assertEquals([transition: [id: '11']], state.posts[0].payload)
        assertEquals('W trakcie', applied.issue_status.name)
        assertEquals(204, applied.items[0].http_code)
        assertTrue(JiraOperatorReport.fromPayload(applied).renderHuman(new Redaction(repository))
            .contains('Issue status: W trakcie (indeterminate)'))
    }

    void testTransitionRejectsUnavailableAmbiguousAndUnknownTargets() {
        Map state = jiraState('Nowe')
        Map unavailable = workflowAdapter(state).transition('DEVOPS-1', null, '31', null, true)
        assertEquals('user', unavailable.error_kind)
        assertTrue(unavailable.message.startsWith('Transition 31 is not available from Nowe; available: 11 Do realizacji'))
        Map unknown = workflowAdapter(state).transition('DEVOPS-1', 'Gotowe', null, null, true)
        assertEquals('user', unknown.error_kind)
        assertTrue(unknown.message.startsWith('No transition to Gotowe from Nowe'))
        Map flow = workflow()
        flow['Nowe'] << move('12', 'Start', 'W trakcie')
        Map ambiguousState = jiraState('Nowe', 'DEVOPS', flow)
        Map ambiguous = workflowAdapter(ambiguousState).transition('DEVOPS-1', 'W trakcie', null, null, true)
        assertEquals('user', ambiguous.error_kind)
        assertTrue(ambiguous.message.startsWith('Several transitions lead to W trakcie'))
        assertEquals([], state.posts)
        assertEquals([], ambiguousState.posts)
    }

    void testTransitionResolutionDefaultsExplicitDisallowedAndRequiredFields() {
        Map defaulted = jiraState('W trakcie')
        Map report = workflowAdapter(defaulted).transition('DEVOPS-1', 'Zakończone', null, null, true)
        assertEquals(Status.READY, report.status)
        assertEquals([transition: [id: '31'], fields: [resolution: [name: 'Zrealizowane']]], defaulted.posts[0].payload)
        assertEquals('Zrealizowane', report.items[0].resolution)
        assertEquals('Zrealizowane', report.issue_status.resolution)
        Map explicit = jiraState('W trakcie')
        workflowAdapter(explicit).transition('DEVOPS-1', 'Zakończone', null, 'Wycofane', true)
        assertEquals('Wycofane', explicit.posts[0].payload.fields.resolution.name)
        Map disallowed = workflowAdapter(jiraState('W trakcie')).transition('DEVOPS-1', 'Zakończone', null, 'Nieznane', true)
        assertEquals('user', disallowed.error_kind)
        assertTrue(disallowed.message.startsWith('Resolution Nieznane is not allowed for Zamknij'))
        Map noField = workflowAdapter(jiraState('Nowe')).transition('DEVOPS-1', 'W trakcie', null, 'Zrealizowane', false)
        assertEquals('Transition Do realizacji does not take a resolution', noField.message)
        Map flow = workflow()
        flow['Nowe'] = [move('11', 'Do realizacji', 'W trakcie', [customfield_1: [required: true, name: 'Team']])]
        Map required = jiraState('Nowe', 'DEVOPS', flow)
        Map refused = workflowAdapter(required).transition('DEVOPS-1', 'W trakcie', null, null, true)
        assertEquals('user', refused.error_kind)
        assertEquals(
            'Transition Do realizacji requires fields the operator does not set: Team; use the Jira UI',
            refused.message
        )
        assertEquals([], required.posts)
    }

    void testCloseWalksDevopsPathAndNeverRejects() {
        Map state = jiraState('Nowe')
        JiraTransitionAdapter adapter = workflowAdapter(state)
        Map dry = adapter.close('DEVOPS-1', null, false)
        assertEquals(Status.READY, dry.status)
        assertEquals(['11'], dry.items*.transition_id)
        assertTrue(dry.message.startsWith('Dry-run only'))
        assertEquals([], state.posts)
        Map report = adapter.close('DEVOPS-1', null, true)
        assertEquals(Status.READY, report.status)
        assertTrue(report.applied)
        assertEquals(
            [[transition: [id: '11']], [transition: [id: '31'], fields: [resolution: [name: 'Zrealizowane']]]],
            state.posts*.payload
        )
        assertEquals(['11', '31'], report.items*.transition_id)
        assertEquals('Zakończone', report.issue_status.name)
        assertEquals('Zrealizowane', report.issue_status.resolution)
        assertEquals('Closed in 2 step(s)', report.message)
    }

    void testCloseAlreadyClosedRejectedAmbiguousNoPathAndStepLimit() {
        Map done = jiraState('Zakończone')
        Map already = workflowAdapter(done).close('DEVOPS-1', null, true)
        assertEquals(Status.READY, already.status)
        assertFalse(already.applied)
        assertEquals('Already closed: Zakończone', already.message)
        assertEquals([], done.posts)
        Map rejected = workflowAdapter(jiraState('Odrzucone')).close('DEVOPS-1', null, true)
        assertEquals('user', rejected.error_kind)
        assertEquals('Odrzucone is a rejection status; close does not reopen issues', rejected.message)
        Map flow = workflow()
        flow['W trakcie'] << move('32', 'Gotowe', 'Zakończone')
        Map ambiguous = workflowAdapter(jiraState('W trakcie', 'DEVOPS', flow)).close('DEVOPS-1', null, true)
        assertEquals('user', ambiguous.error_kind)
        assertTrue(ambiguous.message.contains('several closing transitions are available'))
        Map other = jiraState('Nowe', 'CWP')
        Map noPath = workflowAdapter(other).close('CWP-1', null, true)
        assertEquals('user', noPath.error_kind)
        assertTrue(noPath.message.startsWith('No close path from Nowe: available: 11 Do realizacji -> W trakcie'))
        assertTrue(noPath.message.contains('transition.close_via'))
        assertEquals([], other.posts)
        rules.transition.close_max_steps = 1
        Map limited = jiraState('Nowe')
        Map limit = workflowAdapter(limited).close('DEVOPS-1', null, true)
        assertEquals(Status.ERROR, limit.status)
        assertEquals('No done status reached within 1 step(s)', limit.message)
        assertTrue(limit.applied)
        assertEquals(1, limited.posts.size())
    }

    void testCloseStopsOnVerificationMismatchAuthAndHttpError() {
        Map stuck = jiraState('W trakcie')
        Map mismatch = workflowAdapter(stuck, { method, url, headers, payload, timeout, errorMax, responseMax ->
            stuck.posts << [url: url, payload: payload]
            [code: 204, body: '', error: '']
        }).close('DEVOPS-1', null, true)
        assertEquals(Status.ERROR, mismatch.status)
        assertEquals('Stopped at step 1: Verification failed: status is W trakcie, expected Zakończone', mismatch.message)
        assertTrue(mismatch.applied)
        Map unauthorized = workflowAdapter(jiraState('W trakcie'), { method, url, headers, payload, timeout, errorMax, responseMax ->
            [code: 401, body: '', error: 'HTTP 401']
        }).close('DEVOPS-1', null, true)
        assertEquals(Status.BLOCKED, unauthorized.status)
        assertFalse(unauthorized.applied)
        assertEquals(401, unauthorized.items[0].http_code)
        Map rejected = workflowAdapter(jiraState('W trakcie'), { method, url, headers, payload, timeout, errorMax, responseMax ->
            [code: 400, body: JsonOutput.toJson([errorMessages: ['Brak uprawnień'], errors: [resolution: 'Field required']]), error: 'HTTP 400']
        }).transition('DEVOPS-1', 'Zakończone', null, null, true)
        assertEquals(Status.ERROR, rejected.status)
        assertEquals('Jira returned HTTP 400: Brak uprawnień; resolution: Field required', rejected.message)
        assertFalse(rejected.applied)
        Map missing = new JiraTransitionAdapter(
            new JiraOperatorAdapter(paths, new ReadOnlyHttp(requestHandler: { method, url, headers, timeout ->
                [code: 404, body: '', error: '']
            }), rules),
            new JsonWriteHttp(),
            rules
        ).transitions('DEVOPS-404')
        assertEquals('user', missing.error_kind)
        assertEquals('Jira item not found', missing.message)
    }

    void testTransitionCliValidatesTargetSelection() {
        ExitCodes exitCodes = new ExitCodes(repository)
        [
            ['DEVOPS-1'],
            ['DEVOPS-1', '--to', 'W trakcie', '--id', '11'],
            ['DEVOPS-1', '--id', 'abc'],
            ['devops-1', '--to', 'W trakcie']
        ].each { List<String> args ->
            assertEquals(exitCodes.userError, JiraCommands.run('transition', args, repository, paths))
        }
    }

    private JiraTransitionAdapter workflowAdapter(Map state, Closure<Map> write = null) {
        new JiraTransitionAdapter(
            new JiraOperatorAdapter(paths, new ReadOnlyHttp(requestHandler: reader(state)), rules),
            new JsonWriteHttp(requestHandler: write ?: writer(state)),
            rules
        )
    }

    private static Map jiraState(String status, String project = 'DEVOPS', Map flow = workflow()) {
        [status: status, project: project, flow: flow, posts: [], resolution: null]
    }

    private static Closure<Map> reader(Map state) {
        return { method, url, headers, timeout ->
            if (url.contains('/transitions?expand=transitions.fields')) {
                return response([transitions: state.flow[state.status] ?: []])
            }
            if (url.contains('?fields=status,resolution,project')) {
                return response([fields: [
                    status: statusJson(state.status.toString()),
                    resolution: state.resolution ? [name: state.resolution] : null,
                    project: [key: state.project]
                ]])
            }
            [code: 404, body: '', error: '']
        }
    }

    private static Closure<Map> writer(Map state) {
        return { method, url, headers, payload, timeout, errorMax, responseMax ->
            state.posts << [url: url, payload: payload]
            Map chosen = ((List<Map>) state.flow[state.status]).find { it.id == payload.transition.id }
            state.status = chosen.to.name
            state.resolution = payload.fields?.resolution?.name
            [code: 204, body: '', error: '']
        }
    }

    private static Map workflow() {
        [
            'Nowe': [move('11', 'Do realizacji', 'W trakcie'), move('81', 'Odrzucone', 'Odrzucone')],
            'W trakcie': [
                move('81', 'Odrzucone', 'Odrzucone'),
                move('21', 'Cofnij do Nowe', 'Nowe'),
                move('31', 'Zamknij', 'Zakończone', resolutionField()),
                move('71', 'Zawieś', 'ZAWIESZONE')
            ],
            'Zakończone': [move('81', 'Odrzucone', 'Odrzucone'), move('41', 'Otwórz ponownie', 'W trakcie')],
            'Odrzucone': [move('41', 'Otwórz ponownie', 'W trakcie')]
        ]
    }

    private static Map move(String id, String name, String target, Map fields = [:]) {
        [id: id, name: name, to: statusJson(target), fields: fields]
    }

    private static Map resolutionField() {
        [resolution: [
            required: true,
            name: 'Resolution',
            allowedValues: [[id: '1', name: 'Zrealizowane'], [id: '2', name: 'Wycofane']]
        ]]
    }

    private static Map statusJson(String name) {
        [id: STATUSES[name].id, name: name, statusCategory: [key: STATUSES[name].category]]
    }

    private static Map response(Object payload) {
        [code: 200, body: JsonOutput.toJson(payload), error: '']
    }
}
