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

    /** EVLC asks the engine to run one call of a plugin add-on: KEY_REQUEST is the request (JSON), the answer is {"ir": ..., "log": [...]}. */
    const val WHAT_RUN = 7

    /** EVLC answers a question of the add-on (see WHAT_HOST_CALL): arg1 = the request number, arg2 = the number of the question, KEY_TEXT = the answer (JSON). */
    const val WHAT_HOST_ANSWER = 8

    const val REPLY = 100

    /** The engine asks EVLC for something while an add-on runs (a dialog, a progress bar...): arg1 = the request number, arg2 = the number of the question, KEY_OP and KEY_ARGS (JSON). */
    const val WHAT_HOST_CALL = 101

    const val KEY_TEXT = "text"
    const val KEY_KILLED = "killed"
    const val KEY_BROKER = "broker"
    const val KEY_MAIN_PACKAGES = "mainPackages"
    const val KEY_REQUEST = "request"
    const val KEY_OP = "op"
    const val KEY_ARGS = "args"
}
