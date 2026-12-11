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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.etcd.jetcd.Client;
import io.etcd.jetcd.Lease;
import io.etcd.jetcd.api.LeaseGrpc.LeaseImplBase;
import io.etcd.jetcd.api.LeaseKeepAliveRequest;
import io.etcd.jetcd.api.LeaseKeepAliveResponse;
import io.etcd.jetcd.api.LeaseRevokeRequest;
import io.etcd.jetcd.api.LeaseRevokeResponse;
import io.etcd.jetcd.common.exception.ClosedClientException;
import io.etcd.jetcd.common.exception.EtcdException;
import io.etcd.jetcd.test.GrpcServerExtension;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.stub.StreamObserver;

import com.google.common.util.concurrent.MoreExecutors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * {@link Lease#keepAliveOnce(long)} renews leases over a stream that is reused across calls instead of opening a
 * stream per renewal.
 */
@Timeout(value = 1, unit = TimeUnit.MINUTES)
public class LeaseKeepAliveOnceReuseTest {
    private static final long TTL_SECONDS = 30;
    private static final long FIRST_LEASE_ID = 1;
    private static final long SECOND_LEASE_ID = 2;

    @RegisterExtension
    public final GrpcServerExtension grpcServer = new GrpcServerExtension().directExecutor();

    private TestLease leaseService;
    private Lease leaseClient;

    @BeforeEach
    public void setUp() {
        leaseService = new TestLease();
        grpcServer.getServiceRegistry().addService(leaseService);
        leaseClient = new LeaseImpl(new ClientConnectionManager(Client.builder(), grpcServer.getChannel()));
    }

    @AfterEach
    public void tearDown() {
        leaseClient.close();
    }

    @Test
    public void sequentialRenewalsReuseASingleStream() throws Exception {
        assertThat(leaseClient.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS).getID())
            .isEqualTo(FIRST_LEASE_ID);
        assertThat(leaseClient.keepAliveOnce(SECOND_LEASE_ID).get(5, TimeUnit.SECONDS).getID())
            .isEqualTo(SECOND_LEASE_ID);
        assertThat(leaseClient.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS).getTTL())
            .isEqualTo(TTL_SECONDS);

        assertThat(leaseService.streamsOpened()).isEqualTo(1);
        assertThat(leaseService.requests()).containsExactly(FIRST_LEASE_ID, SECOND_LEASE_ID, FIRST_LEASE_ID);
    }

    @Test
    public void concurrentRenewalsAreMatchedToTheirLease() throws Exception {
        final List<CompletableFuture<io.etcd.jetcd.lease.LeaseKeepAliveResponse>> renewals = new ArrayList<>();

        for (int i = 0; i < 64; i++) {
            renewals.add(leaseClient.keepAliveOnce(i % 8));
        }

        for (int i = 0; i < renewals.size(); i++) {
            assertThat(renewals.get(i).get(5, TimeUnit.SECONDS).getID()).isEqualTo(i % 8);
        }

        assertThat(leaseService.streamsOpened()).isEqualTo(1);
    }

    @Test
    public void renewalsDoNotOverlapWritesOnTheSharedStream() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ClientInterceptor pauseFirstWrite = new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                MethodDescriptor<ReqT, RespT> method, CallOptions options, Channel next) {
                return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, options)) {
                    @Override
                    public void sendMessage(ReqT message) {
                        if (((LeaseKeepAliveRequest) message).getID() == FIRST_LEASE_ID) {
                            writing.countDown();
                            try {
                                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(e);
                            }
                        }
                        super.sendMessage(message);
                    }
                };
            }
        };
        var channel = InProcessChannelBuilder.forName(grpcServer.getServerName())
            .directExecutor().intercept(pauseFirstWrite).build();
        var executor = MoreExecutors.newDirectExecutorService();
        var connection = new ClientConnectionManager(Client.builder().executorService(executor), channel);
        try (Lease client = new LeaseImpl(connection)) {
            var first = CompletableFuture.completedFuture(FIRST_LEASE_ID).thenComposeAsync(client::keepAliveOnce);
            assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();
            var cancelled = client.keepAliveOnce(SECOND_LEASE_ID);
            assertThat(cancelled.cancel(false)).isTrue();
            var second = client.keepAliveOnce(SECOND_LEASE_ID);
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).getID()).isEqualTo(FIRST_LEASE_ID);
            assertThat(second.get(5, TimeUnit.SECONDS).getID()).isEqualTo(SECOND_LEASE_ID);
            assertThat(leaseService.requests()).containsExactly(FIRST_LEASE_ID, SECOND_LEASE_ID);
        } finally {
            release.countDown();
            connection.close();
            executor.shutdownNow();
        }
    }

    @Test
    public void renewalAfterConnectionShutdownReportsClosedClient() {
        ClientConnectionManager connection = new ClientConnectionManager(Client.builder(), grpcServer.getChannel());
        Lease client = new LeaseImpl(connection);
        client.close();
        connection.close();

        assertThatThrownBy(() -> client.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(ClosedClientException.class);
        assertThat(leaseService.streamsOpened()).isZero();
    }

    @Test
    public void cancelledRenewalDoesNotPassItsResponseToTheNextCall() throws Exception {
        leaseService.hold();
        var cancelled = leaseClient.keepAliveOnce(FIRST_LEASE_ID);
        await().atMost(5, TimeUnit.SECONDS).until(() -> leaseService.requests().size() == 1);
        assertThat(cancelled.cancel(false)).isTrue();

        var next = leaseClient.keepAliveOnce(FIRST_LEASE_ID);
        await().atMost(5, TimeUnit.SECONDS).until(() -> leaseService.requests().size() == 2);
        leaseService.reply(FIRST_LEASE_ID, 0);
        leaseService.reply(FIRST_LEASE_ID, TTL_SECONDS);

        assertThat(next.get(5, TimeUnit.SECONDS).getTTL()).isEqualTo(TTL_SECONDS);
        assertThat(leaseService.streamsOpened()).isEqualTo(1);
    }

    @Test
    public void missingLeaseOnlyFailsItsOwnRenewal() throws Exception {
        leaseService.missingLeaseId(SECOND_LEASE_ID);

        final CompletableFuture<io.etcd.jetcd.lease.LeaseKeepAliveResponse> first = leaseClient
            .keepAliveOnce(FIRST_LEASE_ID);
        final CompletableFuture<io.etcd.jetcd.lease.LeaseKeepAliveResponse> second = leaseClient
            .keepAliveOnce(SECOND_LEASE_ID);

        assertThat(first.get(5, TimeUnit.SECONDS).getID()).isEqualTo(FIRST_LEASE_ID);
        assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(EtcdException.class);
    }

    @Test
    public void serverEndingTheStreamFailsTheRenewalAndTheNextCallReopensIt() {
        leaseService.endFirstStreamWithoutResponse();

        assertThatThrownBy(() -> leaseClient.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(EtcdException.class);

        assertThat(leaseClient.keepAliveOnce(SECOND_LEASE_ID).join().getID()).isEqualTo(SECOND_LEASE_ID);
        assertThat(leaseService.streamsOpened()).isEqualTo(2);
    }

    @Test
    public void responseSentBeforeTheStreamEndsIsDelivered() {
        leaseService.endFirstStreamAfterResponse();

        assertThat(leaseClient.keepAliveOnce(FIRST_LEASE_ID).join().getID()).isEqualTo(FIRST_LEASE_ID);

        await().atMost(5, TimeUnit.SECONDS).until(leaseService::firstStreamEnded);
    }

    @Test
    public void retryableStreamFailureIsRetried() throws Exception {
        leaseService.failFirstStreamWith(Status.UNAVAILABLE);

        var response = leaseClient.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS);

        assertThat(response.getID()).isEqualTo(FIRST_LEASE_ID);
        assertThat(response.getTTL()).isEqualTo(TTL_SECONDS);
        assertThat(leaseService.streamsOpened()).isEqualTo(2);
        assertThat(leaseService.requests()).containsExactly(FIRST_LEASE_ID, FIRST_LEASE_ID);
    }

    @Test
    public void nonRetryableStreamFailureIsNotRetried() {
        leaseService.failFirstStreamWith(Status.INVALID_ARGUMENT);

        assertThatThrownBy(() -> leaseClient.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(StatusRuntimeException.class);
        assertThat(leaseService.streamsOpened()).isEqualTo(1);
        assertThat(leaseService.requests()).containsExactly(FIRST_LEASE_ID);
    }

    @Test
    public void retryableStreamFailureIsNotRetriedWhenRetriesAreDisabled() {
        leaseService.failFirstStreamWith(Status.UNAVAILABLE);

        ClientConnectionManager connection = new ClientConnectionManager(
            Client.builder().retryMaxAttempts(0),
            grpcServer.getChannel());

        try (Lease noRetries = new LeaseImpl(connection)) {
            assertThatThrownBy(() -> noRetries.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(StatusRuntimeException.class);
            assertThat(leaseService.streamsOpened()).isEqualTo(1);
            assertThat(leaseService.requests()).containsExactly(FIRST_LEASE_ID);
        } finally {
            connection.close();
        }
    }

    @Test
    public void retryableStreamFailureDoesNotReopenTheStreamAfterClose() {
        leaseService.failFirstStreamWith(Status.UNAVAILABLE, leaseClient::close);

        var renewal = leaseClient.keepAliveOnce(FIRST_LEASE_ID);

        assertThatThrownBy(() -> renewal.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(ClosedClientException.class);
        assertThat(leaseService.streamsOpened()).isEqualTo(1);
        assertThat(leaseService.requests()).containsExactly(FIRST_LEASE_ID);
    }

    @Test
    public void closeFailsPendingRenewalsWithoutRevokingLeases() {
        leaseService.hold();

        final CompletableFuture<io.etcd.jetcd.lease.LeaseKeepAliveResponse> renewal = leaseClient
            .keepAliveOnce(FIRST_LEASE_ID);

        await().atMost(5, TimeUnit.SECONDS).until(() -> leaseService.requests().contains(FIRST_LEASE_ID));

        leaseClient.close();

        assertThatThrownBy(() -> renewal.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(ClosedClientException.class);
        await().atMost(5, TimeUnit.SECONDS).until(leaseService::firstStreamEnded);
        assertThat(leaseService.revokes()).isZero();
        assertThatThrownBy(() -> leaseClient.keepAliveOnce(FIRST_LEASE_ID).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(ClosedClientException.class);
    }

    private enum FirstStreamBehavior {
        RESPOND,
        RESPOND_THEN_END,
        END_WITHOUT_RESPONSE,
        HOLD
    }

    /**
     * A lease service that echoes every renewal with {@link #TTL_SECONDS}, and can misbehave on the first stream it
     * is opened with.
     */
    private static final class TestLease extends LeaseImplBase {
        private final AtomicInteger streamsOpened = new AtomicInteger();
        private final AtomicInteger revokes = new AtomicInteger();
        private final List<Long> requests = new CopyOnWriteArrayList<>();
        private final CountDownLatch firstStreamCompleted = new CountDownLatch(1);

        private volatile FirstStreamBehavior firstStreamBehavior = FirstStreamBehavior.RESPOND;
        private volatile Status firstStreamFailure;
        private volatile Runnable beforeFirstFailure;
        private volatile long missingLeaseId = -1;
        private volatile StreamObserver<LeaseKeepAliveResponse> heldResponses;

        void reply(long id, long ttl) {
            heldResponses.onNext(LeaseKeepAliveResponse.newBuilder().setID(id).setTTL(ttl).build());
        }

        void failFirstStreamWith(Status status) {
            failFirstStreamWith(status, null);
        }

        void failFirstStreamWith(Status status, Runnable beforeFailure) {
            beforeFirstFailure = beforeFailure;
            firstStreamFailure = status;
        }

        void endFirstStreamWithoutResponse() {
            firstStreamBehavior = FirstStreamBehavior.END_WITHOUT_RESPONSE;
        }

        void endFirstStreamAfterResponse() {
            firstStreamBehavior = FirstStreamBehavior.RESPOND_THEN_END;
        }

        void hold() {
            firstStreamBehavior = FirstStreamBehavior.HOLD;
        }

        void missingLeaseId(long leaseId) {
            missingLeaseId = leaseId;
        }

        int streamsOpened() {
            return streamsOpened.get();
        }

        int revokes() {
            return revokes.get();
        }

        List<Long> requests() {
            return requests;
        }

        boolean firstStreamEnded() {
            return firstStreamCompleted.getCount() == 0;
        }

        @Override
        public StreamObserver<LeaseKeepAliveRequest> leaseKeepAlive(
            StreamObserver<LeaseKeepAliveResponse> responses) {

            final boolean firstStream = streamsOpened.incrementAndGet() == 1;
            final FirstStreamBehavior behavior = firstStream ? firstStreamBehavior : FirstStreamBehavior.RESPOND;
            final Status failure = firstStream ? firstStreamFailure : null;
            if (behavior == FirstStreamBehavior.HOLD) {
                heldResponses = responses;
            }

            return new StreamObserver<LeaseKeepAliveRequest>() {
                private boolean ended;

                @Override
                public void onNext(LeaseKeepAliveRequest request) {
                    requests.add(request.getID());

                    synchronized (this) {
                        if (ended) {
                            return;
                        }

                        if (failure != null) {
                            ended = true;
                            if (beforeFirstFailure != null) {
                                beforeFirstFailure.run();
                            }
                            responses.onError(failure.asRuntimeException());
                            firstStreamCompleted.countDown();
                            return;
                        }

                        switch (behavior) {
                            case HOLD:
                                return;
                            case END_WITHOUT_RESPONSE:
                                end();
                                return;
                            case RESPOND_THEN_END:
                                respond(request);
                                end();
                                return;
                            case RESPOND:
                            default:
                                respond(request);
                        }
                    }
                }

                @Override
                public void onError(Throwable throwable) {
                    synchronized (this) {
                        ended = true;
                    }
                }

                @Override
                public void onCompleted() {
                    synchronized (this) {
                        end();
                    }
                }

                private void respond(LeaseKeepAliveRequest request) {
                    long ttl = request.getID() == missingLeaseId ? 0 : TTL_SECONDS;

                    responses
                        .onNext(
                            LeaseKeepAliveResponse.newBuilder()
                                .setID(request.getID())
                                .setTTL(ttl)
                                .build());
                }

                private void end() {
                    if (!ended) {
                        ended = true;
                        responses.onCompleted();
                        firstStreamCompleted.countDown();
                    }
                }
            };
        }

        @Override
        public void leaseRevoke(LeaseRevokeRequest request, StreamObserver<LeaseRevokeResponse> responseObserver) {
            revokes.incrementAndGet();
            responseObserver.onNext(LeaseRevokeResponse.getDefaultInstance());
            responseObserver.onCompleted();
        }
    }
}
