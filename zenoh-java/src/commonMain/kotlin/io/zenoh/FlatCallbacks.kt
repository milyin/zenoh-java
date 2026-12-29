//
// Copyright (c) 2023 ZettaScale Technology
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

import io.zenoh.annotations.Unstable
import io.zenoh.bytes.Encoding
import io.zenoh.bytes.ZBytes
import io.zenoh.config.EntityGlobalId
import io.zenoh.config.WhatAmI
import io.zenoh.config.ZenohId
import io.zenoh.jni.bytes.ZBytes as JniBytes
import io.zenoh.pubsub.MatchingStatus
import io.zenoh.pubsub.Miss
import io.zenoh.query.Query
import io.zenoh.query.Reply
import io.zenoh.sample.Sample
import io.zenoh.scouting.Hello

/**
 * Adapters from the generated JNI callback lambdas to a plain
 * `(SdkType) -> Unit`. A callback argument whose type has a canonical output
 * is decomposed natively — a `Sample`, `Query`, `Hello` or `Reply` arrives
 * as its leaves in ONE JNI crossing (no per-field accessor calls) and the
 * SDK object graph is built from them via [Sample.fromParts] /
 * [Query.fromParts] / the [Hello] constructor. A `Query` additionally delivers
 * its owned handle as the final leaf so the [Query] can reply. A `Reply` is a
 * sum type decomposed as a product: both arms' leaves and their presence
 * flags are always in the signature, and `isOk` selects the active arm.
 */

// The SDK takes ownership only after construction succeeds. Keep the user
// callback outside this scope: it may retain the value even if it throws.
private inline fun <T> assemble(
    payload: JniBytes?,
    attachment: JniBytes?,
    extra: AutoCloseable? = null,
    build: () -> T
): T = try {
    build()
} catch (failure: Throwable) {
    payload?.close()
    attachment?.close()
    extra?.close()
    throw failure
}

internal fun sampleCallbackOf(f: (Sample) -> Unit): io.zenoh.jni.sample.SampleCallback =
    io.zenoh.jni.sample.SampleCallback { key, payload, id, schema, kind, timestamp, express,
                                        priority, congestion, attachment, reliability, sourceInfo ->
        f(assemble(payload, attachment) {
            Sample.fromParts(key, payload, id, schema, kind.wireValue, timestamp, express,
                priority.wireValue, congestion.wireValue, attachment, reliability.wireValue, sourceInfo)
        })
    }

@OptIn(Unstable::class)
internal fun matchingStatusCallbackOf(f: (MatchingStatus) -> Unit): io.zenoh.jni.boolCallback =
    io.zenoh.jni.boolCallback { f(MatchingStatus(it)) }

@OptIn(Unstable::class)
internal fun sampleMissCallbackOf(f: (Miss) -> Unit): io.zenoh.jni.pubsub.MissCallback =
    io.zenoh.jni.pubsub.MissCallback { miss ->
        f(Miss(EntityGlobalId(ZenohId(miss.source.zid), miss.source.eid.toUInt()), miss.nb))
    }

internal fun queryCallbackOf(f: (Query) -> Unit): io.zenoh.jni.query.QueryCallback =
    io.zenoh.jni.query.QueryCallback { key, params, payload, hasEncoding, id, schema, attachment, replies, query ->
        // The query may be queued. Only a successful reply or explicit close
        // should drop it and finalize the remote get. ID zero is zenoh/bytes.
        f(assemble(payload, attachment, query) {
            Query.fromParts(key, params, payload, if (hasEncoding) requireNotNull(id) else null,
                schema, attachment, replies.wireValue, query)
        })
    }

internal fun replyCallbackOf(f: (Reply) -> Unit): io.zenoh.jni.query.ReplyCallback =
    io.zenoh.jni.query.ReplyCallback { replier, isOk, hasSample, key, payload, id, schema, kind,
                                      timestamp, express, priority, congestion, attachment, reliability,
                                      sourceInfo, hasError, errorPayload, errorId, errorSchema ->
        f(assemble(payload, attachment, errorPayload) {
            val replierId = replier?.let { EntityGlobalId(ZenohId(it.zid), it.eid.toUInt()) }
            require(hasSample == isOk && hasError != isOk) { "Inconsistent reply arms" }
            if (isOk) {
                Reply.Success(
                    replierId,
                    Sample.fromParts(key!!, payload!!, id!!, schema, kind!!.wireValue, timestamp,
                        express!!, priority!!.wireValue, congestion!!.wireValue, attachment,
                        reliability!!.wireValue, sourceInfo)
                ).also { errorPayload?.close() }
            } else {
                Reply.Error(
                    replierId,
                    ZBytes.fromHandle(errorPayload!!),
                    errorId?.let { Encoding(it, errorSchema?.toString(Charsets.UTF_8)) } ?: Encoding.defaultEncoding()
                ).also {
                    payload?.close()
                    attachment?.close()
                }
            }
        })
    }

internal fun helloCallbackOf(
    f: (Hello) -> Unit
): io.zenoh.jni.scouting.HelloCallback =
    io.zenoh.jni.scouting.HelloCallback { whatAmI, zid, locators ->
        f(Hello(WhatAmI.fromJni(whatAmI), ZenohId(zid), locators))
    }
