package com.onelo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * #1901 — [errorOrigin] recognises the SDK by its class names, so an app's R8 must
 * not rename them (or inline SDK methods into app classes). The rules that say so
 * travel to the app inside the AAR, as `proguard.txt`.
 *
 * Both halves are checked on the real thing: the release AAR Gradle just built, and
 * the R8 of the AGP version in use. R8 minifies the SDK together with a small app
 * (`src/test/r8`), writes JVM class files, and the result is run.
 */
class ConsumerRulesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `the release AAR carries keep rules for the SDK's classes`() {
        assertTrue(
            "proguard.txt in the release AAR has no keep rule for com.onelo.android — is " +
                "consumerProguardFiles still in library/build.gradle.kts? Content: <${aarRules()}>",
            aarRules().lines().any { it.startsWith("-keep") && it.contains("com.onelo.android.**") },
        )
    }

    @Test
    fun `after R8 with the AAR's rules an SDK error is the SDK's and an app error the app's`() {
        val origins = originsAfterR8(aarRules())
        assertEquals("onelo_sdk java.lang.IllegalArgumentException", origins["sdk"])
        assertEquals("app java.lang.IllegalStateException", origins["app"])
        assertEquals("app java.lang.IllegalStateException", origins["callback"])
    }

    /** The bug itself. If R8 left the names alone here, the test above would prove nothing. */
    @Test
    fun `after R8 without the rules an SDK error looks like the app's`() {
        assertEquals("app java.lang.IllegalArgumentException", originsAfterR8("")["sdk"])
    }

    /** The AAR's `proguard.txt`; empty when the AAR has none. */
    private fun aarRules(): String = ZipFile(property("onelo.releaseAar")).use { aar ->
        aar.getEntry("proguard.txt")?.let { aar.getInputStream(it).reader().readText() }.orEmpty()
    }

    /** Minifies SDK + app with [consumerRules], runs it, and returns case → `<origin> <exception>`. */
    private fun originsAfterR8(consumerRules: String): Map<String, String> {
        val rules = tmp.newFile().apply {
            writeText(
                "-keep class com.example.minifiedapp.MainKt { public static void main(java.lang.String[]); }\n" +
                    "-dontwarn **\n" + consumerRules,
            )
        }
        val classpath = property("java.class.path").split(File.pathSeparator).map(::File).filter { it.exists() }
        // On a device these two are the platform: R8 reads them but never rewrites them.
        val platform = listOf(location("org.json.JSONObject"), location("android.content.Context"))
        val testClasses = location(javaClass.name)
        val program = programJar(classpath - platform.toSet() - testClasses, testClasses)
        val minified = File(tmp.root, "minified.jar")
        runJava(
            listOf(File(property("onelo.r8Jar"))),
            "com.android.tools.r8.R8",
            listOf("--release", "--classfile", "--output", minified.path, "--pg-conf", rules.path) +
                listOf("--lib", property("java.home")) +
                platform.flatMap { listOf("--lib", it.path) } +
                program.path,
        )
        val output = runJava(listOf(minified) + platform, "com.example.minifiedapp.MainKt", emptyList())
        println(output) // into the test report
        return output.lines().filter { '=' in it && !it.startsWith(" ") }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    private fun runJava(classpath: List<File>, mainClass: String, args: List<String>): String {
        val log = tmp.newFile()
        val command = listOf(
            File(property("java.home"), "bin/java").path,
            "-cp",
            classpath.joinToString(File.pathSeparator),
            mainClass,
        ) + args
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        val finished = process.waitFor(3, TimeUnit.MINUTES)
        if (!finished) process.destroyForcibly()
        assertTrue("$mainClass failed:\n${log.readText()}", finished && process.exitValue() == 0)
        return log.readText()
    }

    /**
     * Everything R8 minifies, as one archive: the SDK, its dependencies and the app from
     * `src/test/r8`. The first copy of a class wins, as on a classpath — Gradle's test
     * classpath lists some androidx classes twice, which R8 refuses.
     */
    private fun programJar(classpath: List<File>, testClasses: File): File {
        val jar = File(tmp.root, "program.jar")
        val seen = mutableSetOf<String>()
        ZipOutputStream(jar.outputStream()).use { zip ->
            fun add(name: String, content: InputStream) = content.use {
                if (name.endsWith(".class") && !name.startsWith("META-INF/") && seen.add(name)) {
                    zip.putNextEntry(ZipEntry(name))
                    it.copyTo(zip)
                }
            }
            fun addDirectory(root: File, from: File = root) = from.walk().filter { it.isFile }
                .forEach { add(it.relativeTo(root).invariantSeparatorsPath, it.inputStream()) }

            addDirectory(testClasses, from = File(testClasses, "com/example/minifiedapp"))
            for (entry in classpath) {
                when {
                    entry.isDirectory -> addDirectory(entry)
                    entry.extension == "jar" -> ZipFile(entry).use { source ->
                        source.entries().asSequence().forEach { add(it.name, source.getInputStream(it)) }
                    }
                }
            }
        }
        return jar
    }

    /** The jar or directory a class is loaded from. */
    private fun location(className: String): File =
        File(Class.forName(className, false, javaClass.classLoader).protectionDomain!!.codeSource.location.toURI())

    private fun property(name: String): String =
        requireNotNull(System.getProperty(name)) { "$name is not set — run this test through Gradle" }
}
