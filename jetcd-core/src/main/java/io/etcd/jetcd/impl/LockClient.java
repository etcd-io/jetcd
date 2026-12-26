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

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Lock;
import io.etcd.jetcd.common.exception.LockAlreadyHeldException;
import io.etcd.jetcd.grpc.GrpcService;
import io.etcd.jetcd.lock.LockResponse;
import io.etcd.jetcd.lock.UnlockResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.DeleteOption;
import io.etcd.jetcd.options.OptionsUtil;
import io.etcd.jetcd.support.Util;
import io.vertx.core.Future;

import com.google.protobuf.ByteString;

import static java.util.Objects.requireNonNull;

final class LockClient extends AbstractClient implements Lock {
    private final ByteSequence namespace;

    LockClient(GrpcService grpcService) {
        super(grpcService);

        this.namespace = grpcService.getNamespace();
    }

    @Override
    public CompletableFuture<LockResponse> lock(ByteSequence name, long leaseId) {
        requireNonNull(name);

        io.etcd.jetcd.api.lock.LockRequest request = io.etcd.jetcd.api.lock.LockRequest.newBuilder()
            .setName(Util.prefixNamespace(name, namespace))
            .setLease(leaseId)
            .build();

        return executeCancellable(
            () -> grpc().auth().request(io.etcd.jetcd.api.lock.LockGrpcClient.Lock),
            request,
            response -> new LockResponse(response, namespace),
            false,
            AbstractClient::originalFailure,
            response -> unlock(response.getKey()),
            () -> WaiterCleanup.cancel(grpc(), name, leaseId, ByteSequence.EMPTY));
    }

    @Override
    public CompletableFuture<LockResponse> tryLock(ByteSequence name, long leaseId) {
        requireNonNull(name);
        if (leaseId <= 0) {
            throw new IllegalArgumentException("Expected a positive lease ID");
        }

        // Match etcd's mutex key format. Never overwrite or remove a queued waiter on contention.
        var prefix = name.concat(ByteSequence.NAMESPACE_DELIMITER);
        var start = Util.prefixNamespace(prefix, namespace);
        var end = Util.prefixNamespaceToRangeEnd(OptionsUtil.prefixEndOf(prefix), namespace);
        var key = start.concat(ByteString.copyFromUtf8(Long.toHexString(leaseId)));
        var empty = io.etcd.jetcd.api.Compare.newBuilder().setKey(start).setRangeEnd(end)
            .setTarget(io.etcd.jetcd.api.Compare.CompareTarget.CREATE)
            .setResult(io.etcd.jetcd.api.Compare.CompareResult.EQUAL).setCreateRevision(0);
        var acquire = io.etcd.jetcd.api.PutRequest.newBuilder().setKey(key).setLease(leaseId);
        var oldest = io.etcd.jetcd.api.RangeRequest.newBuilder().setKey(start).setRangeEnd(end)
            .setSortTarget(io.etcd.jetcd.api.RangeRequest.SortTarget.CREATE)
            .setSortOrder(io.etcd.jetcd.api.RangeRequest.SortOrder.ASCEND).setLimit(1);
        var txn = io.etcd.jetcd.api.TxnRequest.newBuilder().addCompare(empty)
            .addSuccess(io.etcd.jetcd.api.RequestOp.newBuilder().setRequestPut(acquire))
            .addFailure(io.etcd.jetcd.api.RequestOp.newBuilder().setRequestRange(oldest)).build();

        // Abandon unsent work, but keep a dispatched transaction observable even after cancellation.
        var result = new CompletableFuture<LockResponse>();
        var attempt = execute(() -> {
            if (result.isDone()) {
                return Future.failedFuture(new CancellationException());
            }
            return grpc().auth().request(io.etcd.jetcd.api.KVGrpcClient.Txn).compose(auth -> {
                if (result.isDone()) {
                    auth.request().cancel();
                    return Future.failedFuture(new CancellationException());
                }
                return send(auth, txn);
            });
        }, response -> {
            if (!response.getSucceeded()) {
                var range = response.getResponses(0).getResponseRange();
                if (range.getKvsCount() == 0 || range.getKvs(0).getLease() != leaseId
                    || !key.equals(range.getKvs(0).getKey())) {
                    throw new LockAlreadyHeldException();
                }
            }
            var grant = io.etcd.jetcd.api.lock.LockResponse.newBuilder()
                .setKey(key).setHeader(response.getHeader()).build();
            return new Acquisition(new LockResponse(grant, namespace), response.getSucceeded());
        }, false);
        var unused = attempt.whenComplete((grant, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
            } else if (!result.complete(grant.lock()) && grant.created()) {
                releaseLateGrant(this::deleteUnchangedGrant, grant.lock());
            }
        });
        return result;
    }

    private record Acquisition(LockResponse lock, boolean created) {
    }

    private CompletableFuture<?> deleteUnchangedGrant(LockResponse lock) {
        // A later acquisition on the same lease reuses the key but has a different revision.
        return new KVClient(grpc()).txn()
            .If(new Cmp(lock.getKey(), Cmp.Op.EQUAL, CmpTarget.modRevision(lock.getHeader().getRevision())))
            .Then(Op.delete(lock.getKey(), DeleteOption.DEFAULT)).commit();
    }

    @Override
    public CompletableFuture<UnlockResponse> unlock(ByteSequence lockKey) {
        requireNonNull(lockKey);

        io.etcd.jetcd.api.lock.UnlockRequest request = io.etcd.jetcd.api.lock.UnlockRequest.newBuilder()
            .setKey(Util.prefixNamespace(lockKey, namespace))
            .build();

        return execute(
            io.etcd.jetcd.api.lock.LockGrpcClient.Unlock,
            request,
            UnlockResponse::new,
            false);
    }
}
