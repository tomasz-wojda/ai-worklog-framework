# Jenkins Operator

```bash
ai-worklog service jenkins controllers
ai-worklog service jenkins health primary
ai-worklog service jenkins job primary folder/job --builds 5 --parameters
ai-worklog service jenkins plugins primary --require workflow-job
ai-worklog service jenkins plugins list primary --unused
ai-worklog service jenkins plugins list primary --unused --deep
ai-worklog service jenkins credentials primary --domain _
ai-worklog service jenkins seed primary seed-job
ai-worklog service jenkins syntax-check Jenkinsfile
ai-worklog service jenkins artifacts primary folder/job last-successful
ai-worklog service jenkins artifacts primary folder/job last-completed
ai-worklog service jenkins artifacts primary folder/job 42
ai-worklog service jenkins download-artifact primary folder/job last-successful dist/app.jar
ai-worklog service jenkins download-artifact primary folder/job 42 dist/app.jar --apply
ai-worklog service jenkins download-artifact primary folder/job 42 dist/app.jar --apply --force
ai-worklog service jenkins job-export primary folder/job
ai-worklog service jenkins job-export primary folder/job --apply
ai-worklog service jenkins job-export primary folder/job --apply --force --cwd
ai-worklog service jenkins run-script primary list-jobs.groovy
ai-worklog service jenkins run-script primary list-jobs.groovy --apply
cat list-jobs.groovy | ai-worklog service jenkins run-script primary - --apply
ai-worklog service jenkins run-script primary --script 'println Jenkins.instance.numExecutors' --apply
ai-worklog service jenkins plugins install primary bouncycastle-api git
ai-worklog service jenkins plugins install primary bouncycastle-api git --apply
ai-worklog service jenkins safe-restart primary
ai-worklog service jenkins safe-restart primary --apply
ai-worklog service jenkins ldap-search primary --query 'mkwiat*|pbakier*'
ai-worklog service jenkins ldap-search primary --query pdasz --limit 10
ai-worklog service jenkins access primary
ai-worklog service jenkins access primary --user user1
ai-worklog service jenkins access primary --user user1 --item Folder1
ai-worklog service jenkins access primary --role project:TeamA
ai-worklog service jenkins access-grant primary user1 --role project:TeamA
ai-worklog service jenkins access-grant primary user1 --role project:TeamA --apply
ai-worklog service jenkins access-grant primary user1 --permission hudson.model.Item.Read --item Folder1 --apply
ai-worklog service jenkins access-revoke primary user1 --role project:TeamA --apply
```

`ldap-search` runs a built-in read-only Script Console query against the
controller's LDAP security realm, without requiring `run_scripts`, and
returns login, display name, mail, DN, and whether a Jenkins user record
exists. Terms are prefix matches against login, display name and mail; `|`
separates up to 10 terms, and `*` is allowed anywhere except at the start of a
term, because a leading wildcard is an unindexed directory search.

`access` is a built-in read-only Script Console query that does not require
`run_scripts`. It reports the authorization strategy (`role-based`,
`global-matrix`, `project-matrix` or `unsupported`) and the security realm.
On role-based controllers it lists roles with their pattern, permissions and
members; on matrix controllers it lists each user or group with its
permissions. `--user` checks the login in the security realm, reports its
group count, and keeps only entries that apply to it, each with `via` set to
`user`, `group:<name>` or `either`. `--role TYPE:NAME` shows one role, where
TYPE is `global`, `project` or `agent`. `--item` takes an exact,
case-sensitive job or folder full name: on role-based controllers it lists the
project roles whose pattern matches it, and on a project matrix it reads that
item's own matrix. An unknown item is reported with up to five names that
start with the same text ignoring case. `--role` and `--item` cannot be
combined.

`access-grant` and `access-revoke` run only where `<id>.admin_actions=true`.
Without `--apply` they read the controller and report the planned change.
`access-grant` adds a user entry to an existing role with `--role`, or adds
matrix permissions with repeated `--permission`, globally or with `--item` on
an item that already has a matrix. `access-revoke` removes a user entry from
an existing role and supports role-based controllers only. Both refuse an
unknown login, a missing role, permission or item, a grant that already
exists, a revoke the user holds only through a group, revoking the account the
tool authenticates as, and any role or permission listed in
`access.forbidden_permissions`. With `--apply` the controller re-checks,
changes, saves and re-reads the entry, and the report is an error unless the
change is verified. Undo a grant with `access-revoke` or a matrix change in
Jenkins.

Jenkins operations do not mutate the controller, except `run-script --apply`,
which runs Groovy with full controller privileges in the Script Console, and
`plugins install --apply` and `safe-restart --apply`, which change the
controller's plugins and lifecycle. `health` reports the Jenkins core version
from the `X-Jenkins` response header as `core_version` when the controller
sends it.
Credential output is limited
to identifiers and descriptive metadata, build parameters omit values, and
syntax validation delegates to the configured `ai-vault` validator. An artifact
build selector is `last-successful`, `last-completed`, or a positive build
number.

`artifacts` lists metadata. `download-artifact` selects one exact,
case-sensitive artifact relative path and plans a local download. Add `--apply`
to write it. Existing files are refused unless `--force` is also supplied.
Nested job and artifact paths are preserved under
`tmp/services/jenkins/<controller>/<job>/<resolved-build-number>/`. Downloads
stream through a temporary file, default to a five-minute timeout, and are
limited to 1 GiB. Run `ai-worklog service jenkins download-artifact --help` for complete
usage.

`job-export` checks that the job exists and plans an export of its `config.xml`.
Add `--apply` to write it to
`tmp/services/jenkins/<controller>/<job>/config.xml`, or add `--cwd` to write
`<folder>_<job>_config.xml` to the current directory instead. Existing files
are refused unless `--force` is also supplied. The export is raw and keeps
Jenkins-encrypted values, so do not commit it. Reading `config.xml` requires
the Job/ExtendedRead or Configure permission.

`run-script` takes its Groovy from exactly one source: a UTF-8 file path, `-`
for standard input, or `--script '<code>'`. Scripts run only on controllers
whose `jenkins.properties` entry includes `<id>.run_scripts=true`; add that key
when adding a controller that may run scripts. A missing key, or any other
value, means false, and `controllers` shows the effective `run_scripts` value.
Without `--apply` the command reports the source, size and SHA-256 of the
script without contacting Jenkins. With `--apply` it posts the script to
`/scriptText` and captures up to 1 MiB of output; longer output is truncated
and the report is degraded. Jenkins returns HTTP 200 even when the script
throws, so the operator wraps the script in a guard that prints a per-run
marker with the outcome. A thrown exception reports an error with exit code 2,
`script_status` `error`, the `exception_class`, and the stack trace in the
output. Output without the marker reports `script_status` `unknown` and a
degraded report. The guard evaluates the script with the Script Console's
default star imports from `script_console.default_star_imports`.

`plugins install` and `safe-restart` run only on controllers whose
`jenkins.properties` entry includes `<id>.admin_actions=true`. A missing key,
or any other value, means false, and `controllers` shows the effective
`admin_actions` value. Without `--apply` both commands only read the
controller. `plugins install` classifies each requested plugin as `install`,
`upgrade`, or `current`; with `--apply` it queues the changed plugins through
`/pluginManager/install` and returns without waiting for the downloads. New
plugin versions take effect after a restart, so run `safe-restart` next.

`plugins list --unused` reads `/pluginManager/api/json` with each plugin's
dependencies and lists plugins that no active plugin depends on; optional
dependencies count, and inactive or disabled plugins can be candidates.
`--deep` adds a read-only Script Console scan, which needs Overall/Administer
and, like `ldap-search`, is not gated by `run_scripts`. It drops candidates
whose name appears as `plugin="<name>@` in the top-level `JENKINS_HOME` XML
files, `nodes/*/config.xml`, or any job `config.xml`, scanning at most
`script_console.unused_scan_files_max` files (a truncated scan is degraded).
Pipeline steps used only in Jenkinsfiles from SCM leave no trace on the
controller, so candidates that provide Pipeline steps carry
`steps_unverifiable: true` and their `pipeline_steps`. `--unused` cannot be
combined with `--require`, and `--deep` requires `--unused`.

`safe-restart` counts running builds on every executor, including the one-off
executors that Pipeline jobs use. Without `--apply` it reports the running
builds and is degraded when any are running. With `--apply` it refuses with
exit code 3 while any build runs and sends nothing. When the controller is
idle, it posts `/quietDown`, checks again, and posts `/safeRestart` only if no
build has started. If a build started between the checks, the command refuses
and leaves the controller in quiet-down, so new builds stay queued; cancel it
with **Cancel Shutdown** in Jenkins or a POST to `/cancelQuietDown`.

The former `ai-worklog jenkins ...` path was removed in version 0.10.0.
Existing scripts must use `ai-worklog service jenkins ...`.
