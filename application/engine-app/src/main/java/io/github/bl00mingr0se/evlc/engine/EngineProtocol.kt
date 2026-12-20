package io.github.bl00mingr0se.evlc.engine

/**
 * EVLC: add-on engine (branch py-spike). The numbers of the messages between EVLC (the main app) and the engine. The main app keeps a
 * copy of them (EngineClient in application/app). A request carries its number in arg1 and the time limit of the call in ms in arg2.
 */
object EngineProtocol {
    const val WHAT_HELLO = 1
    const val WHAT_BROKER = 2
    const val WHAT_SELFTEST = 3
    const val WHAT_NET = 4
    const val WHAT_HANG = 5
    const val WHAT_MEMORY = 6

    const val REPLY = 100

    const val KEY_TEXT = "text"
    const val KEY_KILLED = "killed"
    const val KEY_BROKER = "broker"
    const val KEY_MAIN_PACKAGES = "mainPackages"
}
