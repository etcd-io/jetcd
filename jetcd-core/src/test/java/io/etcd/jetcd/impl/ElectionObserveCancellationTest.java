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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.Election;
import io.etcd.jetcd.api.ElectionGrpc;
import io.etcd.jetcd.api.LeaderRequest;
import io.etcd.jetcd.election.LeaderResponse;
import io.etcd.jetcd.support.CloseableClient;
import io.etcd.jetcd.test.GrpcServerExtension;
import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ElectionObserveCancellationTest {
    @RegisterExtension
    final GrpcServerExtension grpcServer = new GrpcServerExtension().directExecutor();

    @Test
    void closingOneObservationCancelsItsRpcAndLeavesOtherObservationsOpen() throws Exception {
        CompletableFuture<Void> firstCancelled = new CompletableFuture<>();
        CompletableFuture<Void> secondCancelled = new CompletableFuture<>();
        grpcServer.getServiceRegistry().addService(new ElectionGrpc.ElectionImplBase() {
            @Override
            public void observe(LeaderRequest request, StreamObserver<io.etcd.jetcd.api.LeaderResponse> response) {
                ServerCallStreamObserver<io.etcd.jetcd.api.LeaderResponse> stream = (ServerCallStreamObserver<io.etcd.jetcd.api.LeaderResponse>) response;
                CompletableFuture<Void> cancelled = request.getName().toStringUtf8().equals("first") ? firstCancelled
                    : secondCancelled;
                stream.setOnCancelHandler(() -> cancelled.complete(null));
                stream.onNext(io.etcd.jetcd.api.LeaderResponse.getDefaultInstance());
            }
        });
        ClientConnectionManager connection = new ClientConnectionManager(Client.builder(), grpcServer.getChannel());
        try {
            Election election = new ElectionImpl(connection);
            Observation first = new Observation();
            Observation second = new Observation();
            try (
                CloseableClient firstHandle = election.observeWithCancel(ByteSequence.from("first", StandardCharsets.UTF_8),
                    first);
                CloseableClient secondHandle = election.observeWithCancel(ByteSequence.from("second", StandardCharsets.UTF_8),
                    second)) {
                first.message.get(5, TimeUnit.SECONDS);
                second.message.get(5, TimeUnit.SECONDS);

                firstHandle.close();
                firstHandle.close();

                firstCancelled.get(5, TimeUnit.SECONDS);
                first.completed.get(5, TimeUnit.SECONDS);
                assertThat(second.completed).isNotDone();
                assertThat(secondCancelled).isNotDone();
            }
            secondCancelled.get(5, TimeUnit.SECONDS);
            second.completed.get(5, TimeUnit.SECONDS);
        } finally {
            connection.close();
        }
    }

    @Test
    void serverFailureStillReachesListenerBeforeHandleIsClosed() {
        grpcServer.getServiceRegistry().addService(new ElectionGrpc.ElectionImplBase() {
            @Override
            public void observe(LeaderRequest request, StreamObserver<io.etcd.jetcd.api.LeaderResponse> response) {
                response.onError(Status.PERMISSION_DENIED.withDescription("observation denied").asRuntimeException());
            }
        });
        ClientConnectionManager connection = new ClientConnectionManager(Client.builder(), grpcServer.getChannel());
        try {
            Election election = new ElectionImpl(connection);
            Observation listener = new Observation();
            try (CloseableClient handle = election.observeWithCancel(ByteSequence.from("denied", StandardCharsets.UTF_8),
                listener)) {
                assertThatThrownBy(() -> listener.completed.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(io.etcd.jetcd.common.exception.EtcdException.class)
                    .hasStackTraceContaining("observation denied");
                assertThat(listener.message).isNotDone();
            }
        } finally {
            connection.close();
        }
    }

    private static final class Observation implements Election.Listener {
        private final CompletableFuture<LeaderResponse> message = new CompletableFuture<>();
        private final CompletableFuture<Void> completed = new CompletableFuture<>();

        @Override
        public void onNext(LeaderResponse response) {
            message.complete(response);
        }

        @Override
        public void onError(Throwable throwable) {
            completed.completeExceptionally(throwable);
        }

        @Override
        public void onCompleted() {
            completed.complete(null);
        }
    }
}
