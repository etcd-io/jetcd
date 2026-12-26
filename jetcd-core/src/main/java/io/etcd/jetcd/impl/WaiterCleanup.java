/*
 * Copyright 2016-2021 The jetcd authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.etcd.jetcd.impl;

import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.grpc.GrpcService;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.DeleteOption;
import io.etcd.jetcd.options.GetOption;

import com.google.protobuf.ByteString;

/** Best-effort cleanup when etcd cannot use the caller's credentials to remove a cancelled waiter. */
final class WaiterCleanup {
    private static final Logger LOG = LoggerFactory.getLogger(WaiterCleanup.class);
    private static final GetOption OLDEST = GetOption.builder().isPrefix(true).withLimit(1)
        .withSortField(GetOption.SortTarget.CREATE).withSortOrder(GetOption.SortOrder.ASCEND).build();

    private WaiterCleanup() {
    }

    static void cancel(GrpcService grpc, ByteSequence name, long lease, ByteSequence value) {
        if (lease <= 0) {
            return;
        }
        try {
            var unused = remove(new KVClient(grpc), name, lease, value).whenComplete((removed, error) -> {
                if (error != null) {
                    LOG.warn("Could not clean up cancelled waiter", error);
                }
            });
        } catch (RuntimeException error) {
            LOG.warn("Could not start cancelled waiter cleanup", error);
        }
    }

    static CompletableFuture<Boolean> remove(KV kv, ByteSequence name, long lease, ByteSequence value) {
        var prefix = name.concat(ByteSequence.NAMESPACE_DELIMITER);
        var key = queueKey(prefix, lease);
        // Read both keys in one snapshot. A repeated acquisition may already own the lock or election.
        return kv.txn().Then(Op.get(prefix, OLDEST), Op.get(key, GetOption.DEFAULT)).commit().thenCompose(snapshot -> {
            var reads = snapshot.getGetResponses();
            var owners = reads.getFirst().getKvs();
            var candidates = reads.getLast().getKvs();
            if (owners.isEmpty() || candidates.isEmpty()) {
                return CompletableFuture.completedFuture(false);
            }
            var owner = owners.getFirst();
            var waiter = candidates.getFirst();
            if (owner.getCreateRevision() >= waiter.getCreateRevision() || owner.getLease() <= 0
                || !owner.getKey().equals(queueKey(prefix, owner.getLease()))
                || waiter.getLease() != lease || waiter.getVersion() != 1 || !value.equals(waiter.getValue())) {
                return CompletableFuture.completedFuture(false);
            }
            return deleteIfStillQueued(kv, owner, waiter);
        });
    }

    private static ByteSequence queueKey(ByteSequence prefix, long lease) {
        return prefix.concat(ByteString.copyFromUtf8(Long.toHexString(lease)));
    }

    static CompletableFuture<Boolean> deleteIfStillQueued(KV kv, KeyValue owner, KeyValue waiter) {
        // A new owner or a modified waiter invalidates the snapshot. Never revoke the caller's lease.
        return kv.txn().If(
            new Cmp(owner.getKey(), Cmp.Op.EQUAL, CmpTarget.createRevision(owner.getCreateRevision())),
            new Cmp(waiter.getKey(), Cmp.Op.EQUAL, CmpTarget.modRevision(waiter.getModRevision())))
            .Then(Op.delete(waiter.getKey(), DeleteOption.DEFAULT)).commit().thenApply(TxnResponse::isSucceeded);
    }
}
