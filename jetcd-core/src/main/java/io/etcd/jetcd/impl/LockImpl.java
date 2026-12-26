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
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Lock;
import io.etcd.jetcd.api.Compare;
import io.etcd.jetcd.api.DeleteRangeRequest;
import io.etcd.jetcd.api.PutRequest;
import io.etcd.jetcd.api.RangeRequest;
import io.etcd.jetcd.api.RequestOp;
import io.etcd.jetcd.api.TxnRequest;
import io.etcd.jetcd.api.VertxKVGrpc;
import io.etcd.jetcd.api.lock.LockRequest;
import io.etcd.jetcd.api.lock.UnlockRequest;
import io.etcd.jetcd.api.lock.VertxLockGrpc;
import io.etcd.jetcd.lock.LockResponse;
import io.etcd.jetcd.lock.UnlockResponse;
import io.etcd.jetcd.options.OptionsUtil;
import io.etcd.jetcd.support.Errors;
import io.etcd.jetcd.support.Util;

import com.google.protobuf.ByteString;

import static io.etcd.jetcd.common.exception.EtcdExceptionFactory.newLockAlreadyHeldException;
import static java.util.Objects.requireNonNull;

final class LockImpl extends Impl implements Lock {
    private final VertxLockGrpc.LockVertxStub stub;
    private final VertxKVGrpc.KVVertxStub kv;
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
        this.kv = Util.applyRequireLeader(true, connectionManager.newStub(VertxKVGrpc::newVertxStub));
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
        final ByteString start = Util.prefixNamespace(prefix, namespace);
        final ByteString end = Util.prefixNamespaceToRangeEnd(OptionsUtil.prefixEndOf(prefix), namespace);
        final ByteString key = start.concat(ByteString.copyFromUtf8(Long.toHexString(leaseId)));

        // Compare the entire prefix in the transaction. On contention, never create or delete
        // a key: a blocking lock call may already be waiting under this very lease.
        TxnRequest request = TxnRequest.newBuilder()
            .addCompare(Compare.newBuilder().setKey(start).setRangeEnd(end)
                .setTarget(Compare.CompareTarget.CREATE).setResult(Compare.CompareResult.EQUAL).setCreateRevision(0))
            .addSuccess(RequestOp.newBuilder().setRequestPut(PutRequest.newBuilder().setKey(key).setLease(leaseId)))
            .addFailure(RequestOp.newBuilder().setRequestRange(RangeRequest.newBuilder()
                .setKey(start).setRangeEnd(end).setSortTarget(RangeRequest.SortTarget.CREATE)
                .setSortOrder(RangeRequest.SortOrder.ASCEND).setLimit(1)))
            .build();

        var result = new CompletableFuture<LockResponse>();
        var transaction = execute(() -> {
            if (result.isDone()) {
                throw new CancellationException();
            }
            return kv.txn(request);
        }, Function.identity(), Errors::isRetryableForSafeRedoOp);

        // Keep observing an in-flight transaction even if the caller stops waiting for the result.
        var unused = transaction.thenAccept(response -> {
            if (!response.getSucceeded()) {
                var owners = response.getResponses(0).getResponseRange();
                if (owners.getKvsCount() == 0 || !owners.getKvs(0).getKey().equals(key)
                    || owners.getKvs(0).getLease() != leaseId) {
                    throw newLockAlreadyHeldException();
                }
            }
            var acquired = new LockResponse(io.etcd.jetcd.api.lock.LockResponse.newBuilder()
                .setHeader(response.getHeader()).setKey(key).build(), namespace);
            if (!result.complete(acquired) && response.getSucceeded()) {
                releaseUnusedLock(key, response.getHeader().getRevision());
            }
        }).exceptionally(error -> {
            result.completeExceptionally(error);
            return null;
        });
        return result;
    }

    private void releaseUnusedLock(ByteString key, long revision) {
        // This PUT created the key. A later write or reacquisition on the same lease must survive.
        TxnRequest release = TxnRequest.newBuilder()
            .addCompare(Compare.newBuilder().setKey(key).setTarget(Compare.CompareTarget.MOD)
                .setResult(Compare.CompareResult.EQUAL).setModRevision(revision))
            .addSuccess(RequestOp.newBuilder().setRequestDeleteRange(DeleteRangeRequest.newBuilder().setKey(key)))
            .build();
        var unused = execute(() -> kv.txn(release), Function.identity(), Errors::isRetryableForSafeRedoOp)
            .whenComplete((response, error) -> {
                if (error != null) {
                    logger().warn("Failed to release a cancelled tryLock acquisition", error);
                }
            });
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
