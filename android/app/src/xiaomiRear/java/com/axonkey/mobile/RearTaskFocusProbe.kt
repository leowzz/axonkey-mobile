package com.axonkey.mobile

import android.annotation.SuppressLint

/**
 * Invoked once per ROM build via `su -c "CLASSPATH=<apk> app_process /system/bin com.axonkey.mobile.RearTaskFocusProbe"`
 * to dynamically resolve `IActivityTaskManager$Stub.TRANSACTION_setFocusedRootTask`.
 * Running as root avoids app-level hidden-API restrictions and hardcoding ROM-specific Binder codes.
 */
object RearTaskFocusProbe {
    @JvmStatic
    @SuppressLint("PrivateApi", "BlockedPrivateApi")
    fun main(args: Array<String>) {
        try {
            val stub = Class.forName("android.app.IActivityTaskManager\$Stub")
            val field = stub.declaredFields.firstOrNull {
                it.name == "TRANSACTION_setFocusedRootTask"
            } ?: return
            field.isAccessible = true
            val code = field.getInt(null)
            if (code <= 0) return

            val verifiedName = runCatching {
                val method = stub.declaredMethods.firstOrNull {
                    it.name == "getDefaultTransactionName" && it.parameterTypes.size == 1
                }
                method?.invoke(null, code) as? String
            }.getOrNull()

            if (verifiedName == null || verifiedName == "setFocusedRootTask") {
                println(code)
            }
        } catch (_: Throwable) {
            // Leave stdout empty so caller falls back cleanly.
        }
    }
}
