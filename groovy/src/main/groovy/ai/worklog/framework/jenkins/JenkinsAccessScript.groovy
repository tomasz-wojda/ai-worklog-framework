package ai.worklog.framework.jenkins

import groovy.json.JsonOutput

import java.nio.charset.StandardCharsets
import java.util.Base64

class JenkinsAccessScript {
    static final Map<String, String> ROLE_TYPES = [global: 'Global', project: 'Project', agent: 'Slave']
    static final int MAX_PERMISSIONS = 20
    static final int MAX_ITEM_CHARACTERS = 512
    static final int MAX_ROLE_NAME_CHARACTERS = 128
    static final String PERMISSION_PATTERN = '^[A-Za-z0-9_$]+(\\.[A-Za-z0-9_$]+)+$'
    static final List<String> USER_REFUSALS = [
        'strategy_unsupported', 'strategy_mismatch', 'revoke_unsupported', 'user_not_found', 'role_missing',
        'permission_unknown', 'permission_forbidden', 'item_missing', 'item_not_matrix', 'already_granted',
        'not_granted', 'group_entry', 'self_revoke'
    ]

    private static final String PRELUDE = '''
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.nio.charset.StandardCharsets
import java.util.Base64

def params = new JsonSlurper().parseText(
    new String(Base64.decoder.decode('__PARAMS__'), StandardCharsets.UTF_8)
)
def instance = jenkins.model.Jenkins.get()
def loader = instance.pluginManager.uberClassLoader
def realm = instance.securityRealm
def userIds = realm.userIdStrategy
def groupIds = realm.groupIdStrategy
def strategy = instance.authorizationStrategy
String strategyClass = strategy?.class?.name ?: ''
String strategyName = [
    'com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy': 'role-based',
    'hudson.security.GlobalMatrixAuthorizationStrategy': 'global-matrix',
    'hudson.security.ProjectMatrixAuthorizationStrategy': 'project-matrix'
][strategyClass] ?: 'unsupported'
def context = [
    strategy: strategyName,
    strategy_class: strategyClass,
    realm: realm?.class?.name ?: '',
    item: params.item,
    login: params.login,
    found: null,
    display_name: null,
    groups: null
]
def failure = { String code, Map extra = [:] -> [status: 'error', code: code] + extra }
def matrixProperties = [
    'hudson.security.AuthorizationMatrixProperty',
    'com.cloudbees.hudson.plugins.folder.properties.AuthorizationMatrixProperty'
]
def roleTypeClass = strategyName == 'role-based' ?
    loader.loadClass('com.synopsys.arc.jenkins.plugins.rolestrategy.RoleType') : null

def lookupUser = { String login ->
    try {
        def details = realm.loadUserByUsername2(login)
        List groups = (details.authorities ?: [])
            .collect { it.authority?.toString() }
            .findAll { it && it != 'authenticated' }
            .unique()
        context.found = true
        context.groups = groups.size()
        context.display_name = hudson.model.User.getById(details.username ?: login, false)?.fullName
        groups
    } catch (Exception exception) {
        if (exception.class.simpleName != 'UsernameNotFoundException') {
            throw exception
        }
        context.found = false
        context.groups = 0
        []
    }
}

def via = { String type, String sid, String login, List groups ->
    boolean isUser = login && userIds.equals(sid, login)
    String group = groups.find { groupIds.equals(sid, it) }
    if (type == 'USER') {
        return isUser ? 'user' : null
    }
    if (type == 'GROUP') {
        return group ? "group:${group}".toString() : null
    }
    isUser ? 'either' : (group ? "group:${group}".toString() : null)
}

def findItem = { String path ->
    def item = instance.getItemByFullName(path)
    if (item != null) {
        return [item: item, similar: []]
    }
    String lower = path.toLowerCase()
    List similar = []
    for (def candidate : instance.allItems(hudson.model.Item)) {
        String name = candidate.fullName
        if (name.toLowerCase().startsWith(lower)) {
            similar << name
            if (similar.size() >= 5) {
                break
            }
        }
    }
    [item: null, similar: similar.sort()]
}

def matrixProperty = { item ->
    def raw
    try {
        raw = item.getProperties()
    } catch (MissingMethodException ignored) {
        return null
    }
    def values = raw instanceof Map ? raw.values() : raw
    values?.find { it != null && it.class.name in matrixProperties }
}

def roleMapOf = { String type -> strategy.getRoleMap(Enum.valueOf(roleTypeClass, params.role_types[type])) }
def memberOf = { entry -> "${entry.type.name()}:${entry.sid}".toString() }
def roleRow = { String type, role, Collection entries ->
    [
        kind: 'role',
        role_type: type,
        role_name: role.name,
        pattern: role.pattern?.pattern(),
        permissions: role.permissions*.id.sort(),
        members: entries.collect { memberOf(it) }.sort()
    ]
}
'''

    private static final String READ_BODY = '''
def compute = {
    if (strategyName == 'unsupported') {
        return failure('strategy_unsupported')
    }
    List groups = params.login ? lookupUser(params.login) : []
    def target = null
    if (params.item) {
        def located = findItem(params.item)
        if (located.item == null) {
            return failure('item_missing', [similar: located.similar])
        }
        target = located.item
    }
    List rows = []
    if (strategyName == 'role-based') {
        List types = params.role ? [params.role.type] : params.role_types.keySet().toList()
        boolean roleSeen = false
        for (String type : types) {
            def map = roleMapOf(type)
            def granted = map.grantedRolesEntries
            for (def role : map.roles) {
                if (params.role && role.name != params.role.name) {
                    continue
                }
                roleSeen = true
                if (target != null && (type != 'project' || !role.pattern.matcher(target.fullName).matches())) {
                    continue
                }
                Collection entries = granted[role] ?: []
                Map row = roleRow(type, role, entries)
                if (params.login) {
                    List matches = entries.collect { via(it.type.name(), it.sid, params.login, groups) }.findAll { it }
                    if (!matches) {
                        continue
                    }
                    row.via = matches.unique().join(',')
                }
                rows << row
            }
        }
        if (params.role && !roleSeen) {
            return failure('role_missing')
        }
    } else {
        if (params.role) {
            return failure('strategy_mismatch')
        }
        def container = strategy
        String scope = 'global'
        if (target != null) {
            if (strategyName != 'project-matrix') {
                return failure('strategy_mismatch')
            }
            container = matrixProperty(target)
            if (container == null) {
                return failure('item_not_matrix')
            }
            scope = 'item'
        }
        Map bySid = [:]
        container.grantedPermissionEntries.each { permission, entries ->
            entries.each { entry ->
                String key = memberOf(entry)
                if (!bySid.containsKey(key)) {
                    bySid[key] = [type: entry.type.name(), sid: entry.sid, permissions: []]
                }
                bySid[key].permissions << permission.id
            }
        }
        bySid.keySet().sort().each { String key ->
            Map entry = bySid[key]
            Map row = [kind: 'matrix', scope: scope, sid: key, permissions: entry.permissions.unique().sort()]
            if (params.login) {
                String matched = via(entry.type, entry.sid, params.login, groups)
                if (!matched) {
                    return
                }
                row.via = matched
            }
            rows << row
        }
    }
    boolean truncated = rows.size() > (params.max_entries as int)
    [items: truncated ? rows.take(params.max_entries as int) : rows, truncated: truncated]
}
'''

    private static final String CHANGE_BODY = '''
def compute = {
    if (strategyName == 'unsupported') {
        return failure('strategy_unsupported')
    }
    boolean grant = params.operation == 'grant'
    boolean apply = params.mode == 'apply'
    List groups = lookupUser(params.login)
    if (!context.found) {
        return failure('user_not_found')
    }
    String self = jenkins.model.Jenkins.getAuthentication2()?.name
    if (!grant && self && userIds.equals(self, params.login)) {
        return failure('self_revoke')
    }
    if (strategyName == 'role-based') {
        if (!params.role) {
            return failure('strategy_mismatch')
        }
        def map = roleMapOf(params.role.type)
        def role = map.getRole(params.role.name)
        if (role == null) {
            return failure('role_missing')
        }
        Collection entries = map.grantedRolesEntries[role] ?: []
        List forbidden = role.permissions*.id.findAll { it in params.forbidden }.sort()
        if (grant && forbidden) {
            return failure('permission_forbidden', [permissions: forbidden])
        }
        def direct = entries.find { it.type.name() == 'USER' && userIds.equals(it.sid, params.login) }
        if (grant && direct) {
            return failure('already_granted')
        }
        if (!grant && !direct) {
            List indirect = entries.collect { via(it.type.name(), it.sid, params.login, groups) }.findAll { it }.unique()
            return failure(indirect ? 'group_entry' : 'not_granted', [via: indirect.join(',')])
        }
        Map row = roleRow(params.role.type, role, entries)
        Map result = [
            kind: 'role',
            role_type: row.role_type,
            role_name: row.role_name,
            pattern: row.pattern,
            permissions: row.permissions,
            members_before: row.members,
            change: grant ? "+USER:${params.login}".toString() : "-${memberOf(direct)}".toString()
        ]
        if (!apply) {
            return [items: [result + [applied: false, dry_run: true]]]
        }
        if (grant) {
            def entryClass = loader.loadClass('com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry')
            def typeClass = loader.loadClass('com.michelin.cio.hudson.plugins.rolestrategy.AuthorizationType')
            map.assignRole(role, entryClass.newInstance(Enum.valueOf(typeClass, 'USER'), params.login))
        } else {
            map.unAssignRole(role, direct)
        }
        instance.save()
        def after = roleMapOf(params.role.type)
        Collection afterEntries = after.grantedRolesEntries[after.getRole(params.role.name)] ?: []
        boolean present = afterEntries.any { it.type.name() == 'USER' && userIds.equals(it.sid, params.login) }
        boolean verified = grant ? present : !present
        Map applied = result + [
            members_after: afterEntries.collect { memberOf(it) }.sort(),
            applied: true,
            dry_run: false,
            verified: verified
        ]
        return verified ? [items: [applied]] : failure('verify_failed', [items: [applied]])
    }
    if (!grant) {
        return failure('revoke_unsupported')
    }
    if (params.role) {
        return failure('strategy_mismatch')
    }
    List unknown = []
    List permissions = []
    params.permissions.each { String id ->
        def permission = hudson.security.Permission.fromId(id)
        if (permission == null) {
            unknown << id
        } else {
            permissions << permission
        }
    }
    if (unknown) {
        return failure('permission_unknown', [permissions: unknown])
    }
    List forbidden = permissions*.id.findAll { it in params.forbidden }.sort()
    if (forbidden) {
        return failure('permission_forbidden', [permissions: forbidden])
    }
    def container = strategy
    def owner = null
    String scope = 'global'
    if (params.item) {
        if (strategyName != 'project-matrix') {
            return failure('strategy_mismatch')
        }
        def located = findItem(params.item)
        if (located.item == null) {
            return failure('item_missing', [similar: located.similar])
        }
        owner = located.item
        container = matrixProperty(owner)
        if (container == null) {
            return failure('item_not_matrix')
        }
        scope = 'item'
    }
    def entryClass = loader.loadClass('org.jenkinsci.plugins.matrixauth.PermissionEntry')
    def typeClass = loader.loadClass('org.jenkinsci.plugins.matrixauth.AuthorizationType')
    def entry = entryClass.newInstance(Enum.valueOf(typeClass, 'USER'), params.login)
    List missing = permissions.findAll { !container.hasExplicitPermission(entry, it) }
    if (!missing) {
        return failure('already_granted')
    }
    Map result = [
        kind: 'matrix',
        scope: scope,
        sid: "USER:${params.login}".toString(),
        permissions_before: (permissions - missing)*.id.sort(),
        change: missing*.id.sort().collect { "+${it}".toString() }
    ]
    if (!apply) {
        return [items: [result + [applied: false, dry_run: true]]]
    }
    missing.each { container.add(it, entry) }
    if (owner != null) {
        owner.save()
    } else {
        instance.save()
    }
    boolean verified = permissions.every { container.hasExplicitPermission(entry, it) }
    Map applied = result + [
        permissions_after: permissions.findAll { container.hasExplicitPermission(entry, it) }*.id.sort(),
        applied: true,
        dry_run: false,
        verified: verified
    ]
    verified ? [items: [applied]] : failure('verify_failed', [items: [applied]])
}
'''

    private static final String EPILOGUE = '''
try {
    def result = compute()
    print JsonOutput.toJson([status: 'ok'] + context + result)
} catch (Exception exception) {
    print JsonOutput.toJson([status: 'error', code: 'access_failed', exception_class: exception.class.name] + context)
}
'''

    static final String READ_TEMPLATE = PRELUDE + READ_BODY + EPILOGUE
    static final String CHANGE_TEMPLATE = PRELUDE + CHANGE_BODY + EPILOGUE

    static String validateLogin(String login, String pattern) {
        if (!(login ==~ pattern)) {
            throw new IllegalArgumentException("Invalid login: '${login}'")
        }
        login
    }

    static Map parseRole(String spec) {
        int separator = spec?.indexOf(':') ?: -1
        String type = separator > 0 ? spec.substring(0, separator) : ''
        String name = separator > 0 ? spec.substring(separator + 1) : ''
        if (!ROLE_TYPES.containsKey(type) || !name.trim() || name != name.trim()) {
            throw new IllegalArgumentException("Invalid role: '${spec}' (expected global|project|agent:NAME)")
        }
        if (name.length() > MAX_ROLE_NAME_CHARACTERS || hasControlCharacters(name)) {
            throw new IllegalArgumentException("Invalid role: '${spec}'")
        }
        [type: type, name: name]
    }

    static List<String> validatePermissions(List<String> permissions) {
        List<String> unique = (permissions ?: []).unique(false)
        if (unique.size() > MAX_PERMISSIONS) {
            throw new IllegalArgumentException("Invalid permission list: at most ${MAX_PERMISSIONS} permissions")
        }
        unique.each { String permission ->
            if (!(permission ==~ PERMISSION_PATTERN)) {
                throw new IllegalArgumentException("Invalid permission: '${permission}'")
            }
        }
        unique
    }

    static String validateItem(String item) {
        if (!item?.trim() || item != item.trim() || item.length() > MAX_ITEM_CHARACTERS ||
            hasControlCharacters(item) || item.startsWith('/') || item.endsWith('/') || item.contains('//')) {
            throw new IllegalArgumentException("Invalid item: '${item}'")
        }
        item
    }

    static String renderRead(String login, String item, Map role, int maxEntries) {
        render(READ_TEMPLATE, [
            login: login,
            item: item,
            role: role,
            max_entries: maxEntries,
            role_types: ROLE_TYPES
        ])
    }

    static String renderChange(
        String operation,
        boolean apply,
        String login,
        Map role,
        List<String> permissions,
        String item,
        List<String> forbidden
    ) {
        render(CHANGE_TEMPLATE, [
            operation: operation,
            mode: apply ? 'apply' : 'plan',
            login: login,
            role: role,
            permissions: permissions ?: [],
            item: item,
            forbidden: forbidden ?: [],
            role_types: ROLE_TYPES
        ])
    }

    static String target(Map role, List<String> permissions, String item) {
        String subject = role ? "${role.type}:${role.name}" : (permissions ?: []).join(', ')
        item ? "${subject} on ${item}".toString() : subject.toString()
    }

    static String errorMessage(String code, Map payload, Map request) {
        String login = request.login ?: payload.login ?: ''
        String target = request.target ?: ''
        String strategy = payload.strategy ?: 'unknown'
        switch (code) {
            case 'strategy_unsupported':
                return "Authorization strategy not supported: ${payload.strategy_class ?: 'unknown'}"
            case 'strategy_mismatch':
                return "Option does not fit the ${strategy} controller: --role needs role-based, " +
                    '--permission needs a matrix, --item on a matrix needs project-matrix'
            case 'revoke_unsupported':
                return "access-revoke supports role-based controllers only; controller uses ${strategy}"
            case 'user_not_found':
                return "User '${login}' not found in security realm"
            case 'role_missing':
                return "Role ${request.role ?: target} not found"
            case 'permission_unknown':
                return "Invalid permission: ${(payload.permissions ?: []).join(', ')}"
            case 'permission_forbidden':
                return "Refused: forbidden permission ${(payload.permissions ?: []).join(', ')}"
            case 'item_missing':
                List similar = (List) (payload.similar ?: [])
                return "Item '${request.item}' not found" + (similar ? "; similar: ${similar.join(', ')}" : '')
            case 'item_not_matrix':
                return "Item '${request.item}' has no matrix authorization property"
            case 'already_granted':
                return "User '${login}' already granted ${target}"
            case 'not_granted':
                return "User '${login}' has no direct user entry in ${target}"
            case 'group_entry':
                return "User '${login}' holds ${target} only via ${payload.via}; change that entry in Jenkins"
            case 'self_revoke':
                return "Refused: '${login}' is the account this tool authenticates as"
            case 'verify_failed':
                return "Change saved but verification failed for ${target}"
            default:
                return "Access script failed: ${payload.exception_class ?: code ?: 'unknown'}"
        }
    }

    private static boolean hasControlCharacters(String value) {
        value.toCharArray().any { Character.isISOControl(it) }
    }

    private static String render(String template, Map params) {
        template.replace('__PARAMS__', encode(JsonOutput.toJson(params)))
    }

    private static String encode(String value) {
        Base64.encoder.encodeToString(value.getBytes(StandardCharsets.UTF_8))
    }
}
