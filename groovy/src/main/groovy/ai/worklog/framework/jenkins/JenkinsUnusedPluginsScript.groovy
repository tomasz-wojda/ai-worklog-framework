package ai.worklog.framework.jenkins

class JenkinsUnusedPluginsScript {
    private static final String TEMPLATE = '''
import groovy.json.JsonOutput
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

int filesMax = __FILES_MAX__

try {
    def instance = jenkins.model.Jenkins.get()
    def manager = instance.pluginManager
    Path home = instance.rootDir.toPath()
    def pattern = ~/plugin="([A-Za-z0-9._-]+)@/
    Map<String, Integer> references = [:].withDefault { 0 }
    int scanned = 0
    boolean truncated = false

    def scanFile = { Path file ->
        if (scanned >= filesMax) {
            truncated = true
            return false
        }
        scanned++
        def matcher = pattern.matcher(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))
        while (matcher.find()) {
            references[matcher.group(1)] = references[matcher.group(1)] + 1
        }
        true
    }

    def listed = { Path directory, Closure<Boolean> accept ->
        if (!Files.isDirectory(directory)) {
            return []
        }
        def stream = Files.list(directory)
        try {
            stream.iterator().findAll { Files.isRegularFile(it) && accept(it) }.sort()
        } finally {
            stream.close()
        }
    }

    List<Path> files = listed(home) { it.fileName.toString().endsWith('.xml') }
    Path nodes = home.resolve('nodes')
    if (Files.isDirectory(nodes)) {
        def stream = Files.list(nodes)
        try {
            stream.iterator().findAll { Files.isDirectory(it) }.sort().each { Path node ->
                Path config = node.resolve('config.xml')
                if (Files.isRegularFile(config)) {
                    files << config
                }
            }
        } finally {
            stream.close()
        }
    }
    for (Path file : files) {
        if (!scanFile(file)) {
            break
        }
    }
    Path jobs = home.resolve('jobs')
    if (!truncated && Files.isDirectory(jobs)) {
        Set<String> skipped = ['builds', 'workspace', 'workspace@tmp', 'lastStable', 'lastSuccessful', 'modules'] as Set
        Files.walkFileTree(jobs, new SimpleFileVisitor<Path>() {
            FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                directory != jobs && skipped.contains(directory.fileName.toString()) ?
                    FileVisitResult.SKIP_SUBTREE :
                    FileVisitResult.CONTINUE
            }

            FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && file.fileName.toString() == 'config.xml' && !scanFile(file)) {
                    return FileVisitResult.TERMINATE
                }
                FileVisitResult.CONTINUE
            }

            FileVisitResult visitFileFailed(Path file, IOException exception) {
                FileVisitResult.CONTINUE
            }
        })
    }

    Map<String, List<String>> steps = [:].withDefault { [] }
    try {
        Class descriptorClass = manager.uberClassLoader.loadClass('org.jenkinsci.plugins.workflow.steps.StepDescriptor')
        instance.getExtensionList(descriptorClass).each { descriptor ->
            def owner = manager.whichPlugin(descriptor.getClass())
            if (owner) {
                steps[owner.shortName] << descriptor.functionName.toString()
            }
        }
    } catch (ClassNotFoundException ignored) {
    }

    def plugins = manager.plugins.collect { plugin ->
        String name = plugin.shortName
        [
            short_name: name,
            version: plugin.version,
            active: plugin.isActive(),
            enabled: plugin.isEnabled(),
            dependents: manager.plugins.findAll { other ->
                other.isActive() && other.dependencies.any { it.shortName == name }
            }.collect { it.shortName }.sort(),
            config_references: references[name],
            pipeline_steps: steps[name].unique().sort()
        ]
    }.sort { it.short_name }
    print JsonOutput.toJson([status: 'ok', plugins: plugins, files_scanned: scanned, truncated: truncated])
} catch (Exception exception) {
    print JsonOutput.toJson([status: 'error', code: 'scan_failed', exception_class: exception.class.name])
}
'''

    static String render(int filesMax) {
        TEMPLATE.replace('__FILES_MAX__', filesMax.toString())
    }
}
