import io.github.bl00mingr0se.evlc.engine.EngineBudget

// EVLC: the checks of the time budget of an engine call (run by check-installer.sh on the build machine, no Android needed).
private var failures = 0
private var checks = 0

private fun check(name: String, ok: Boolean) {
    checks++
    if (!ok) {
        failures++
        println("FAILED: $name")
    }
}

fun main() {
    // a call with one limit, like the tests B to F: it ends when the time is over, whatever it does
    val legacy = EngineBudget(0, 5_000, 5_000)
    check("legacy: inside the limit", legacy.verdict(4_999) == null)
    check("legacy: over the limit", legacy.verdict(5_001) == "the call took longer than 5000 ms")
    legacy.touch(4_900)
    check("legacy: a sign of life does not give more time than the total", legacy.verdict(5_001) == "the call took longer than 5000 ms")

    // a call that works: signs of life keep it going until the total
    val busy = EngineBudget(0, 1_000, 60_000)
    check("idle: quiet for less than the idle limit", busy.verdict(999) == null)
    check("idle: quiet for longer", busy.verdict(1_001) == "the add-on showed no sign of life for more than 1000 ms")
    var now = 0L
    var broke: String? = null
    while (now <= 60_000L && broke == null) {
        now += 500
        busy.touch(now)
        broke = busy.verdict(now)
    }
    check("total: ends at the total limit", broke == "the call took longer than 60000 ms in all" && now == 60_500L)

    // waiting for a person stands still
    val asked = EngineBudget(0, 1_000, 10_000)
    asked.pause(100)
    check("pause: nothing ends a call that waits for a person", asked.verdict(1_000_000) == null)
    asked.resume(5_000)
    check("pause: after the answer the idle clock starts again", asked.verdict(5_999) == null)
    check("pause: and runs out", asked.verdict(6_001) == "the add-on showed no sign of life for more than 1000 ms")
    asked.touch(6_001)
    // the wait of 4900 ms does not count against the total: at 14_900 the call has run 10_000 ms of its own
    var t = 6_001L
    var verdict: String? = null
    while (verdict == null && t < 30_000L) {
        t += 500
        asked.touch(t)
        verdict = asked.verdict(t)
    }
    check("pause: the wait is not counted against the total", verdict != null && t in 14_900L..15_500L)

    // two threads wait at the same time: the clock stands still until both have their answer
    val two = EngineBudget(0, 1_000, 10_000)
    two.pause(100)
    two.pause(200)
    two.resume(300)
    check("two waiting: one answer is not enough", two.verdict(500_000) == null)
    two.resume(400)
    check("two waiting: both answered", two.verdict(1_000) == null && two.verdict(1_401) != null)

    // a sign of life while waiting does not matter, a resume without a pause does nothing
    val odd = EngineBudget(0, 1_000, 10_000)
    odd.resume(10)
    odd.touch(900)
    check("resume without pause is nothing", odd.verdict(1_899) == null && odd.verdict(1_901) != null)

    println("$checks checks, $failures failures")
    if (failures > 0) System.exit(1)
}
