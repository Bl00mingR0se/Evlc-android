import org.videolan.mobile.app.spike.BrokerStats

// EVLC: the checks of the connection list of the broker (run by check-installer.sh on the build machine, no Android needed).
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
    val s = BrokerStats()
    check("nothing asked: nothing to show", s.summary().isEmpty() && s.connections() == 0)

    s.record("api.example.org", 443, BrokerStats.OK)
    s.record("api.example.org", 443, BrokerStats.OK)
    s.bytes("api.example.org", 443, 1500, 3_000_000)
    s.record("localhost", 8191, BrokerStats.BLOCKED, "loopback (this phone)")
    s.record("down.example.org", 80, BrokerStats.FAILED, "connect failed:\nrefused")
    check("connections are counted", s.connections() == 4)
    val lines = s.summary().lines()
    check("header", lines[0] == "network: 3 places, 4 connections (2 ok, 1 refused, 1 failed)")
    check("refused first", lines[1].startsWith("REFUSED localhost:8191") && lines[1].contains("[loopback (this phone)]"))
    check("failed second, one line", lines[2].startsWith("FAILED  down.example.org:80") && lines[2].contains("connect failed:refused"))
    check("ok last, with the sizes", lines[3] == "ok      api.example.org:443  2 ok, sent 1 kB, got 2 MB")
    check("four lines in all", lines.size == 4)

    // what an add-on sends is cleaned: no spaces or control characters, not longer than 100 characters
    val t = BrokerStats()
    t.record("a b\u0001c" + "x".repeat(300), 80, BrokerStats.OK)
    val line = t.summary().lines()[1]
    check("host is cleaned and cut", line.startsWith("ok      abc" + "x") && line.indexOf(':') in 7..120 && line.none { it.code < 32 })

    // an unknown outcome counts as a failure
    val u = BrokerStats()
    u.record("h.example.org", 80, "strange")
    check("unknown outcome is a failure", u.summary().lines()[0].contains("1 failed"))

    // the list has a limit
    val v = BrokerStats()
    for (i in 0 until 400) v.record("host$i.example.org", 443, BrokerStats.OK)
    check("at most 300 places", v.summary().lines()[0].startsWith("network: 300 places"))
    check("at most 100 lines and a note", v.summary().lines().size <= 100 + 2 && v.summary().contains("... and 200 more"))

    v.reset()
    check("reset", v.summary().isEmpty() && v.connections() == 0)

    check("size of bytes", BrokerStats.size(1023) == "1023 B" && BrokerStats.size(1024) == "1 kB" && BrokerStats.size(1_048_576) == "1 MB")

    println("$checks checks, $failures failures")
    if (failures > 0) System.exit(1)
}
