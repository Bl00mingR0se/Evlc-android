package org.videolan.mobile.app.spike

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor

/** EVLC: Python engine test (branch py-spike). The worker side of the broker: Python calls these static methods. */
object WorkerBridge {
    @Volatile
    @JvmField
    var broker: IBinder? = null

    /** A connected socket to host:port, made by the main process under its policy. Returns the file descriptor number. */
    @JvmStatic
    fun openConnection(host: String, port: Int): Int {
        val b = broker ?: throw IllegalStateException("no broker")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SpikeBroker.DESCRIPTOR)
            data.writeString(host)
            data.writeInt(port)
            b.transact(SpikeBroker.TX_OPEN, data, reply, 0)
            reply.readException()
            return ParcelFileDescriptor.CREATOR.createFromParcel(reply).detachFd()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
