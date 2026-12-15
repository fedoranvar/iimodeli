package org.dom.iimodeli.sdk

import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException

/** Wire ABI: one synchronous Binder transaction, bounded Bundle of platform primitives only. */
object Protocol {
    const val VERSION = 1
    const val DESCRIPTOR = "org.dom.iimodeli.control.v1"
    const val TRANSACTION = IBinder.FIRST_CALL_TRANSACTION
    const val HOST = "org.dom.iimodeli"
    const val SERVICE = "org.dom.iimodeli.provider.ControlService"
    const val AUTHORITY = "org.dom.iimodeli.models"
    const val MAX_WIRE_BYTES = 64 * 1024

    fun request(op: String): Bundle =
        Bundle().apply {
            putInt("version", VERSION)
            putString("op", op)
        }

    fun call(
        binder: IBinder,
        request: Bundle,
    ): Bundle {
        val input = Parcel.obtain()
        val output = Parcel.obtain()
        try {
            input.writeInterfaceToken(DESCRIPTOR)
            input.writeBundle(request)
            if (input.dataSize() > MAX_WIRE_BYTES) throw SdkException("LIMIT_EXCEEDED")
            if (!binder.transact(TRANSACTION, input, output, 0)) throw SdkException("PROTOCOL_UNSUPPORTED")
            output.readException()
            val reply = output.readBundle(Protocol::class.java.classLoader) ?: throw SdkException("PROTOCOL_UNSUPPORTED")
            reply.getString("error")?.let { throw SdkException(it) }
            return reply
        } catch (e: RemoteException) {
            throw SdkException("HOST_UNAVAILABLE", e)
        } finally {
            input.recycle()
            output.recycle()
        }
    }
}

class SdkException(
    val code: String,
    cause: Throwable? = null,
) : RuntimeException(code, cause)
