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
import io.etcd.jetcd.Lock;
import io.etcd.jetcd.api.lock.LockRequest;
import io.etcd.jetcd.api.lock.UnlockRequest;
import io.etcd.jetcd.api.lock.VertxLockGrpc;
import io.etcd.jetcd.common.exception.ErrorCode;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.lock.LockResponse;
import io.etcd.jetcd.lock.UnlockResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.DeleteOption;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.options.TxnOption;
import io.etcd.jetcd.support.Errors;
import io.etcd.jetcd.support.Util;

import static io.etcd.jetcd.common.exception.EtcdExceptionFactory.newEtcdException;
import static io.etcd.jetcd.common.exception.EtcdExceptionFactory.newLockAlreadyHeldException;
import static java.util.Objects.requireNonNull;

final class LockImpl extends Impl implements Lock {
    private final VertxLockGrpc.LockVertxStub stub;
    private final KV kv;
    private final ByteSequence namespace;

    // Lock operations are done in a context where a client is trying to implement
    // some strict mutual exclusion use case; in that type of context, it makes sense to always
    // apply require leader, since we don't want a client connected to a non-raft-leader server
    // to have a lock method just go silent if the server the client happens to be connected to
    // becomes partitioned from the actual raft-leader server in the etcd servers cluster:
    // in that scenario and without required leader, an attempt to lock could block forever
    // not because some other client is already holding a lock, but because the server the client
    // is connected to is partitioned and can't tell.
    // With require leader, in that case the call will fail and the client has the ability to
    // (a) know (b) retry on a different server.
    // The retry on a different server should happen automatically if the connection manager is using
    // a round robin strategy.
    private VertxLockGrpc.LockVertxStub stubWithLeader() {
        return Util.applyRequireLeader(true, stub);
    }

    LockImpl(ClientConnectionManager connectionManager) {
        super(connectionManager);

        this.stub = connectionManager.newStub(VertxLockGrpc::newVertxStub);
        this.kv = new KVImpl(connectionManager);
        this.namespace = connectionManager.getNamespace();
    }

    @Override
    public CompletableFuture<LockResponse> lock(ByteSequence name, long leaseId) {
        requireNonNull(name);

        LockRequest request = LockRequest.newBuilder()
            .setName(Util.prefixNamespace(name, namespace))
            .setLease(leaseId)
            .build();

        return execute(
            () -> stubWithLeader().lock(request),
            response -> new LockResponse(response, namespace),
            Errors::isRetryableForSafeRedoOp);
    }

    @Override
    public CompletableFuture<LockResponse> tryLock(ByteSequence name, long leaseId) {
        requireNonNull(name, "name should not be null");
        if (leaseId <= 0) {
            throw new IllegalArgumentException("leaseId should be positive");
        }

        // The keys match the ones used by clientv3/concurrency.Mutex, which also backs etcd's lock service:
        // the lock key is "<name>/<lease id in hex>" under "<name>/".
        final ByteSequence prefix = name.concat(ByteSequence.from("/", StandardCharsets.UTF_8));
        final ByteSequence key = prefix.concat(ByteSequence.from(Long.toHexString(leaseId), StandardCharsets.UTF_8));

        final GetOption ownerOption = GetOption.builder()
            .isPrefix(true)
            .withSortField(GetOption.SortTarget.CREATE)
            .withSortOrder(GetOption.SortOrder.ASCEND)
            .withLimit(1)
            .build();

        return kv
            .txn(TxnOption.builder().withAutoRetry().build())
            .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.createRevision(0)))
            .Then(
                Op.put(key, ByteSequence.EMPTY, PutOption.builder().withLeaseId(leaseId).build()),
                Op.get(prefix, ownerOption))
            .Else(
                Op.get(key, GetOption.DEFAULT),
                Op.get(prefix, ownerOption))
            .commit()
            .thenCompose(txn -> acquired(key, txn));
    }

    private CompletableFuture<LockResponse> acquired(ByteSequence key, TxnResponse txn) {
        final List<GetResponse> gets = txn.getGetResponses();
        final long revision;

        if (txn.isSucceeded()) {
            revision = txn.getHeader().getRevision();
        } else {
            final List<KeyValue> own = gets.get(0).getKvs();

            if (own.isEmpty()) {
                return CompletableFuture
                    .failedFuture(newEtcdException(ErrorCode.FAILED_PRECONDITION, "lock was released while acquiring it"));
            }

            revision = own.get(0).getCreateRevision();
        }

        final List<KeyValue> current = gets.get(txn.isSucceeded() ? 0 : 1).getKvs();

        if (current.isEmpty() || current.get(0).getCreateRevision() == revision) {
            return CompletableFuture.completedFuture(
                new LockResponse(
                    io.etcd.jetcd.api.lock.LockResponse.newBuilder()
                        .setHeader(txn.getResponseHeader())
                        .setKey(Util.prefixNamespace(key, namespace))
                        .build(),
                    namespace));
        }

        // A delayed cleanup or a retry must not delete a newer lock under the same lease.
        return kv
            .txn(TxnOption.builder().withAutoRetry().build())
            .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.createRevision(revision)))
            .Then(Op.delete(key, DeleteOption.DEFAULT))
            .commit()
            .thenCompose(ignored -> CompletableFuture.failedFuture(newLockAlreadyHeldException()));
    }

    @Override
    public CompletableFuture<UnlockResponse> unlock(ByteSequence lockKey) {
        requireNonNull(lockKey);

        UnlockRequest request = UnlockRequest.newBuilder()
            .setKey(Util.prefixNamespace(lockKey, namespace))
            .build();

        return execute(
            () -> stubWithLeader().unlock(request),
            UnlockResponse::new,
            Errors::isRetryableForSafeRedoOp);
    }
}
