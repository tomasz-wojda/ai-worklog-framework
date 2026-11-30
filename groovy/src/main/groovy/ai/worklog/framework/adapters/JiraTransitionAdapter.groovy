package ai.worklog.framework.adapters

import ai.worklog.framework.core.Status
import groovy.json.JsonSlurper

class JiraTransitionAdapter {
    private static final String MALFORMED_ISSUE = 'Malformed Jira issue response'
    private static final String MALFORMED_TRANSITIONS = 'Malformed Jira transitions response'

    final JiraOperatorAdapter jira
    final JsonWriteHttp writeHttp
    final Map rules

    JiraTransitionAdapter(JiraOperatorAdapter jira, JsonWriteHttp writeHttp, Map rules) {
        this.jira = jira
        this.writeHttp = writeHttp
        this.rules = rules
    }

    Map transitions(String ticketKey) {
        Map context = [ticket_key: ticketKey]
        Map credentials = jira.credentials()
        if (!credentials) {
            return JiraOperatorAdapter.blocked('transitions', 'Jira credentials unavailable', context)
        }
        Map current = issueStatus(ticketKey, credentials)
        if (!current.status) {
            return readFailure('transitions', current, context)
        }
        Map listed = available(ticketKey, credentials)
        if (listed.items == null) {
            return readFailure('transitions', listed, context)
        }
        JiraOperatorAdapter.report('transitions', Status.READY, (List<Map>) listed.items, context + [
            issue_status: current.status
        ])
    }

    Map transition(String ticketKey, String toStatus, String transitionId, String resolution, boolean apply) {
        Map context = [ticket_key: ticketKey, dry_run: !apply, applied: false]
        Map credentials = jira.credentials()
        if (!credentials) {
            return JiraOperatorAdapter.blocked('transition', 'Jira credentials unavailable', context)
        }
        Map current = issueStatus(ticketKey, credentials)
        if (!current.status) {
            return readFailure('transition', current, context)
        }
        Map status = (Map) current.status
        context.issue_status = status
        Map listed = available(ticketKey, credentials)
        if (listed.items == null) {
            return readFailure('transition', listed, context)
        }
        List<Map> options = (List<Map>) listed.items
        Map selected = selectByTarget(options, status.name.toString(), toStatus, transitionId)
        if (selected.error) {
            return userError('transition', context, selected.error.toString(), options)
        }
        Map chosen = (Map) selected.transition
        Map fields = fieldsFor(chosen, resolution)
        if (fields.error) {
            return userError('transition', context, fields.error.toString(), [chosen])
        }
        Map item = stepItem(1, status, chosen, (String) fields.resolution)
        if (!apply) {
            return JiraOperatorAdapter.report('transition', Status.READY, [item], context + [
                message: 'Dry-run only; no Jira transition performed'
            ])
        }
        Map outcome = perform(ticketKey, chosen, (String) fields.resolution, item, credentials)
        if (outcome.error) {
            return JiraOperatorAdapter.report('transition', (Status) outcome.status, [item], context + [
                applied: outcome.posted as boolean,
                issue_status: outcome.issue_status ?: status,
                message: outcome.error
            ])
        }
        JiraOperatorAdapter.report('transition', Status.READY, [item], context + [
            applied: true,
            issue_status: outcome.issue_status,
            message: 'Jira transition performed'
        ])
    }

    Map close(String ticketKey, String resolution, boolean apply) {
        Map context = [ticket_key: ticketKey, dry_run: !apply, applied: false]
        Map credentials = jira.credentials()
        if (!credentials) {
            return JiraOperatorAdapter.blocked('close', 'Jira credentials unavailable', context)
        }
        Map current = issueStatus(ticketKey, credentials)
        if (!current.status) {
            return readFailure('close', current, context)
        }
        Map status = (Map) current.status
        List<String> via = (List<String>) (((Map) (settings().close_via ?: [:]))[status.project] ?: [])
        int maximum = settings().close_max_steps as int
        Set<String> visited = [status.id.toString()] as Set
        List<Map> items = []
        int performed = 0
        while (true) {
            Map stepContext = context + [issue_status: status, applied: performed > 0]
            if (closed(status)) {
                String message = performed ? "Closed in ${performed} step(s)" : "Already closed: ${status.name}"
                return JiraOperatorAdapter.report('close', Status.READY, items, stepContext + [message: message])
            }
            if (excluded(status.name.toString())) {
                return userError('close', stepContext, "${status.name} is a rejection status; close does not reopen issues", items)
            }
            if (items.size() >= maximum) {
                return JiraOperatorAdapter.report('close', Status.ERROR, items, stepContext + [
                    message: "No done status reached within ${maximum} step(s)"
                ])
            }
            Map listed = available(ticketKey, credentials)
            if (listed.items == null) {
                return readFailure('close', listed, stepContext) + [items: items]
            }
            List<Map> options = (List<Map>) listed.items
            Map choice = selectCloseStep(options, via, visited)
            if (choice.error) {
                return userError('close', stepContext, "No close path from ${status.name}: ${choice.error}", items)
            }
            Map chosen = (Map) choice.transition
            Map fields = fieldsFor(chosen, chosen.resolution_field ? resolution : null)
            if (fields.error) {
                return userError('close', stepContext, fields.error.toString(), items + [chosen])
            }
            Map item = stepItem(items.size() + 1, status, chosen, (String) fields.resolution)
            items << item
            if (!apply) {
                return JiraOperatorAdapter.report('close', Status.READY, items, stepContext + [
                    message: 'Dry-run only; first step shown, later steps are chosen after each applied step'
                ])
            }
            Map outcome = perform(ticketKey, chosen, (String) fields.resolution, item, credentials)
            if (outcome.error) {
                return JiraOperatorAdapter.report('close', (Status) outcome.status, items, stepContext + [
                    applied: performed > 0 || outcome.posted,
                    issue_status: outcome.issue_status ?: status,
                    message: "Stopped at step ${item.step}: ${outcome.error}"
                ])
            }
            performed++
            status = (Map) outcome.issue_status
            visited << status.id.toString()
        }
    }

    private Map issueStatus(String ticketKey, Map credentials) {
        Map result = jira.get("${jira.apiPath('issue')}/${ticketKey}?fields=status,resolution,project", credentials)
        if (result.failure) {
            return [failure: result]
        }
        Map fields = result.data instanceof Map && ((Map) result.data).fields instanceof Map ?
            (Map) ((Map) result.data).fields : [:]
        if (!(fields.status instanceof Map)) {
            return [message: MALFORMED_ISSUE]
        }
        Map status = (Map) fields.status
        Map category = status.statusCategory instanceof Map ? (Map) status.statusCategory : [:]
        Map resolution = fields.resolution instanceof Map ? (Map) fields.resolution : [:]
        Map project = fields.project instanceof Map ? (Map) fields.project : [:]
        [status: [
            name: status.name?.toString() ?: '',
            id: status.id?.toString() ?: '',
            category: category.key?.toString() ?: '',
            resolution: resolution.name?.toString() ?: '',
            project: project.key?.toString() ?: ticketKey.replaceAll(/-\d+$/, '')
        ]]
    }

    private Map available(String ticketKey, Map credentials) {
        Map result = jira.get(
            "${jira.apiPath('issue')}/${ticketKey}/transitions?expand=transitions.fields",
            credentials
        )
        if (result.failure) {
            return [failure: result]
        }
        Object rows = result.data instanceof Map ? ((Map) result.data).transitions : null
        if (!(rows instanceof List)) {
            return [message: MALFORMED_TRANSITIONS]
        }
        [items: ((List) rows).findAll { it instanceof Map }.collect { transitionItem((Map) it) }]
    }

    private Map transitionItem(Map raw) {
        Map to = raw.to instanceof Map ? (Map) raw.to : [:]
        Map category = to.statusCategory instanceof Map ? (Map) to.statusCategory : [:]
        Map fields = raw.fields instanceof Map ? (Map) raw.fields : [:]
        Map resolution = fields.resolution instanceof Map ? (Map) fields.resolution : null
        List allowed = resolution?.allowedValues instanceof List ? (List) resolution.allowedValues : []
        List<String> required = fields.findAll { key, field ->
            key != 'resolution' && field instanceof Map && ((Map) field).required
        }.collect { key, field -> (((Map) field).name ?: key).toString() }.sort()
        String target = to.name?.toString() ?: ''
        String targetCategory = category.key?.toString() ?: ''
        [
            id: raw.id?.toString() ?: '',
            name: raw.name?.toString() ?: '',
            to_status: target,
            to_status_id: to.id?.toString() ?: '',
            to_category: targetCategory,
            resolution_field: resolution != null,
            resolution_required: resolution?.required as boolean,
            resolution_values: allowed.findAll { it instanceof Map }.collect { ((Map) it).name?.toString() }.findAll { it },
            required_fields: required,
            close_candidate: targetCategory == 'done' && !excluded(target)
        ]
    }

    private static Map selectByTarget(List<Map> options, String current, String toStatus, String transitionId) {
        if (transitionId) {
            Map match = options.find { it.id == transitionId }
            return match ? [transition: match] :
                [error: "Transition ${transitionId} is not available from ${current}; available: ${describe(options)}"]
        }
        List<Map> matches = options.findAll { it.to_status.toString().equalsIgnoreCase(toStatus) }
        if (!matches) {
            return [error: "No transition to ${toStatus} from ${current}; available: ${describe(options)}"]
        }
        if (matches.size() > 1) {
            return [error: "Several transitions lead to ${toStatus}: ${describe(matches)}; use --transition-id"]
        }
        [transition: matches[0]]
    }

    private static Map selectCloseStep(List<Map> options, List<String> via, Set<String> visited) {
        List<Map> closing = options.findAll { it.close_candidate && !(it.to_status_id in visited) }
        if (closing.size() > 1) {
            return [error: "several closing transitions are available: ${describe(closing)}; use transition --transition-id"]
        }
        if (closing) {
            return [transition: closing[0]]
        }
        for (String target : via) {
            Map next = options.find { it.to_status.toString().equalsIgnoreCase(target) && !(it.to_status_id in visited) }
            if (next) {
                return [transition: next]
            }
        }
        [error: "available: ${describe(options)}; add the intermediate statuses to transition.close_via in " +
            'integrations/jira/jira-operator.json or step with transition --to']
    }

    private Map fieldsFor(Map transition, String requested) {
        if (transition.required_fields) {
            return [error: "Transition ${transition.name} requires fields the operator does not set: " +
                "${((List) transition.required_fields).join(', ')}; use the Jira UI"]
        }
        String value = requested ?: (transition.resolution_required ? settings().default_resolution?.toString() : null)
        if (!value) {
            return [resolution: null]
        }
        if (!transition.resolution_field) {
            return [error: "Transition ${transition.name} does not take a resolution"]
        }
        List values = (List) transition.resolution_values
        if (values && !(value in values)) {
            return [error: "Resolution ${value} is not allowed for ${transition.name}; allowed: ${values.join(', ')}"]
        }
        [resolution: value]
    }

    private Map perform(String ticketKey, Map transition, String resolution, Map item, Map credentials) {
        Map payload = [transition: [id: transition.id]]
        if (resolution) {
            payload.fields = [resolution: [name: resolution]]
        }
        Map response = writeHttp.post(
            "${baseUrl(credentials)}${jira.apiPath('issue')}/${ticketKey}/transitions",
            jira.headers(credentials),
            payload,
            jira.timeout(),
            ((Map) rules.limits).error_body_max_characters as int
        )
        int code = (response.code ?: 0) as int
        item.http_code = code
        if (code < 200 || code >= 300) {
            return [
                posted: false,
                status: code in [401, 403] ? Status.BLOCKED : Status.ERROR,
                error: errorDetail(code, response.body?.toString())
            ]
        }
        Map after = issueStatus(ticketKey, credentials)
        if (!after.status) {
            return [posted: true, status: Status.ERROR, error: 'Transition sent but the issue status could not be read back']
        }
        Map status = (Map) after.status
        if (status.id != transition.to_status_id) {
            return [
                posted: true,
                status: Status.ERROR,
                issue_status: status,
                error: "Verification failed: status is ${status.name}, expected ${transition.to_status}"
            ]
        }
        [posted: true, issue_status: status]
    }

    private boolean closed(Map status) {
        status.category == 'done' && !excluded(status.name.toString())
    }

    private boolean excluded(String statusName) {
        ((List) (settings().close_excluded_statuses ?: [])).any { it.toString().equalsIgnoreCase(statusName) }
    }

    private static Map stepItem(int step, Map from, Map transition, String resolution) {
        Map item = [
            step: step,
            from_status: from.name,
            transition_id: transition.id,
            transition_name: transition.name,
            to_status: transition.to_status,
            to_status_id: transition.to_status_id,
            to_category: transition.to_category
        ]
        resolution ? item + [resolution: resolution] : item
    }

    private static String describe(List<Map> options) {
        options ? options.collect { "${it.id} ${it.name} -> ${it.to_status}" }.join(', ') : 'none'
    }

    private static String errorDetail(int code, String body) {
        if (!code) {
            return 'Jira request failed'
        }
        List<String> details = []
        try {
            Object parsed = body?.trim() ? new JsonSlurper().parseText(body) : null
            if (parsed instanceof Map) {
                Map error = (Map) parsed
                details.addAll(((List) (error.errorMessages ?: []))*.toString())
                if (error.errors instanceof Map) {
                    ((Map) error.errors).each { key, value -> details << "${key}: ${value}".toString() }
                }
            }
        } catch (Exception ignored) {
            details.clear()
        }
        details ? "Jira returned HTTP ${code}: ${details.join('; ')}" : "Jira returned HTTP ${code}"
    }

    private static Map readFailure(String operation, Map outcome, Map context) {
        outcome.failure ?
            JiraOperatorAdapter.failure(operation, (Map) outcome.failure, context) :
            JiraOperatorAdapter.report(operation, Status.ERROR, [], context + [message: outcome.message])
    }

    private static Map userError(String operation, Map context, String message, List<Map> items = []) {
        JiraOperatorAdapter.report(operation, Status.ERROR, items, context + [message: message, error_kind: 'user'])
    }

    private static String baseUrl(Map credentials) {
        credentials.url.toString().replaceAll(/\/+$/, '')
    }

    private Map settings() {
        (Map) (rules.transition ?: [:])
    }
}
