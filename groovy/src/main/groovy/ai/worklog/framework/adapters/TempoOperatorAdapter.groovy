package ai.worklog.framework.adapters

import ai.worklog.framework.core.Status

class TempoOperatorAdapter {
    final JiraOperatorAdapter jira
    final JsonWriteHttp writeHttp
    final Map rules

    TempoOperatorAdapter(JiraOperatorAdapter jira, JsonWriteHttp writeHttp, Map rules) {
        this.jira = jira
        this.writeHttp = writeHttp
        this.rules = rules
    }

    Map daily(String date) {
        Map credentials = jira.credentials()
        if (!credentials) {
            return JiraOperatorAdapter.blocked(
                'tempo',
                'Jira credentials unavailable',
                [date: date]
            )
        }
        Map userResult = jira.get(jira.apiPath('myself'), credentials)
        if (userResult.failure) {
            return JiraOperatorAdapter.failure('tempo', userResult, [date: date])
        }
        Map user = (Map) userResult.data
        String username = user.name?.toString() ?: user.key?.toString() ?: ''
        if (!username) {
            return JiraOperatorAdapter.report(
                'tempo',
                Status.ERROR,
                [],
                [date: date, message: 'Jira user has no username']
            )
        }
        String query = [
            dateFrom: date,
            dateTo: date,
            username: username
        ].collect { key, value ->
            "${URLEncoder.encode(key.toString(), 'UTF-8')}=${URLEncoder.encode(value.toString(), 'UTF-8')}"
        }.join('&')
        Map result = jira.get("${jira.apiPath('tempo_worklogs')}?${query}", credentials)
        if (result.failure) {
            return JiraOperatorAdapter.failure('tempo', result, [date: date])
        }
        if (!(result.data instanceof List)) {
            return JiraOperatorAdapter.report(
                'tempo',
                Status.ERROR,
                [],
                [date: date, message: 'Malformed Tempo response']
            )
        }
        List<Map> items = ((List<Map>) result.data).collect { Map worklog ->
            String issueKey = worklog.issue?.key?.toString() ?: ''
            [
                worklog_id: (worklog.id ?: worklog.tempoWorklogId)?.toString() ?: '',
                issue_key: issueKey,
                issue_summary: worklog.issue?.summary?.toString() ?: '',
                project: issueKey.contains('-') ? issueKey.split('-')[0] : '',
                time_spent_seconds: (worklog.timeSpentSeconds ?: 0) as long,
                comment: worklog.comment?.toString() ?: '',
                started: worklog.dateStarted?.toString() ?: ''
            ]
        }.sort { it.started }
        long total = items.sum { (it.time_spent_seconds ?: 0) as long } ?: 0L
        JiraOperatorAdapter.report(
            'tempo',
            Status.READY,
            items,
            [
                date: date,
                totals: [
                    entries: items.size(),
                    tickets: items*.issue_key.toSet().size(),
                    time_spent_seconds: total
                ]
            ]
        )
    }

    Map logTime(
        String ticketKey,
        String date,
        long seconds,
        String comment,
        boolean apply
    ) {
        Map credentials = jira.credentials()
        if (!credentials) {
            return JiraOperatorAdapter.blocked(
                'log-time',
                'Jira credentials unavailable',
                [
                    ticket_key: ticketKey,
                    date: date,
                    dry_run: !apply,
                    applied: false
                ]
            )
        }
        int maximum = ((Map) rules.limits).comment_max_characters as int
        if (!comment || comment.size() > maximum) {
            return JiraOperatorAdapter.report(
                'log-time',
                Status.ERROR,
                [],
                [
                    ticket_key: ticketKey,
                    date: date,
                    dry_run: !apply,
                    applied: false,
                    message: "Comment must contain 1-${maximum} characters",
                    error_kind: 'user'
                ]
            )
        }
        Map item = [
            issue_key: ticketKey,
            date_started: date,
            time_spent_seconds: seconds,
            comment: comment
        ]
        if (!apply) {
            return JiraOperatorAdapter.report(
                'log-time',
                Status.READY,
                [item],
                [
                    ticket_key: ticketKey,
                    date: date,
                    dry_run: true,
                    applied: false,
                    message: 'Dry-run only; no Tempo worklog created'
                ]
            )
        }
        String url = "${credentials.url.replaceAll(/\/+$/, '')}${jira.apiPath('tempo_worklogs')}"
        Map userResult = jira.get('/rest/api/2/myself', credentials)
        String authorName = ''
        if (!userResult.failure && userResult.data instanceof Map) {
            Map user = (Map) userResult.data
            authorName = user.name?.toString() ?: user.key?.toString() ?: ''
        }
        String started = date.contains('T') ? date : "${date}T10:00:00.000"
        Map payload = [
            comment: comment,
            dateStarted: started,
            timeSpentSeconds: seconds,
            issue: [key: ticketKey],
            worklogAttributes: [[key: '_Kategoria_', value: 'DEVOPS']]
        ]
        if (authorName) {
            payload.author = [name: authorName]
        }
        Map response = writeHttp.post(
            url,
            jira.headers(credentials),
            payload,
            jira.timeout(),
            ((Map) rules.limits).error_body_max_characters as int
        )
        int code = (response.code ?: 0) as int
        if (code < 200 || code >= 300) {
            Status status = code in [401, 403] ? Status.BLOCKED : Status.ERROR
            String detail = response.body?.toString()?.trim() ?: ''
            String message = code ? "Tempo returned HTTP ${code}" : 'Tempo request failed'
            if (detail) {
                message = "${message}: ${detail}"
            }
            return JiraOperatorAdapter.report(
                'log-time',
                status,
                [item],
                [
                    ticket_key: ticketKey,
                    date: date,
                    dry_run: false,
                    applied: false,
                    message: message
                ]
            )
        }
        JiraOperatorAdapter.report(
            'log-time',
            Status.READY,
            [item],
            [
                ticket_key: ticketKey,
                date: date,
                dry_run: false,
                applied: true,
                message: 'Tempo worklog created'
            ]
        )
    }

    Map editComment(String worklogId, String comment, boolean apply) {
        Map context = [dry_run: !apply, applied: false]
        Map credentials = jira.credentials()
        if (!credentials) {
            return JiraOperatorAdapter.blocked('tempo-edit', 'Jira credentials unavailable', context)
        }
        String text = comment?.trim() ?: ''
        int maximum = limits().comment_max_characters as int
        if (!text || text.size() > maximum) {
            return userError(context, "Comment must contain 1-${maximum} characters")
        }
        String path = "${jira.apiPath('tempo_worklogs')}/${worklogId}"
        Map current = jira.get(path, credentials)
        if (current.failure) {
            return JiraOperatorAdapter.failure('tempo-edit', current, context)
        }
        if (!(current.data instanceof Map)) {
            return JiraOperatorAdapter.report('tempo-edit', Status.ERROR, [], context + [message: 'Malformed Tempo response'])
        }
        Map existing = (Map) current.data
        Map me = jira.get(jira.apiPath('myself'), credentials)
        if (me.failure) {
            return JiraOperatorAdapter.failure('tempo-edit', me, context)
        }
        Map user = me.data instanceof Map ? (Map) me.data : [:]
        Map author = existing.author instanceof Map ? (Map) existing.author : [:]
        String authorName = author.name?.toString() ?: author.key?.toString() ?: ''
        String userName = user.name?.toString() ?: user.key?.toString() ?: ''
        String ticketKey = existing.issue?.key?.toString() ?: ''
        Map scope = context + [ticket_key: ticketKey, date: dateOnly(existing.dateStarted)]
        Map item = [
            worklog_id: worklogId,
            issue_key: ticketKey,
            date_started: existing.dateStarted?.toString() ?: '',
            time_spent_seconds: (existing.timeSpentSeconds ?: 0) as long,
            old_comment: existing.comment?.toString() ?: '',
            comment: text
        ]
        if (!authorName || authorName != userName) {
            return userError(
                scope,
                "Worklog ${worklogId} belongs to ${author.displayName ?: 'another user'}; only own worklogs can be edited",
                [item]
            )
        }
        if (item.old_comment == text) {
            return userError(scope, "Worklog ${worklogId} already has this comment", [item])
        }
        if (!apply) {
            return JiraOperatorAdapter.report(
                'tempo-edit',
                Status.READY,
                [item],
                scope + [message: 'Dry-run only; Tempo worklog not changed']
            )
        }
        Map response = writeHttp.put(
            "${credentials.url.replaceAll(/\/+$/, '')}${path}",
            jira.headers(credentials),
            updatePayload(existing, text, ticketKey, authorName),
            jira.timeout(),
            limits().error_body_max_characters as int
        )
        int code = (response.code ?: 0) as int
        if (code < 200 || code >= 300) {
            Status status = code in [401, 403] ? Status.BLOCKED : Status.ERROR
            String detail = response.body?.toString()?.trim() ?: ''
            String message = code ? "Tempo returned HTTP ${code}" : 'Tempo request failed'
            return JiraOperatorAdapter.report(
                'tempo-edit',
                status,
                [item],
                scope + [message: detail ? "${message}: ${detail}" : message]
            )
        }
        verifyEdit(path, credentials, existing, text, item, scope)
    }

    private static Map updatePayload(Map existing, String text, String ticketKey, String authorName) {
        Map payload = [
            comment: text,
            dateStarted: existing.dateStarted,
            timeSpentSeconds: existing.timeSpentSeconds,
            issue: [key: ticketKey],
            author: [name: authorName]
        ]
        if (existing.worklogAttributes instanceof List) {
            payload.worklogAttributes = ((List<Map>) existing.worklogAttributes).collect { Map attribute ->
                [key: attribute.key, value: attribute.value]
            }
        }
        payload
    }

    private Map verifyEdit(String path, Map credentials, Map existing, String text, Map item, Map scope) {
        Map after = jira.get(path, credentials)
        if (after.failure || !(after.data instanceof Map)) {
            return JiraOperatorAdapter.report(
                'tempo-edit',
                Status.ERROR,
                [item],
                scope + [message: 'Tempo accepted the update but the worklog could not be read back']
            )
        }
        Map updated = (Map) after.data
        List<String> mismatches = []
        if (updated.comment?.toString() != text) {
            mismatches << 'comment'
        }
        if (updated.issue?.key?.toString() != existing.issue?.key?.toString()) {
            mismatches << 'issue'
        }
        if ((updated.timeSpentSeconds ?: 0) as long != (existing.timeSpentSeconds ?: 0) as long) {
            mismatches << 'timeSpentSeconds'
        }
        if (dateOnly(updated.dateStarted) != dateOnly(existing.dateStarted)) {
            mismatches << 'dateStarted'
        }
        if (mismatches) {
            return JiraOperatorAdapter.report(
                'tempo-edit',
                Status.ERROR,
                [item],
                scope + [message: "Tempo read-back mismatch: ${mismatches.join(', ')}"]
            )
        }
        JiraOperatorAdapter.report(
            'tempo-edit',
            Status.READY,
            [item],
            scope + [applied: true, message: 'Tempo worklog comment updated']
        )
    }

    private Map limits() {
        (Map) rules.limits
    }

    private static String dateOnly(Object value) {
        String text = value?.toString() ?: ''
        text.size() >= 10 ? text.substring(0, 10) : text
    }

    private static Map userError(Map context, String message, List<Map> items = []) {
        JiraOperatorAdapter.report(
            'tempo-edit',
            Status.ERROR,
            items,
            context + [message: message, error_kind: 'user']
        )
    }
}
