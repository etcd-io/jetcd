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
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.Lease;
import io.etcd.jetcd.Lock;
import io.etcd.jetcd.lease.LeaseGrantResponse;
import io.etcd.jetcd.lock.LockResponse;
import io.etcd.jetcd.options.LeaseOption;
import io.etcd.jetcd.test.EtcdClusterExtension;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;

import static io.etcd.jetcd.api.lock.LockGrpc.getLockMethod;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(value = 2, unit = TimeUnit.MINUTES)
public class LockTest {
    @RegisterExtension
    public static final EtcdClusterExtension cluster = EtcdClusterExtension.builder()
        .withNodes(3)
        .build();

    private Lock lockClient;
    private static Lease leaseClient;
    private Set<ByteSequence> locksToRelease;

    private static final ByteSequence SAMPLE_NAME = ByteSequence.from("sample_name", StandardCharsets.UTF_8);
    private static final ByteSequence namespace = ByteSequence.from("test-ns/", StandardCharsets.UTF_8);
    private static final ByteSequence namespace2 = ByteSequence.from("test-ns2/", StandardCharsets.UTF_8);

    @BeforeAll
    public static void setUp() {
        Client client = TestUtil.client(cluster).build();
        leaseClient = client.getLeaseClient();
    }

    @BeforeEach
    public void setUpEach() {
        locksToRelease = new HashSet<>();
    }

    @AfterEach
    public void tearDownEach() throws Exception {
        for (ByteSequence lockKey : locksToRelease) {
            lockClient.unlock(lockKey).get();
        }
    }

    private void initializeLockCLient(boolean useNamespace) {
        Client client = useNamespace
            ? TestUtil.client(cluster).namespace(namespace).build()
            : TestUtil.client(cluster).build();

        this.lockClient = client.getLockClient();
    }

    static Stream<Arguments> parameters() {
        return Stream.of(Arguments.of(true), Arguments.of(false));
    }

    @ParameterizedTest
    @MethodSource("parameters")
    public void testLockWithoutLease(boolean useNamespace) throws Exception {
        initializeLockCLient(useNamespace);
        CompletableFuture<LockResponse> feature = lockClient.lock(SAMPLE_NAME, 0);
        LockResponse response = feature.get();
        locksToRelease.add(response.getKey());

        assertThat(response.getHeader()).isNotNull();
        assertThat(response.getKey()).isNotNull();
    }

    @ParameterizedTest
    @MethodSource("parameters")
    public void testLockWithNotExistingLease(boolean useNamespace) {
        Throwable exception = assertThrows(ExecutionException.class, () -> {
            initializeLockCLient(useNamespace);
            CompletableFuture<LockResponse> feature = lockClient.lock(SAMPLE_NAME, 123456);
            LockResponse response = feature.get();
            locksToRelease.add(response.getKey());
        });
        assertThat(exception.getMessage().contains("etcdserver: requested lease not found")).isTrue();
    }

    @ParameterizedTest
    @MethodSource("parameters")
    public void testLockWithLease(boolean useNamespace) throws Exception {
        initializeLockCLient(useNamespace);
        ByteSequence name = TestUtil.randomByteSequence();
        long lease = grantLease(5);
        LockResponse owner = lockClient.lock(name, lease).get(5, TimeUnit.SECONDS);
        locksToRelease.add(owner.getKey());

        // The lease starts at grant, before the client receives the lock response.
        LeaseOption withKeys = LeaseOption.builder().withAttachedKeys().build();
        ByteSequence ownerKey = useNamespace ? namespace.concat(owner.getKey()) : owner.getKey();
        assertThat(leaseClient.timeToLive(lease, withKeys).get().getKeys()).containsExactly(ownerKey);

        LockResponse next = lockClient.lock(name, 0).get(15, TimeUnit.SECONDS);
        locksToRelease.add(next.getKey());
        assertThat(next.getKey()).isNotEqualTo(owner.getKey());
        assertThat(leaseClient.timeToLive(lease, LeaseOption.DEFAULT).get().getTTL()).isEqualTo(-1);
    }

    @ParameterizedTest
    @MethodSource("parameters")
    public void testLockAndUnlock(boolean useNamespace) throws Exception {
        initializeLockCLient(useNamespace);
        long lease = grantLease(20);
        CompletableFuture<LockResponse> feature = lockClient.lock(SAMPLE_NAME, lease);
        LockResponse response = feature.get();

        lockClient.unlock(response.getKey()).get();

        long startTime = System.currentTimeMillis();

        CompletableFuture<LockResponse> feature2 = lockClient.lock(SAMPLE_NAME, 0);
        LockResponse response2 = feature2.get();

        long time = System.currentTimeMillis() - startTime;

        locksToRelease.add(response2.getKey());

        assertThat(response2.getKey()).isNotEqualTo(response.getKey());
        assertThat(time <= 500).withFailMessage(String.format("Lease not unlocked, wait time was too long (%dms)", time))
            .isTrue();
    }

    @ParameterizedTest
    @MethodSource("parameters")
    public void cancelWaitingLockReleasesTheWaiter(boolean useNamespace) throws Exception {
        assertWaiterRemoved(useNamespace, waiting -> {
            assertThrows(TimeoutException.class, () -> waiting.get(0, TimeUnit.SECONDS));
            assertThat(waiting.cancel(true)).isTrue();
        });
    }

    @Test
    public void orTimeoutReleasesTheWaiter() throws Exception {
        assertWaiterRemoved(false, waiting -> assertThatThrownBy(
            () -> waiting.orTimeout(0, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(TimeoutException.class));
    }

    @Test
    public void completeOnTimeoutReleasesTheWaiter() throws Exception {
        assertWaiterRemoved(true, waiting -> assertThat(waiting.completeOnTimeout(null, 0, TimeUnit.SECONDS))
            .succeedsWithin(5, TimeUnit.SECONDS).isNull());
    }

    @Test
    public void cancelWaitingLockWithAuth() throws Exception {
        TestUtil.withAuthenticatedClient(namespace,
            client -> assertWaiterRemoved(client, waiting -> assertThat(waiting.cancel(false)).isTrue()));
    }

    private void assertWaiterRemoved(boolean useNamespace, Consumer<CompletableFuture<LockResponse>> stopWaiting)
        throws Exception {
        try (Client client = TestUtil.client(cluster).namespace(useNamespace ? namespace : ByteSequence.EMPTY).build()) {
            assertWaiterRemoved(client, stopWaiting);
        }
    }

    private void assertWaiterRemoved(Client client, Consumer<CompletableFuture<LockResponse>> stopWaiting) throws Exception {
        Lease leases = client.getLeaseClient();
        long ownerLease = leases.grant(30).get().getID();
        long waiterLease = leases.grant(30).get().getID();
        long nextLease = leases.grant(30).get().getID();
        try {
            Lock lock = client.getLockClient();
            LockResponse owner = lock.lock(SAMPLE_NAME, ownerLease).get(5, TimeUnit.SECONDS);
            ByteSequence waiterKey = SAMPLE_NAME.concat(TestUtil.bytesOf("/" + Long.toHexString(waiterLease)));
            CompletableFuture<LockResponse> waiting = lock.lock(SAMPLE_NAME, waiterLease);

            await().atMost(5, TimeUnit.SECONDS)
                .until(() -> client.getKVClient().get(waiterKey).get().getCount() == 1);
            stopWaiting.accept(waiting);
            await().atMost(5, TimeUnit.SECONDS)
                .until(() -> client.getKVClient().get(waiterKey).get().getCount() == 0);
            assertThat(client.getKVClient().get(owner.getKey()).get().getCount()).isEqualTo(1);

            lock.unlock(owner.getKey()).get(5, TimeUnit.SECONDS);
            LockResponse next = lock.lock(SAMPLE_NAME, nextLease).get(5, TimeUnit.SECONDS);
            assertThat(next.getKey()).isNotEqualTo(owner.getKey());
        } finally {
            leases.revoke(ownerLease).get(5, TimeUnit.SECONDS);
            leases.revoke(waiterLease).get(5, TimeUnit.SECONDS);
            leases.revoke(nextLease).get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void cancelAfterLockGrantedUnlocksTheGrantedKey() throws Exception {
        CountDownLatch responseReady = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        AtomicReference<ByteSequence> grantedKey = new AtomicReference<>();

        ClientInterceptor holdLockResponse = new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                MethodDescriptor<ReqT, RespT> method,
                CallOptions callOptions,
                Channel next) {
                ClientCall<ReqT, RespT> call = next.newCall(method, callOptions);
                if (!getLockMethod().getFullMethodName().equals(method.getFullMethodName())) {
                    return call;
                }
                return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(call) {
                    @Override
                    public void start(Listener<RespT> responseListener, Metadata headers) {
                        delegate().start(
                            new ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
                                @Override
                                public void onMessage(RespT message) {
                                    io.etcd.jetcd.api.lock.LockResponse response = (io.etcd.jetcd.api.lock.LockResponse) message;
                                    grantedKey.set(ByteSequence.from(response.getKey()));
                                    responseReady.countDown();
                                    try {
                                        releaseResponse.await(5, TimeUnit.SECONDS);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                    super.onMessage(message);
                                }
                            },
                            headers);
                    }
                };
            }
        };

        long lease = grantLease(30);
        try (Client client = TestUtil.client(cluster).interceptor(holdLockResponse).build();
            Client observer = TestUtil.client(cluster).build()) {
            CompletableFuture<LockResponse> waiting = client.getLockClient().lock(SAMPLE_NAME, lease);
            try {
                assertThat(responseReady.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(observer.getKVClient().get(grantedKey.get()).get(5, TimeUnit.SECONDS).getCount()).isEqualTo(1);
                assertThat(waiting.cancel(true)).isTrue();
            } finally {
                releaseResponse.countDown();
            }

            await().atMost(5, TimeUnit.SECONDS)
                .until(() -> observer.getKVClient().get(grantedKey.get()).get().getCount() == 0);
        } finally {
            leaseClient.revoke(lease).get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void testLockSegregationByNamespaces() throws Exception {
        initializeLockCLient(false);

        // prepare two LockClients with different namespaces, lock operations on one LockClient
        // should have no effect on the other client.
        Client clientWithNamespace = TestUtil.client(cluster).namespace(namespace).build();
        Lock lockClientWithNamespace = clientWithNamespace.getLockClient();

        long lease = grantLease(5);
        CompletableFuture<LockResponse> feature = lockClientWithNamespace.lock(SAMPLE_NAME, lease);
        LockResponse response = feature.get();

        assertThat(response.getKey().startsWith(SAMPLE_NAME)).isTrue();

        // Unlock by full key name using LockClient without namespace, thus it should not take
        // much time to lock the same key again.
        ByteSequence nsKey = ByteSequence.from(namespace.concat(response.getKey()).getBytes());
        lockClient.unlock(nsKey).get();
        lease = grantLease(30);
        CompletableFuture<LockResponse> feature2 = lockClientWithNamespace.lock(SAMPLE_NAME, lease);
        LockResponse response2 = feature2.get();

        long timestamp2 = System.currentTimeMillis();

        long startTime = System.currentTimeMillis();
        assertThat(response2.getKey().startsWith(SAMPLE_NAME)).isTrue();
        assertThat(response2.getKey()).isNotEqualTo(response.getKey());
        assertThat((timestamp2 - startTime) <= 1000)
            .withFailMessage(String.format("Lease not unlocked, wait time was too long (%dms)", timestamp2 - startTime))
            .isTrue();

        locksToRelease.add(ByteSequence.from(namespace.concat(response2.getKey()).getBytes()));

        // Lock the same key using LockClient with another namespace, it also should not take much time.
        lease = grantLease(5);
        Client clientWithNamespace2 = TestUtil.client(cluster).namespace(namespace2).build();
        Lock lockClientWithNamespace2 = clientWithNamespace2.getLockClient();
        CompletableFuture<LockResponse> feature3 = lockClientWithNamespace2.lock(SAMPLE_NAME, lease);
        LockResponse response3 = feature3.get();

        long timestamp3 = System.currentTimeMillis();

        assertThat(response3.getKey().startsWith(SAMPLE_NAME)).isTrue();
        assertThat(response3.getKey()).isNotEqualTo(response2.getKey());
        assertThat((timestamp3 - timestamp2) <= 1000)
            .withFailMessage(
                String.format("wait time for requiring the lock was too long (%dms)", timestamp3 - timestamp2))
            .isTrue();

        locksToRelease.add(ByteSequence.from(namespace2.concat(response3.getKey()).getBytes()));
    }

    private static long grantLease(long ttl) throws Exception {
        CompletableFuture<LeaseGrantResponse> feature = leaseClient.grant(ttl);
        LeaseGrantResponse response = feature.get();
        return response.getID();
    }
}
