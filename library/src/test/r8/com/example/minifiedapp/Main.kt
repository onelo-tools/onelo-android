package com.example.minifiedapp

import com.onelo.android.OneloAuth
import com.onelo.android.OneloConfig
import com.onelo.android.OneloMonitor
import com.onelo.android.errorOrigin
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

/**
 * A stand-in for a customer's app: its own package, minified by R8 in one build
 * with the SDK. ConsumerRulesTest runs the result in a separate JVM and reads one
 * `<case>=<origin> <exception>` line per case, followed by the stack it came from.
 */
fun main() {
    report("sdk") { OneloAuth.requireSecureApiUrl("http://api.example.com") }
    report("app") { failInApp("app") }
    val monitor = OneloMonitor(
        OneloConfig(publishableKey = "onelo_pk_test_x", apiUrl = "https://api.example.com"),
        null,
        { emptyMap() },
        { OneloMonitor.RawResponse(204) },
    )
    report("callback") { runBlocking { monitor.track("checkout") { failInApp("callback") } } }
    exitProcess(0) // the monitor's flush timer would otherwise keep the process busy
}

private fun failInApp(where: String): Unit = throw IllegalStateException("app error: $where")

private inline fun report(case: String, block: () -> Unit) {
    try {
        block()
        println("$case=nothing-thrown")
    } catch (t: Throwable) {
        println("$case=${errorOrigin(t)} ${t.javaClass.name}")
        t.stackTrace.take(6).forEach { println("    at $it") }
    }
}
