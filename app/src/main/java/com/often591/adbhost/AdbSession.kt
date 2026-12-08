package com.often591.adbhost

import java.io.InputStream

/** USB 连线和网络（本机）连线共用的操作。 */
interface AdbSession {
    val label: String
    fun shell(command: String): String
    fun installApk(input: InputStream, size: Long, onProgress: (Long) -> Unit): String
    fun close()
}
