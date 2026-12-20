package io.github.bl00mingr0se.evlc.engine

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor

/**
 * EVLC: add-on engine (branch py-spike). The engine has no network permission. When Python needs a connection it asks EVLC (the main
 * app) over the broker that EVLC handed over: EVLC applies its policy (ports 80 and 443 only, no private or local address, it
 * resolves the name itself) and gives back one end of a socket pair. Python calls openConnection (see evlc_engine_spike.net_test).
 */
object EngineBridge {
    // the same text as SpikeBroker.DESCRIPTOR in the main app
    private const val DESCRIPTOR = "org.videolan.mobile.app.spike.SpikeBroker"
    private const val TX_OPEN = IBinder.FIRST_CALL_TRANSACTION

    @Volatile
    @JvmField
    var broker: IBinder? = null

    /** A question or a request of the add-on to EVLC (Python: JavaHost.call). Blocks until EVLC has answered; the answer is JSON text, "null" when nobody answers. */
    @JvmStatic
    fun hostCall(op: String, argsJson: String): String = EngineHostCalls.call(op, argsJson)

    /** A connected socket to host:port, made by EVLC under its policy. Returns the file descriptor number. */
    @JvmStatic
    fun openConnection(host: String, port: Int): Int {
        val b = broker ?: throw IllegalStateException("no broker: EVLC has not handed one over")
        // EVLC: opening a connection is a sign of life of the add-on (a search that asks many sites is not a call that hangs)
        EngineWatchdog.touch()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(host)
            data.writeInt(port)
            b.transact(TX_OPEN, data, reply, 0)
            reply.readException()
            return ParcelFileDescriptor.CREATOR.createFromParcel(reply).detachFd()
        } finally {
            data.recycle()
            reply.recycle()
            EngineWatchdog.touch()
        }
    }
}
