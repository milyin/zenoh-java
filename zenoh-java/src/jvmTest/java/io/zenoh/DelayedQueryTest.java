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

package io.zenoh;

import io.zenoh.bytes.Encoding;
import io.zenoh.bytes.ZBytes;
import io.zenoh.exceptions.ZError;
import io.zenoh.keyexpr.KeyExpr;
import io.zenoh.query.GetOptions;
import io.zenoh.query.Query;
import io.zenoh.query.Reply;
import io.zenoh.query.ReplyKeyExpr;
import io.zenoh.query.ReplyOptions;
import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class DelayedQueryTest {
    private static final byte[] DATA = {0, 42, -1, -128};
    private static final byte[] METADATA = {3, 0, 4};

    private static <T> Optional<T> next(BlockingQueue<Optional<T>> queue) throws InterruptedException {
        var item = queue.poll(5, TimeUnit.SECONDS);
        assertNotNull("Missing delivery or completion", item);
        return item;
    }

    @Test
    public void remoteGetWaitsForQueuedQueryAndRetainedBytesSurviveCompletion() throws Exception {
        String endpoint;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            endpoint = "tcp/127.0.0.1:" + socket.getLocalPort();
        }
        String scouting = "scouting: {multicast: {enabled: false}}";
        var router = Config.fromJson5("{mode:'router'," + scouting + ",listen:{endpoints:['" + endpoint + "']}}");
        var client = Config.fromJson5("{mode:'client'," + scouting + ",connect:{endpoints:['" + endpoint + "']}}");
        try (var server = Zenoh.open(router);
             var key = KeyExpr.tryFrom("test/java/delayed");
             var queryable = server.declareQueryable(key);
             var caller = Zenoh.open(client);
             var declared = caller.declareKeyExpr(key.toString())) {
            for (var selector : new KeyExpr[]{key, declared}) {
                exchange(caller, selector, queryable.getReceiver());
            }
        }
    }

    private void exchange(Session caller, KeyExpr key, BlockingQueue<Optional<Query>> requests) throws Exception {
        var options = new GetOptions();
        // Completion must arrive well before the native timeout.
        options.setTimeout(Duration.ofSeconds(30));
        var errors = caller.get(key, options);
        try (var query = next(requests).orElseThrow()) {
            assertNull(query.getPayload());
            assertNull(query.getAttachment());
            assertNull(query.getEncoding());
            assertEquals(ReplyKeyExpr.MATCHING_QUERY, query.getAcceptsReplies());
            assertNull(errors.poll(100, TimeUnit.MILLISECONDS));
            query.replyErr(ZBytes.from(DATA));
            var error = (Reply.Error) next(errors).orElseThrow();
            assertTrue(next(errors).isEmpty());
            assertArrayEquals(DATA, error.getError().toBytes());
            assertEquals(Encoding.ZENOH_BYTES, error.getEncoding());
        }

        options.setPayload(ZBytes.from(DATA));
        options.setEncoding(Encoding.ZENOH_BYTES);
        options.setAttachment(ZBytes.from(METADATA));
        var replies = caller.get(key, options);
        var queued = next(requests).orElseThrow();
        try (queued) {
            assertEquals(key, queued.getKeyExpr());
            assertEquals(Encoding.ZENOH_BYTES, queued.getEncoding());
            var reply = new ReplyOptions();
            reply.setAttachment(ZBytes.from(METADATA));
            queued.reply(queued.getKeyExpr(), ZBytes.from(DATA), reply);
            var sample = ((Reply.Success) next(replies).orElseThrow()).getSample();
            assertTrue(next(replies).isEmpty());
            assertArrayEquals(DATA, sample.getPayload().toBytes());
            assertArrayEquals(METADATA, sample.getAttachment().toBytes());
            assertThrows(ZError.class, () -> queued.replyErr("second reply"));
        }
        assertArrayEquals(DATA, queued.getPayload().toBytes());
        assertArrayEquals(METADATA, queued.getAttachment().toBytes());
        assertSame(queued.getPayload().toBytes(), queued.getPayload().toBytes());

        var failed = caller.get(key, new GetOptions());
        var pending = next(requests).orElseThrow();
        try (pending; var unrelated = KeyExpr.tryFrom("test/java/unrelated")) {
            var failure = assertThrows(ZError.class, () -> pending.reply(unrelated, "invalid"));
            assertTrue(failure.getMessage(), failure.getMessage().contains("does not intersect"));
            assertNull(failed.poll(100, TimeUnit.MILLISECONDS));
        }
        assertTrue(next(failed).isEmpty());
        pending.close();
        assertThrows(ZError.class, () -> pending.replyErr("already closed"));
    }
}
