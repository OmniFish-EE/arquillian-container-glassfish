/*
 * Copyright (c) 2026 OmniFish and/or its affiliates. All rights reserved.
 */

import com.sun.net.httpserver.HttpServer

import java.security.MessageDigest
import java.util.concurrent.TimeUnit

// This build left the URLs undefined, so the versions applied.
def build = new File(basedir, 'build.log').text
assert build =~ /Unpacking org\.glassfish\.main\.distributions:web:\S+:zip/
assert build =~ /Copying org\.glassfish\.main\.extras:glassfish-embedded-all:\S+ to /

// The plugin and GlassFish versions, from this IT's filtered pom.
def pom = new File(basedir, 'pom.xml').text
def pluginVersion = (pom =~ /<artifactId>glassfish-maven-plugin<\/artifactId>\s*<version>([^<]+)</)[0][1]
def glassfishVersion = (pom =~ /<edition>web<\/edition>\s*<version>([^<]+)</)[0][1]

// What this build resolved, served the way a download site serves them. A request that asks whether the file changed
// is recorded as such.
def repository = new File(localRepositoryPath.toString())
def zipPath = "/nightly/web-${glassfishVersion}.zip".toString()
def jarPath = "/maven2/glassfish-embedded-all-${glassfishVersion}.jar".toString()
def files = [
        (zipPath): new File(repository,
                "org/glassfish/main/distributions/web/${glassfishVersion}/web-${glassfishVersion}.zip"),
        (jarPath): new File(repository,
                "org/glassfish/main/extras/glassfish-embedded-all/${glassfishVersion}/glassfish-embedded-all-${glassfishVersion}.jar")]
files.each { path, file -> assert file.file : "No ${file}" }
def requests = Collections.synchronizedList([])
def server = HttpServer.create(new InetSocketAddress(InetAddress.loopbackAddress, 0), 0)
server.createContext('/') { exchange ->
    try {
        def path = exchange.requestURI.path
        def file = files[path]
        def headers = exchange.requestHeaders
        def conditional = headers.containsKey('If-None-Match') || headers.containsKey('If-Modified-Since')
        requests << path + (conditional ? ' if changed' : '')
        if (file == null) {
            exchange.sendResponseHeaders(404, -1)
        } else {
            exchange.responseHeaders.set('ETag', "\"${file.length()}-${file.lastModified()}\"".toString())
            exchange.sendResponseHeaders(200, file.length())
            exchange.responseBody.withStream { out -> file.withInputStream { out << it } }
        }
    } finally {
        exchange.close()
    }
}
server.start()

def base = "http://${server.address.hostString}:${server.address.port}"
def zipUrl = base + zipPath
def jarUrl = base + jarPath

def windows = System.getProperty('os.name').startsWith('Windows')
def mvn = new File(System.getProperty('maven.home'), windows ? 'bin/mvn.cmd' : 'bin/mvn').path
def maven = { File dir, String name, List<String> args ->
    def log = new File(basedir, "${name}.log")
    def process = new ProcessBuilder([mvn, '-B', "-Dmaven.repo.local=${localRepositoryPath}".toString()] + args)
            .directory(dir)
            .redirectErrorStream(true)
            .redirectOutput(log)
            .start()
    assert process.waitFor(5, TimeUnit.MINUTES) : "${name} didn't end"
    assert process.exitValue() == 0 : log.text
    log.text
}

def properties = { File file ->
    def properties = new Properties()
    file.withInputStream { properties.load(it) }
    properties
}
def marker = new File(basedir, 'target/dist/.staging-glassfish.properties')
// Where a build that runs in root downloads url to.
def downloadOf = { File root, String url ->
    def sha256 = MessageDigest.getInstance('SHA-256').digest(url.getBytes('UTF-8')).encodeHex().toString()
    new File(root, "target/glassfish-downloads/${sha256}/${url.substring(url.lastIndexOf('/') + 1)}")
}
try {
    // 1. The Web ZIP from a URL, which wins over the version: downloaded into the target of the directory Maven runs
    // in, and staged afresh from it.
    def first = maven(basedir, 'url', ["-Dprovision.url=${zipUrl}".toString(), 'glassfish:provision'])
    assert first.contains("Downloading ${zipUrl}")
    assert first.contains("Unpacking ${zipUrl} to ")
    assert properties(marker).getProperty('distribution') == zipUrl
    assert downloadOf(basedir, zipUrl).size() == files[zipPath].size()
    // Its SHA-256, next to it as sha256sum writes it, and in the log, for a CI script to say what it tested.
    def zipSha256 = MessageDigest.getInstance('SHA-256').digest(files[zipPath].bytes).encodeHex().toString()
    assert first.contains("SHA-256 ${zipSha256}")
    def download = downloadOf(basedir, zipUrl)
    assert new File(download.path + '.sha256').text == "${zipSha256}  ${download.name}\n".toString()
    def staged = marker.text

    // 2. Again: downloaded again, and with the same bytes, the install isn't staged again.
    def second = maven(basedir, 'url-again', ["-Dprovision.url=${zipUrl}".toString(), 'glassfish:provision'])
    assert second.contains("Downloading ${zipUrl}")
    assert !second.contains('Unpacking')
    assert marker.text == staged

    // 3. From another directory, as a sibling module that shares the stage directory: a download of its own, with the
    // same bytes and a newer modification time, leaves the install alone. Without a pom, through the plugin's full
    // name, which, unlike its prefix, needs no <pluginGroups>.
    def goal = "ee.omnifish.glassfish:glassfish-maven-plugin:${pluginVersion}:provision".toString()
    def sibling = new File(basedir, 'sibling')
    sibling.mkdirs()
    def fromSibling = maven(sibling, 'sibling', ["-Dglassfish.distribution=${zipUrl}".toString(),
            "-Dglassfish.stageDir=${new File(basedir, 'target/dist')}".toString(), goal])
    assert fromSibling.contains("Downloading ${zipUrl}")
    assert downloadOf(sibling, zipUrl).lastModified() >= downloadOf(basedir, zipUrl).lastModified()
    assert !fromSibling.contains('Unpacking')
    assert marker.text == staged

    // 4. The pool, from GlassFish Embedded's JAR at a URL, by -Dgf.pool.distribution: staged under the URL's file
    // name, which the pool's description of what its slots run names.
    def pool = maven(basedir, 'pool-url', ["-Dgf.pool.distribution=${jarUrl}".toString(), 'glassfish-pool:provision'])
    assert pool.contains("Downloading ${jarUrl}")
    assert downloadOf(basedir, jarUrl).file
    def embedded = properties(new File(basedir, 'target/pool/embedded.properties'))
    def jar = new File(basedir, "target/pool-dist/glassfish-embedded-all-${glassfishVersion}.jar")
    assert new File(embedded.getProperty('jar')).canonicalFile == jar.canonicalFile
    assert jar.size() == files[jarPath].size()

    // 5. Without a pom, by the text form of <distribution>, each into its own directory's target and stage
    // directory. The JAR needs no edition: only GlassFish Embedded runs it.
    def zipDir = new File(basedir, 'no-pom-zip')
    zipDir.mkdirs()
    def noPomZip = maven(zipDir, 'no-pom-zip', ["-Dglassfish.distribution=${zipUrl}".toString(), goal])
    assert noPomZip.contains("Downloading ${zipUrl}")
    assert downloadOf(zipDir, zipUrl).file
    def install = new File(zipDir, 'target/dist').listFiles().find { it.directory && it.name.startsWith('glassfish') }
    assert install && new File(install, 'glassfish/modules/web-core.jar').file

    def jarDir = new File(basedir, 'no-pom-jar')
    jarDir.mkdirs()
    def noPomJar = maven(jarDir, 'no-pom-jar',
            ["-Dglassfish.distribution=${jarUrl}".toString(), goal])
    assert noPomJar.contains("Downloading ${jarUrl}")
    assert downloadOf(jarDir, jarUrl).file
    assert new File(jarDir, "target/dist/glassfish-embedded-all-${glassfishVersion}.jar").file

    // Each build downloaded each URL it used once, in full: nothing is kept for later builds to ask about.
    assert requests == [zipPath, zipPath, zipPath, jarPath, zipPath, jarPath]
} finally {
    server.stop(0)
}

true
