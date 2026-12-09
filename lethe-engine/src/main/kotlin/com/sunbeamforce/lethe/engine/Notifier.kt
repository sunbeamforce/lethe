// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import java.util.concurrent.ConcurrentHashMap

/** One delivered `NOTIFY`: the channel, the payload, and the backend pid of the session that sent it. */
internal data class Notification(val channel: String, val payload: String, val senderPid: Int)

/**
 * The `LISTEN`/`NOTIFY` registry of one database. A session's listen set takes effect when its transaction commits; notifications are published to
 * the listeners at the notifier's commit, in commit order, and each listener's own queue keeps that order.
 */
internal class Notifier {
    private val listeners = ConcurrentHashMap<EngineSession, Set<String>>()

    /** Replaces the committed listen set of [s]. */
    fun register(s: EngineSession, channels: Set<String>) { if (channels.isEmpty()) listeners.remove(s) else listeners[s] = channels }

    fun channelsOf(s: EngineSession): Set<String> = listeners[s] ?: emptySet()

    fun remove(s: EngineSession) { listeners.remove(s) }

    /** Queues [batch] for every session listening on its channel (the sender too), then wakes those sessions. */
    @Synchronized fun publish(senderPid: Int, batch: List<Pair<String, String>>) {
        val woken = LinkedHashSet<EngineSession>()
        for ((channel, payload) in batch) for ((s, set) in listeners) if (channel in set) { s.inbox.add(Notification(channel, payload, senderPid)); woken += s }
        woken.forEach { it.wakeForNotifications() }
    }

    companion object {
        /** Postgres limits: a non-empty channel name of at most 63 bytes, and a payload shorter than 8000 bytes. */
        fun validate(channel: String, payload: String) {
            if (channel.isEmpty()) throw PgException("22023", "channel name cannot be empty")
            if (channel.toByteArray().size >= 64) throw PgException("22023", "channel name too long")
            if (payload.toByteArray().size >= 8000) throw PgException("22023", "payload string too long")
        }
    }
}
