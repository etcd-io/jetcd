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

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import io.etcd.jetcd.common.exception.ErrorCode;
import io.etcd.jetcd.common.exception.Exceptions;
import io.etcd.jetcd.common.vertx.Failsafe;
import io.etcd.jetcd.grpc.GrpcService;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.support.Errors;
import io.vertx.core.Context;
import io.vertx.grpc.client.GrpcClientRequest;
import io.vertx.grpc.client.InvalidStatusException;
import io.vertx.grpc.common.GrpcStatus;
import io.vertx.grpc.common.WireFormat;

import dev.failsafe.RetryPolicy;

import static io.etcd.jetcd.common.exception.EtcdExceptionFactory.newClosedLeaseClientException;
import static io.etcd.jetcd.common.exception.EtcdExceptionFactory.newEtcdException;

/** Multiplexes application-driven renewals. Only the owner context touches stream state. */
final class ManualKeepAlive {
    private final GrpcService grpc;
    private final Context context;
    private final RetryPolicy<LeaseKeepAliveResponse> policy;
    private final Set<CompletableFuture<LeaseKeepAliveResponse>> calls = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    private Stream active;

    ManualKeepAlive(GrpcService grpc, RetryPolicy<LeaseKeepAliveResponse> policy) {
        this.grpc = grpc;
        this.context = grpc.vertx().getOrCreateContext();
        this.policy = policy;
    }

    @SuppressWarnings("UndefinedEquals") // Track each returned future by identity.
    synchronized CompletableFuture<LeaseKeepAliveResponse> renew(long id) {
        if (closed) {
            return CompletableFuture.failedFuture(newClosedLeaseClientException());
        }
        var result = new CompletableFuture<LeaseKeepAliveResponse>();
        calls.add(result);
        var execution = dev.failsafe.Failsafe.with(policy).with(Failsafe.vertxScheduler(context))
            .getStageAsync(() -> {
                if (closed || result.isDone()) {
                    return CompletableFuture.failedFuture(newClosedLeaseClientException());
                }
                var attempt = new Attempt(id, result, new CompletableFuture<>());
                if (active == null) {
                    active = new Stream();
                    active.pending.add(attempt);
                    active.open();
                } else {
                    active.enqueue(attempt);
                }
                return attempt.reply();
            });
        var unused = result.whenComplete((response, error) -> {
            calls.remove(result);
            if (!execution.isDone()) {
                execution.cancel(false);
            }
        });
        var unusedCompletion = execution.whenComplete((response, error) -> {
            if (error == null) {
                result.complete(response);
            } else {
                result.completeExceptionally(AbstractClient.originalFailure(error));
            }
        });
        return result;
    }

    synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        calls.forEach(call -> call.completeExceptionally(newClosedLeaseClientException()));
        context.runOnContext(ignored -> {
            if (active != null) {
                active.fail(newClosedLeaseClientException());
            }
        });
    }

    private record Attempt(long id, CompletableFuture<LeaseKeepAliveResponse> result,
        CompletableFuture<LeaseKeepAliveResponse> reply) {
    }

    private final class Stream {
        private final Queue<Attempt> pending = new ArrayDeque<>();
        private final Map<Long, Queue<Attempt>> sent = new HashMap<>();
        private GrpcClientRequest<io.etcd.jetcd.api.LeaseKeepAliveRequest, io.etcd.jetcd.api.LeaseKeepAliveResponse> rpc;

        void open() {
            try {
                grpc.auth().request(io.etcd.jetcd.api.LeaseGrpcClient.LeaseKeepAlive)
                    .onFailure(this::fail).onSuccess(auth -> {
                        if (closed || active != this) {
                            auth.request().cancel();
                            return;
                        }
                        rpc = auth.request().format(WireFormat.PROTOBUF);
                        rpc.response().onFailure(this::fail).onSuccess(response -> {
                            response.exceptionHandler(this::fail);
                            response.endHandler(ignored -> {
                                var status = response.status();
                                if (status != null && status != GrpcStatus.OK) {
                                    var message = response.statusMessage();
                                    boolean rejected = Errors.isRefreshableAuthError(status, message) && auth.invalidateToken();
                                    fail(new AbstractClient.GrpcResponseException(
                                        new InvalidStatusException(GrpcStatus.OK, status), message, rejected));
                                } else {
                                    fail(newEtcdException(ErrorCode.UNAVAILABLE, "keep alive stream ended without a response"));
                                }
                            });
                            response.handler(this::receive);
                        });
                        drain();
                    });
            } catch (RuntimeException error) {
                fail(error);
            }
        }

        void enqueue(Attempt attempt) {
            pending.add(attempt);
            drain();
        }

        private void drain() {
            while (rpc != null && !pending.isEmpty() && !closed && active == this) {
                var attempt = pending.remove();
                if (attempt.result().isDone()) {
                    continue;
                }
                // Keep a sent slot even after cancellation. A late reply must not satisfy a newer call.
                sent.computeIfAbsent(attempt.id(), ignored -> new ArrayDeque<>()).add(attempt);
                try {
                    rpc.write(io.etcd.jetcd.api.LeaseKeepAliveRequest.newBuilder().setID(attempt.id()).build())
                        .onFailure(this::fail);
                } catch (RuntimeException error) {
                    fail(error);
                }
            }
        }

        private void receive(io.etcd.jetcd.api.LeaseKeepAliveResponse response) {
            var queue = sent.get(response.getID());
            if (queue == null || active != this) {
                return;
            }
            var attempt = queue.remove();
            if (queue.isEmpty()) {
                sent.remove(response.getID());
            }
            if (response.getTTL() == 0) {
                attempt.reply()
                    .completeExceptionally(newEtcdException(ErrorCode.NOT_FOUND, "etcdserver: requested lease not found"));
            } else {
                attempt.reply().complete(new LeaseKeepAliveResponse(response));
            }
        }

        void fail(Throwable error) {
            if (active != this) {
                return;
            }
            active = null;
            if (rpc != null) {
                Exceptions.quietly(rpc::cancel);
            }
            pending.forEach(attempt -> attempt.reply().completeExceptionally(error));
            sent.values().forEach(queue -> queue.forEach(attempt -> attempt.reply().completeExceptionally(error)));
            pending.clear();
            sent.clear();
        }
    }
}
