package org.videolan.mobile.app.spike

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * EVLC: Python engine test (branch py-spike). The main-process side of the brokered network: the worker asks for a connection
 * to host:port, this side applies the policy, resolves the name itself (no DNS rebinding), connects, and hands the worker one
 * end of a socket pair. The worker never needs a network permission of its own.
 */
class SpikeBroker(private val allowedUid: Int = -1, val stats: BrokerStats = BrokerStats()) : Binder() {
    // EVLC: add-on engine (a second app): allowedUid is the one user id that may use this broker (-1: any caller, as in the same-app tests)
    companion object {
        const val DESCRIPTOR = "org.videolan.mobile.app.spike.SpikeBroker"
        const val TX_OPEN = IBinder.FIRST_CALL_TRANSACTION
        private const val MAX_BYTES = 20L * 1024 * 1024

        // EVLC: how long the worker may take to answer (a TLS alert, a last write) after the remote has said its last word
        private const val GRACE_MS = 2000L

        /**
         * EVLC: the web ports, and the high ports of public servers (a few APIs use 9001, 8080 and the like). Not the low ports of mail,
         * ssh and the rest: an add-on has no use for them. Addresses on this phone or in a private network stay blocked whatever the port.
         */
        fun portAllowed(port: Int): Boolean = port == 80 || port == 443 || port in 1024..65535
    }

    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "evlc-broker").apply { isDaemon = true } }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != TX_OPEN || reply == null) return super.onTransact(code, data, reply, flags)
        // EVLC: the broker is handed to the engine app only: a caller with another user id (a leaked binder) is refused
        if (allowedUid >= 0 && Binder.getCallingUid() != allowedUid) {
            reply.writeException(SecurityException("this caller may not use the broker"))
            return true
        }
        try {
            data.enforceInterface(DESCRIPTOR)
            val host = data.readString() ?: throw IllegalArgumentException("no host")
            val port = data.readInt()
            // EVLC: a Binder call carries the caller's StrictMode policy into this thread, and the Python worker's main thread
            // forbids network use: name lookups here failed with NetworkOnMainThreadException. The work runs on a pool thread instead.
            val job = pool.submit<ParcelFileDescriptor> { open(host, port) }
            val theirs = try {
                job.get(25, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                throw e.cause as? Exception ?: e
            } catch (e: TimeoutException) {
                job.cancel(true)
                throw IllegalStateException("the broker needed more than 25 s")
            }
            reply.writeNoException()
            theirs.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
        } catch (e: Exception) {
            reply.writeException(if (e is SecurityException || e is IllegalArgumentException) e else IllegalStateException(e.message ?: e.toString()))
        }
        return true
    }

    // EVLC: every request is counted by host and port, with what came of it (the test screens show the list)
    private fun open(host: String, port: Int): ParcelFileDescriptor {
        try {
            val theirs = openChecked(host, port)
            stats.record(host, port, BrokerStats.OK)
            return theirs
        } catch (e: SecurityException) {
            stats.record(host, port, BrokerStats.BLOCKED, e.message ?: "refused")
            throw e
        } catch (e: IllegalArgumentException) {
            stats.record(host, port, BrokerStats.BLOCKED, e.message ?: "bad request")
            throw e
        } catch (e: Exception) {
            stats.record(host, port, BrokerStats.FAILED, e.message ?: e.toString())
            throw e
        }
    }

    private fun openChecked(host: String, port: Int): ParcelFileDescriptor {
        if (!portAllowed(port)) throw SecurityException("port $port is not allowed (80, 443 and 1024 and above)")
        if (host.isEmpty() || host.length > 253 || host.any { it.code < 33 || it.code > 126 }) throw IllegalArgumentException("bad host name")
        val addresses = InetAddress.getAllByName(host)
        for (a in addresses) {
            val why = blocked(a)
            if (why != null) throw SecurityException("$host is ${a.hostAddress}: $why")
        }
        var socket: Socket? = null
        var last: IOException? = null
        for (a in addresses) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(a, port), 10_000)
                s.soTimeout = 30_000
                socket = s
                break
            } catch (e: IOException) {
                last = e
                try { s.close() } catch (_: IOException) {}
            }
        }
        if (socket == null) throw IllegalStateException("connect failed: ${last?.message}")
        val pair = ParcelFileDescriptor.createSocketPair()
        relay(socket, pair[0], host, port)
        return pair[1]
    }

    private fun blocked(a: InetAddress): String? {
        if (a.isAnyLocalAddress) return "unspecified address"
        if (a.isLoopbackAddress) return "loopback (this phone)"
        if (a.isLinkLocalAddress) return "link-local address"
        if (a.isSiteLocalAddress) return "private network address"
        if (a.isMulticastAddress) return "multicast address"
        val b = a.address
        if (b.size == 4) {
            val x = b[0].toInt() and 255
            val y = b[1].toInt() and 255
            if (x == 0) return "this-network address"
            if (x == 100 && y in 64..127) return "carrier-grade NAT address"
            if (x >= 224) return "reserved address"
        } else if (b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc) {
            return "unique local IPv6 address"
        }
        return null
    }

    private fun relay(socket: Socket, mine: ParcelFileDescriptor, host: String, port: Int) {
        val fromWorker = ParcelFileDescriptor.AutoCloseInputStream(mine)
        val toWorker = ParcelFileDescriptor.AutoCloseOutputStream(mine)
        val done = AtomicBoolean(false)
        val closed = CountDownLatch(1)
        val up = AtomicLong()
        val down = AtomicLong()
        fun closeAll() {
            if (!done.compareAndSet(false, true)) return
            stats.bytes(host, port, up.get(), down.get())
            try { socket.close() } catch (_: IOException) {}
            try { fromWorker.close() } catch (_: IOException) {}
            try { toWorker.close() } catch (_: IOException) {}
            closed.countDown()
        }
        thread(name = "evlc-broker-up", isDaemon = true) {
            try {
                val out = socket.getOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = fromWorker.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    out.flush()
                    if (up.addAndGet(n.toLong()) > MAX_BYTES) break
                }
            } catch (_: IOException) {
            } finally {
                closeAll()
            }
        }
        thread(name = "evlc-broker-down", isDaemon = true) {
            try {
                val input = socket.getInputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    toWorker.write(buf, 0, n)
                    toWorker.flush()
                    if (down.addAndGet(n.toLong()) > MAX_BYTES) break
                }
            } catch (_: IOException) {
            } finally {
                // EVLC: the remote has nothing more to say. The worker gets the end of the data (the write side is shut down) and a moment
                // to answer before everything is closed: closing at once made the next write of a TLS library fail with "broken pipe",
                // in place of the end of the data being read (seen with OpenSSL 3.5 on a socket pair).
                if (!done.get()) {
                    try { Os.shutdown(mine.fileDescriptor, OsConstants.SHUT_WR) } catch (_: Exception) {}
                    try { closed.await(GRACE_MS, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                }
                closeAll()
            }
        }
    }
}
