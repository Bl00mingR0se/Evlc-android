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

    /** EVLC asks which add-ons the engine holds: the answer is JSON, {"<id>": "<stamp>", ...} (the stamp came with the files). */
    const val WHAT_LIST = 9

    /**
     * EVLC hands the engine the files of one add-on as a zip archive: KEY_ID, KEY_STAMP and KEY_ZIP (the reading end of a pipe, a
     * ParcelFileDescriptor; EVLC writes into the other end). The answer is "OK" or "FAILED: why".
     */
    const val WHAT_INSTALL = 10

    /** EVLC asks the engine to forget the files of an add-on (its data stays): KEY_ID. The answer is "OK" or "FAILED: why". */
    const val WHAT_REMOVE = 11

    /** EVLC hands over (or clears) a sandboxed Surface for the active add-on window (API 24+): KEY_SURFACE, KEY_SURFACE_W, KEY_SURFACE_H. */
    const val WHAT_SURFACE = 12

    /** EVLC forwards a touch event inside the add-on's window box: KEY_TOUCH_ACTION, KEY_TOUCH_X, KEY_TOUCH_Y. */
    const val WHAT_TOUCH = 13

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
    const val KEY_ID = "id"
    const val KEY_STAMP = "stamp"
    const val KEY_ZIP = "zip"

    /** WHAT_RUN: the longest the whole call may take in ms (arg2 is the longest it may go without a sign of life, see EngineBudget); default: arg2 */
    const val KEY_TOTAL_MS = "totalMs"
    const val KEY_SURFACE = "surface"
    const val KEY_SURFACE_W = "surfaceW"
    const val KEY_SURFACE_H = "surfaceH"
    const val KEY_TOUCH_ACTION = "touchAction"
    const val KEY_TOUCH_X = "touchX"
    const val KEY_TOUCH_Y = "touchY"
}
