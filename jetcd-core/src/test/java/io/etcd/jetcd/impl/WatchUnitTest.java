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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentMatcher;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.api.Event;
import io.etcd.jetcd.api.Event.EventType;
import io.etcd.jetcd.api.WatchGrpc.WatchImplBase;
import io.etcd.jetcd.api.WatchRequest;
import io.etcd.jetcd.api.WatchResponse;
import io.etcd.jetcd.common.exception.ClosedClientException;
import io.etcd.jetcd.common.exception.EtcdException;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.support.Errors;
import io.etcd.jetcd.test.GrpcServerExtension;
import io.etcd.jetcd.watch.WatchEvent;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

import static io.etcd.jetcd.impl.TestUtil.bytesOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@Timeout(value = 30)
@ExtendWith(MockitoExtension.class)
public class WatchUnitTest {

    private static final ByteSequence KEY = bytesOf("test_key");
    @RegisterExtension
    public final GrpcServerExtension grpcServerRule = new GrpcServerExtension().directExecutor();

    private Watch watchClient;
    private ExecutorService executor = Executors.newFixedThreadPool(2);
    private AtomicReference<StreamObserver<WatchResponse>> responseObserverRef;
    @Mock
    private StreamObserver<WatchRequest> requestStreamObserverMock;

    // return a ArgumentMatcher that checks if the captured WatchRequest has same key.
    private static ArgumentMatcher<WatchRequest> hasCreateKey(ByteSequence key) {
        return o -> Arrays.equals(o.getCreateRequest().getKey().toByteArray(), key.getBytes());
    }

    private static WatchImplBase createWatchImpBase(AtomicReference<StreamObserver<WatchResponse>> responseObserverRef,
        StreamObserver<WatchRequest> requestStreamObserver) {
        return new WatchImplBase() {
            @Override
            public StreamObserver<WatchRequest> watch(StreamObserver<WatchResponse> responseObserver) {
                responseObserverRef.set(responseObserver);
                return requestStreamObserver;
            }
        };
    }

    private static void assertEqualOnWatchResponses(io.etcd.jetcd.watch.WatchResponse expected,
        io.etcd.jetcd.watch.WatchResponse actual) {
        assertThat(actual.getEvents().size()).isEqualTo(expected.getEvents().size());

        for (int idx = 0; idx < expected.getEvents().size(); idx++) {
            WatchEvent act = actual.getEvents().get(idx);
            WatchEvent exp = actual.getEvents().get(idx);
            assertThat(act.getEventType()).isEqualTo(exp.getEventType());
            assertEqualOnKeyValues(act.getKeyValue(), exp.getKeyValue());
            assertEqualOnKeyValues(act.getPrevKV(), exp.getPrevKV());
        }
    }

    private static void assertEqualOnKeyValues(KeyValue act, KeyValue exp) {
        assertThat(act.getModRevision()).isEqualTo(exp.getModRevision());
        assertThat(act.getCreateRevision()).isEqualTo(exp.getCreateRevision());
        assertThat(act.getLease()).isEqualTo(exp.getLease());
        assertThat(act.getValue().getBytes()).isEqualTo(exp.getValue().getBytes());
        assertThat(act.getVersion()).isEqualTo(exp.getVersion());
    }

    private static WatchResponse createWatchResponse(int id, Event... events) {
        WatchResponse.Builder builder = WatchResponse.newBuilder().setCreated(true).setWatchId(id);

        for (Event event : events) {
            builder.addEvents(event);
        }

        return builder.build();
    }

    @BeforeEach
    public void setUp() throws IOException {
        this.executor = Executors.newSingleThreadExecutor();
        this.responseObserverRef = new AtomicReference<>();

        this.grpcServerRule.getServiceRegistry().addService(createWatchImpBase(responseObserverRef, requestStreamObserverMock));

        this.watchClient = new WatchImpl(new ClientConnectionManager(Client.builder(), this.grpcServerRule.getChannel()));
    }

    @AfterEach
    public void tearDown() throws Exception {
        watchClient.close();
        grpcServerRule.getChannel().shutdownNow();
        executor.shutdownNow();
    }

    @Test
    public void testCreateWatcherAfterClientClosed() {
        watchClient.close();

        assertThatExceptionOfType(ClosedClientException.class)
            .isThrownBy(() -> watchClient.watch(KEY, Watch.listener(TestUtil::noOpWatchResponseConsumer)));
    }

    @Test
    public void testWatchOnSendingWatchCreateRequest() {
        try (Watch.Watcher watcher = watchClient.watch(
            KEY,
            WatchOption.DEFAULT,
            Watch.listener(TestUtil::noOpWatchResponseConsumer))) {
            // expects a WatchCreateRequest is created.
            verify(this.requestStreamObserverMock, timeout(100).times(1)).onNext(argThat(hasCreateKey(KEY)));
        }
    }

    @Test
    public void negativeStartRevisionResumesAfterTheCreationRevision() {
        try (Watch.Watcher watcher = watchClient.watch(KEY, WatchOption.builder().withRevision(-1).build(),
            Watch.listener(TestUtil::noOpWatchResponseConsumer))) {
            var stream = responseObserverRef.get();
            stream.onNext(createWatchResponse(1).toBuilder()
                .setHeader(io.etcd.jetcd.api.ResponseHeader.newBuilder().setRevision(20)).build());
            stream.onError(Status.UNAVAILABLE.asRuntimeException());

            verify(requestStreamObserverMock, timeout(3000)).onNext(argThat(
                request -> request.hasCreateRequest() && request.getCreateRequest().getStartRevision() == 21));
        }
    }

    @Test
    public void reconnectStartsAfterTheLastProgressRevision() {
        try (Watch.Watcher watcher = watchClient.watch(KEY, WatchOption.builder().withProgressNotify(true).build(),
            Watch.listener(TestUtil::noOpWatchResponseConsumer))) {
            var stream = responseObserverRef.get();
            stream.onNext(createWatchResponse(1).toBuilder()
                .setHeader(io.etcd.jetcd.api.ResponseHeader.newBuilder().setRevision(20)).build());
            stream.onNext(WatchResponse.newBuilder().setWatchId(1)
                .setHeader(io.etcd.jetcd.api.ResponseHeader.newBuilder().setRevision(25)).build());
            stream.onError(Status.UNAVAILABLE.asRuntimeException());

            verify(requestStreamObserverMock, timeout(3000)).onNext(argThat(
                request -> request.hasCreateRequest() && request.getCreateRequest().getStartRevision() == 26));
        }
    }

    @Test
    public void repeatedReconnectsPreserveTheNextUndeliveredRevision() {
        var received = new AtomicReference<io.etcd.jetcd.watch.WatchResponse>();
        try (Watch.Watcher watcher = watchClient.watch(KEY, WatchOption.builder().withRevision(10).build(),
            Watch.listener(received::set))) {
            for (int attempt = 1; attempt <= 3; attempt++) {
                verify(requestStreamObserverMock, timeout(5000).times(attempt)).onNext(argThat(
                    request -> request.hasCreateRequest() && request.getCreateRequest().getStartRevision() == 10));
                var responseObserver = responseObserverRef.get();
                responseObserver.onNext(createWatchResponse(attempt).toBuilder()
                    .setHeader(io.etcd.jetcd.api.ResponseHeader.newBuilder().setRevision(20 + attempt)).build());
                if (attempt < 3) {
                    Status failure = attempt == 1 ? Status.UNAVAILABLE.withDescription("connection lost") : Status.UNAVAILABLE;
                    responseObserver.onError(failure.asRuntimeException());
                }
            }

            responseObserverRef.get().onNext(WatchResponse.newBuilder().setWatchId(3)
                .addEvents(Event.newBuilder()
                    .setKv(io.etcd.jetcd.api.KeyValue.newBuilder().setModRevision(10)))
                .build());
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(
                () -> assertThat(received.get()).isNotNull().satisfies(response -> assertThat(response.getEvents())
                    .singleElement().satisfies(event -> assertThat(event.getKeyValue().getModRevision()).isEqualTo(10))));
        }
    }

    @Test
    public void testWatcherListenOnResponse() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<io.etcd.jetcd.watch.WatchResponse> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(response -> {
            ref.set(response);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, WatchOption.DEFAULT, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);

            WatchResponse putResponse = WatchResponse.newBuilder().setWatchId(0)
                .addEvents(Event.newBuilder().setType(EventType.PUT).build()).build();
            responseObserverRef.get().onNext(putResponse);

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertThat(ref.get().getEvents().size()).isEqualTo(1);
            assertThat(ref.get().getEvents().get(0).getEventType()).isEqualTo(WatchEvent.EventType.PUT);
        }
    }

    @Test
    public void testWatcherListenOnWatcherClose() throws InterruptedException {
        AtomicBoolean ref = new AtomicBoolean();
        Watch.Listener listener = Watch.listener(
            TestUtil::noOpWatchResponseConsumer,
            () -> ref.set(true));

        Watch.Watcher watcher = watchClient.watch(KEY, listener);

        executor.execute(() -> {
            try {
                Thread.sleep(20);
                watcher.close();
            } catch (InterruptedException e) {
                // do nothing
            }
        });

        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> assertThat(ref.get()).isTrue());
    }

    @SuppressWarnings("PMD.UnusedLocalVariable")
    @Test
    public void testWatcherListenOnWatchClientClose() throws InterruptedException {
        AtomicBoolean ref = new AtomicBoolean();

        Watch.Listener listener = Watch.listener(
            TestUtil::noOpWatchResponseConsumer,
            () -> ref.set(true));

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            executor.execute(() -> {
                try {
                    Thread.sleep(20);
                    watchClient.close();
                } catch (InterruptedException e) {
                    // do nothing
                }
            });

            await().atMost(15, TimeUnit.SECONDS).untilAsserted(() -> assertThat(ref.get()).isTrue());
        }
    }

    @Test
    public void testWatcherListenForMultiplePuts() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(2);
        List<io.etcd.jetcd.watch.WatchResponse> responses = new ArrayList<>();

        Watch.Listener listener = Watch.listener(r -> {
            responses.add(r);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);

            WatchResponse resp1 = WatchResponse.newBuilder().setWatchId(0)
                .addEvents(Event.newBuilder().setType(EventType.PUT)
                    .setKv(io.etcd.jetcd.api.KeyValue.newBuilder().setModRevision(2).build()).build())
                .build();

            WatchResponse resp2 = WatchResponse.newBuilder().setWatchId(0).addEvents(Event.newBuilder()
                .setType(EventType.PUT).setKv(io.etcd.jetcd.api.KeyValue.newBuilder().setModRevision(3).build()).build())
                .build();

            responseObserverRef.get().onNext(resp1);
            responseObserverRef.get().onNext(resp2);

            latch.await(4, TimeUnit.SECONDS);

            assertThat(responses).hasSize(2);
            assertEqualOnWatchResponses(responses.get(0), new io.etcd.jetcd.watch.WatchResponse(resp1));
            assertEqualOnWatchResponses(responses.get(1), new io.etcd.jetcd.watch.WatchResponse(resp2));
        }
    }

    @Test
    public void testWatcherDelete() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<io.etcd.jetcd.watch.WatchResponse> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(response -> {
            ref.set(response);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);

            WatchResponse deleteResponse = WatchResponse.newBuilder().setWatchId(0)
                .addEvents(Event.newBuilder().setType(EventType.DELETE).build()).build();
            responseObserverRef.get().onNext(deleteResponse);

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertEqualOnWatchResponses(ref.get(), new io.etcd.jetcd.watch.WatchResponse(deleteResponse));
        }
    }

    @Test
    public void testWatchOnUnrecoverableConnectionIssue() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(r -> {
        }, t -> {
            ref.set(t);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, WatchOption.DEFAULT, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);

            responseObserverRef.get().onNext(createdResponse);
            responseObserverRef.get().onError(Status.ABORTED.withDescription("connection error").asRuntimeException());

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertThat(ref.get()).isInstanceOf(EtcdException.class).hasMessageContaining("connection error");
        }
    }

    @Test
    public void testWatcherCreateOnCompactionError() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(r -> {
        }, t -> {
            ref.set(t);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);

            WatchResponse compactedResponse = WatchResponse.newBuilder().setCanceled(true).setCompactRevision(2).build();
            responseObserverRef.get().onNext(compactedResponse);

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertThat(ref.get()).isInstanceOf(EtcdException.class).hasFieldOrPropertyWithValue("compactedRevision", 2L);
        }
    }

    @Test
    public void testWatcherCreateOnCancellationWithNoReason() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(r -> {
        }, t -> {
            ref.set(t);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);

            WatchResponse canceledResponse = WatchResponse.newBuilder().setCanceled(true).build();
            responseObserverRef.get().onNext(canceledResponse);

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertThat(ref.get()).isInstanceOf(EtcdException.class)
                .hasMessageContaining("etcdserver: mvcc: required revision is a future revision");
        }
    }

    @Test
    public void testWatcherCreateOnCancellationWithReason() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(r -> {
        }, t -> {
            ref.set(t);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);

            WatchResponse canceledResponse = WatchResponse.newBuilder().setCanceled(true).setCancelReason("bad reason").build();
            responseObserverRef.get().onNext(canceledResponse);

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertThat(ref.get()).isInstanceOf(EtcdException.class).hasMessageContaining(canceledResponse.getCancelReason());
        }
    }

    @Test
    public void testWatcherCreateOnInvalidWatchID() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(r -> {
        }, t -> {
            ref.set(t);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            WatchResponse createdResponse = createWatchResponse(-1);
            responseObserverRef.get().onNext(createdResponse);

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertThat(ref.get()).isInstanceOf(EtcdException.class)
                .hasMessageContaining("etcd server failed to create watch id");
        }
    }

    @Test
    public void testWatcherWithRequireLeaderErrsOutOnNoLeader() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> ref = new AtomicReference<>();
        Watch.Listener listener = Watch.listener(r -> {
        }, t -> {
            ref.set(t);
            latch.countDown();
        });

        try (Watch.Watcher watcher = watchClient.watch(KEY, listener)) {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);
            responseObserverRef.get()
                .onError(Status.UNAVAILABLE.withDescription(Errors.NO_LEADER_ERROR_MESSAGE).asRuntimeException());

            latch.await(4, TimeUnit.SECONDS);

            assertThat(ref.get()).isNotNull();
            assertThat(ref.get()).isNotNull();
            assertThat(ref.get()).isInstanceOf(EtcdException.class)
                .hasMessageContaining(Errors.NO_LEADER_ERROR_MESSAGE);
            assertThat(watcher.isClosed()).isTrue();
        }
    }

    @Test
    public void testWatcherCloseSendsRstStream() throws InterruptedException {
        CountDownLatch closeLatch = new CountDownLatch(1);
        Watch.Listener listener = Watch.listener(
            TestUtil::noOpWatchResponseConsumer,
            () -> closeLatch.countDown());

        Watch.Watcher watcher = watchClient.watch(KEY, listener);
        try {
            WatchResponse createdResponse = createWatchResponse(0);
            responseObserverRef.get().onNext(createdResponse);

            watcher.close();

            boolean closedCompleted = closeLatch.await(1, TimeUnit.SECONDS);
            assertThat(closedCompleted).isTrue();

            assertThat(watcher.isClosed()).isTrue();

            verify(requestStreamObserverMock, timeout(100).atLeast(1)).onNext(argThat(hasCreateKey(KEY)));
        } finally {
            if (!watcher.isClosed()) {
                watcher.close();
            }
        }
    }
}
