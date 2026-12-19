package com.absolutex.remote.core

import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight in-memory sibling queue for books in the active remote folder.
 * Populated when a user opens a book from the remote folder browser so the reader
 * can offer Mihon-style Previous / Next volume navigation without re-listing SMB/FTP.
 */
object RemoteReadingQueue {
    private val queue = AtomicReference<List<String>>(emptyList())

    fun set(bookUris: List<String>) {
        queue.set(bookUris)
    }

    fun previousOf(uri: String): String? {
        val list = queue.get()
        val idx = list.indexOf(uri)
        return if (idx > 0) list[idx - 1] else null
    }

    fun nextOf(uri: String): String? {
        val list = queue.get()
        val idx = list.indexOf(uri)
        return if (idx in 0 until list.lastIndex) list[idx + 1] else null
    }
}
