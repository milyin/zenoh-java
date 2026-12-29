//
// Copyright (c) 2026 ZettaScale Technology
//
// This program and the accompanying materials are made available under the
// terms of the Eclipse Public License 2.0 which is available at
// http://www.eclipse.org/legal/epl-2.0, or the Apache License, Version 2.0
// which is available at https://www.apache.org/licenses/LICENSE-2.0.
//
// SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
//
// Contributors:
//   ZettaScale Zenoh Team, <zenoh@zettascale.tech>
//

package io.zenoh

import io.zenoh.bytes.ZBytes
import io.zenoh.exceptions.ZError
import io.zenoh.exceptions.throwZError
import io.zenoh.jni.query.QueryCallback
import io.zenoh.keyexpr.KeyExpr
import io.zenoh.query.GetOptions
import io.zenoh.query.Reply
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CallbackOwnershipTest {
    @Test
    fun inactiveBuffersCloseAndTheDeliveredBufferClosesOnlyOnFirstRead() {
        val payload = ZBytes.from("inactive").toZZBytes()
        val attachment = ZBytes.from("inactive").toZZBytes()
        val error = ZBytes.from("retained").toZZBytes()
        lateinit var retained: ZBytes
        val callback = replyCallbackOf {
            retained = (it as Reply.Error).error
            throw IllegalStateException("after handoff")
        }

        // Supply real owners even in the slots normally left null by JNI.
        assertThrows(IllegalStateException::class.java) {
            callback.run(null, false, false, null, payload, null, null, null, null, null,
                null, null, attachment, null, null, true, error, 0, null)
        }
        assertTrue(payload.isClosed)
        assertTrue(attachment.isClosed)
        assertFalse(error.isClosed)
        val first = retained.toBytes()
        assertTrue(error.isClosed)
        assertArrayEquals("retained".encodeToByteArray(), first)
        assertSame(first, retained.toBytes())
    }

    @Test
    fun failedReplyAssemblyReleasesEveryBufferBeforeCallingUserCode() {
        val payload = ZBytes.from("sample").toZZBytes()
        val attachment = ZBytes.from("metadata").toZZBytes()
        val error = ZBytes.from("error").toZZBytes()
        val callback = replyCallbackOf { fail("unexpected handoff") }
        assertThrows(IllegalArgumentException::class.java) {
            callback.run(null, true, true, null, payload, null, null, null, null, null,
                null, null, attachment, null, null, true, error, 0, null)
        }
        assertTrue(payload.isClosed)
        assertTrue(attachment.isClosed)
        assertTrue(error.isClosed)
    }

    @Test
    fun failedQueryAssemblyReleasesTheRequestAndFinishesTheGet() {
        val key = KeyExpr.tryFrom("test/java/handoff")
        val adapter = queryCallbackOf { fail("unexpected handoff") }
        val checks = LinkedBlockingQueue<Result<Unit>>()
        val callback = QueryCallback { name, params, payload, _, _, schema, attachment, policy, owner ->
            // Force a missing ID after native delivery. Report failures back
            // to JUnit because a native worker can clear callback exceptions.
            checks.add(runCatching {
                assertThrows(IllegalArgumentException::class.java) {
                    adapter.run(name, params, payload, true, null, schema, attachment, policy, owner)
                }
                assertTrue(owner.isClosed)
                assertTrue(requireNotNull(payload).isClosed)
                assertTrue(requireNotNull(attachment).isClosed)
            })
        }
        val config = Config.fromJson5("{listen:{endpoints:[]},scouting:{multicast:{enabled:false}}}")
        Zenoh.open(config).use { session ->
            session.zSession!!.declareQueryable(key.toString(), true, callback, {}, onError = throwZError).use {
                val options = GetOptions(payload = ZBytes.from("data"), attachment = ZBytes.from("meta"))
                val replies = session.get(key, options)
                requireNotNull(checks.poll(5, TimeUnit.SECONDS)).getOrThrow()
                assertTrue(requireNotNull(replies.poll(5, TimeUnit.SECONDS)).isEmpty)
            }
        }
    }

    @Test
    fun bindingFailureLeavesTheQueryOpenUntilExplicitClose() {
        val config = Config.fromJson5("{listen:{endpoints:[]},scouting:{multicast:{enabled:false}}}")
        Zenoh.open(config).use { session ->
            val key = KeyExpr.tryFrom("test/java/binding")
            session.declareQueryable(key).use { queryable ->
                val replies = session.get(key)
                val query = requireNotNull(queryable.receiver.poll(5, TimeUnit.SECONDS)).orElseThrow()
                // Inject a closed native key without invalidating the caller's key.
                val closed = key.intoJniHandle().also { it.close() }
                query.use {
                    val failure = assertThrows(ZError::class.java) {
                        it.reply(KeyExpr(key.toString(), closed), "invalid")
                    }
                    assertTrue(failure.message.orEmpty().contains("closed", ignoreCase = true))
                    assertNull(replies.poll(100, TimeUnit.MILLISECONDS))
                }
                assertTrue(requireNotNull(replies.poll(5, TimeUnit.SECONDS)).isEmpty)
                assertThrows(ZError::class.java) { query.replyErr("already closed") }
            }
        }
    }
}
