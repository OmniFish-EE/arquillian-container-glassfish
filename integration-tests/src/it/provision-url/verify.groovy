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

// What this build resolved, served the way a download site serves them, with an ETag, and a 304 for a request that
// has the current one.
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
        def etag = (file == null) ? null : "\"${file.length()}-${file.lastModified()}\"".toString()
        def ifNoneMatch = exchange.requestHeaders.getFirst('If-None-Match')
        requests << path + ((ifNoneMatch == null) ? '' : ' if ' + ((ifNoneMatch == etag) ? 'current' : ifNoneMatch))
        if (file == null) {
            exchange.sendResponseHeaders(404, -1)
        } else if (ifNoneMatch == etag) {
            exchange.sendResponseHeaders(304, -1)
        } else {
            exchange.responseHeaders.set('ETag', etag)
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
def cacheOf = { String url ->
    def sha256 = MessageDigest.getInstance('SHA-256').digest(url.getBytes('UTF-8')).encodeHex().toString()
    new File(repository, ".cache/glassfish-maven-plugin/${sha256}")
}
try {
    // 1. The Web ZIP from a URL, which wins over the version: downloaded, and staged afresh from it.
    def first = maven(basedir, 'url', ["-Dprovision.url=${zipUrl}".toString(), 'glassfish:provision'])
    assert first.contains("Downloading ${zipUrl}")
    assert first.contains("Unpacking ${zipUrl} to ")
    assert properties(marker).getProperty('distribution') == zipUrl
    def staged = marker.text

    // 2. Again: the server answers the ETag with a 304, and the install isn't staged again.
    def second = maven(basedir, 'url-again', ["-Dprovision.url=${zipUrl}".toString(), 'glassfish:provision'])
    assert second.contains("${zipUrl} is unchanged, using the cached copy")
    assert !second.contains('Unpacking')
    assert marker.text == staged

    // 3. The pool, from GlassFish Embedded's JAR at a URL, by -Dgf.pool.distribution: staged under the URL's file
    // name, which the pool's description of what its slots run names.
    def pool = maven(basedir, 'pool-url', ["-Dgf.pool.distribution=${jarUrl}".toString(), 'glassfish-pool:provision'])
    assert pool.contains("Downloading ${jarUrl}")
    def embedded = properties(new File(basedir, 'target/pool/embedded.properties'))
    def jar = new File(basedir, "target/pool-dist/glassfish-embedded-all-${glassfishVersion}.jar")
    assert new File(embedded.getProperty('jar')).canonicalFile == jar.canonicalFile
    assert jar.size() == files[jarPath].size()

    // 4. Without a pom, by the text form of <distribution>, through the plugin's full name, which, unlike its
    // prefix, needs no <pluginGroups>. Both come from the cache the runs above filled. The JAR needs no edition:
    // only GlassFish Embedded runs it.
    def goal = "ee.omnifish.glassfish:glassfish-maven-plugin:${pluginVersion}:provision".toString()
    def zipDir = new File(basedir, 'no-pom-zip')
    zipDir.mkdirs()
    def noPomZip = maven(zipDir, 'no-pom-zip', ["-Dglassfish.distribution=${zipUrl}".toString(), goal])
    assert noPomZip.contains("${zipUrl} is unchanged, using the cached copy")
    def install = new File(zipDir, 'target/dist').listFiles().find { it.directory && it.name.startsWith('glassfish') }
    assert install && new File(install, 'glassfish/modules/web-core.jar').file

    def jarDir = new File(basedir, 'no-pom-jar')
    jarDir.mkdirs()
    def noPomJar = maven(jarDir, 'no-pom-jar',
            ["-Dglassfish.distribution=${jarUrl}".toString(), goal])
    assert noPomJar.contains("${jarUrl} is unchanged, using the cached copy")
    assert new File(jarDir, "target/dist/glassfish-embedded-all-${glassfishVersion}.jar").file

    // Each build asked once per URL: the first in full, the others whether it changed.
    assert requests == [zipPath, "${zipPath} if current", jarPath, "${zipPath} if current", "${jarPath} if current"]
            .collect { it.toString() }

    // Each build leased the version it used, and removed the leases of the builds that ended, whose locks it could
    // take: only the last build's is left.
    [zipUrl, jarUrl].each { url ->
        def dir = cacheOf(url)
        def version = new File(dir, properties(new File(dir, 'download.properties')).getProperty('sha256'))
        def leases = version.listFiles().findAll { it.name.startsWith('.lease-') }
        assert leases.size() == 1 : "${url}: ${leases}"
    }
} finally {
    server.stop(0)
    // The port, and so the URLs, differ on every run.
    [zipUrl, jarUrl].each { cacheOf(it).deleteDir() }
}

true
