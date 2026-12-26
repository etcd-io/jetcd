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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.DeleteOption;
import io.etcd.jetcd.options.GetOption;

/** Best-effort cleanup when etcd cannot remove a cancelled lock or election waiter with its own credentials. */
final class WaiterCleanup {
    private static final GetOption FIRST = GetOption.builder().isPrefix(true)
        .withSortField(GetOption.SortTarget.CREATE).withSortOrder(GetOption.SortOrder.ASCEND)
        .withKeysOnly(true).withLimit(1).build();

    private WaiterCleanup() {
    }

    static CompletableFuture<Boolean> removeIfQueued(KV kv, ByteSequence name, long leaseId, ByteSequence value) {
        // Both etcd concurrency services use <name>/<lease in hex>. Read the owner and the
        // exact key at the same revision. A repeated acquisition can refer to an existing owner.
        ByteSequence prefix = name.concat(ByteSequence.NAMESPACE_DELIMITER);
        ByteSequence key = keyForLease(prefix, leaseId);
        return kv.txn().Then(Op.get(prefix, FIRST), Op.get(key, GetOption.DEFAULT)).commit().thenCompose(snapshot -> {
            List<GetResponse> reads = snapshot.getGetResponses();
            if (reads.get(0).getKvs().isEmpty() || reads.get(1).getKvs().isEmpty()) {
                return CompletableFuture.completedFuture(false);
            }
            KeyValue owner = reads.get(0).getKvs().get(0);
            KeyValue waiter = reads.get(1).getKvs().get(0);
            if (owner.getLease() <= 0 || !owner.getKey().equals(keyForLease(prefix, owner.getLease()))
                || waiter.getLease() != leaseId || waiter.getVersion() != 1 || !value.equals(waiter.getValue())
                || owner.getCreateRevision() >= waiter.getCreateRevision()) {
                return CompletableFuture.completedFuture(false);
            }
            return removeIfUnchanged(kv, owner, waiter);
        });
    }

    private static ByteSequence keyForLease(ByteSequence prefix, long leaseId) {
        return prefix.concat(ByteSequence.from(Long.toHexString(leaseId), StandardCharsets.UTF_8));
    }

    // Never remove a replacement key or a waiter that could have become the owner.
    static CompletableFuture<Boolean> removeIfUnchanged(KV kv, KeyValue owner, KeyValue waiter) {
        return kv.txn()
            .If(new Cmp(owner.getKey(), Cmp.Op.EQUAL, CmpTarget.createRevision(owner.getCreateRevision())),
                new Cmp(waiter.getKey(), Cmp.Op.EQUAL, CmpTarget.modRevision(waiter.getModRevision())))
            .Then(Op.delete(waiter.getKey(), DeleteOption.DEFAULT))
            .commit().thenApply(TxnResponse::isSucceeded);
    }
}
