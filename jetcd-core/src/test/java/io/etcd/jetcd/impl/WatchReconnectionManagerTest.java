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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.RetryContext;
import io.etcd.jetcd.watch.WatchState;
import io.vertx.core.Vertx;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Tag("watch")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class WatchReconnectionManagerTest {

    private final List<RetryContext> retries = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Throwable> reconnectFailure = new CompletableFuture<>();
    private Vertx vertx;
    private WatchStateMachine stateMachine;

    @BeforeEach
    public void setUp() {
        vertx = Vertx.vertx();
        stateMachine = createStateMachine();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private WatchReconnectionManager manager(WatchOption option) {
        return new WatchReconnectionManager(vertx.getOrCreateContext(), option, retries::add, stateMachine);
    }

    private void awaitSuccess(WatchReconnectionManager manager) {
        await().atMost(5, TimeUnit.SECONDS).until(() -> !manager.isReconnecting());
        assertThat(reconnectFailure).isNotDone();
    }

    @Test
    public void testSuccessfulReconnectionOnFirstAttempt() {
        var manager = manager(WatchOption.DEFAULT);
        var attempts = new AtomicInteger();

        manager.attemptReconnection(() -> {
            attempts.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }, reconnectFailure::complete);

        awaitSuccess(manager);
        assertThat(attempts).hasValue(1);
        assertThat(retries).isEmpty();
    }

    @Test
    public void testReconnectionAfterRetries() {
        var attempts = new AtomicInteger();
        var manager = manager(WatchOption.builder()
            .withMaxReconnectAttempts(5)
            .withInitialReconnectDelay(Duration.ofMillis(50))
            .withMaxReconnectDelay(Duration.ofMillis(200))
            .withReconnectJitter(Duration.ofMillis(25))
            .build());

        manager.attemptReconnection(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new IllegalStateException("disconnected");
            }
            return CompletableFuture.completedFuture(null);
        }, reconnectFailure::complete);

        awaitSuccess(manager);
        assertThat(retries).hasSize(2);
        assertThat(attempts).hasValue(3);
    }

    @Test
    public void testReconnectionFailureAfterMaxAttempts() throws Exception {
        var manager = manager(WatchOption.builder()
            .withMaxReconnectAttempts(3)
            .withInitialReconnectDelay(Duration.ofMillis(50))
            .withMaxReconnectDelay(Duration.ofMillis(100))
            .withReconnectJitter(Duration.ofMillis(25))
            .build());
        var attempts = new AtomicInteger();

        manager.attemptReconnection(() -> {
            throw new IllegalStateException("failure " + attempts.incrementAndGet());
        }, reconnectFailure::complete);

        assertThat(reconnectFailure.get(5, TimeUnit.SECONDS)).hasMessage("failure 4");
        assertThat(retries).hasSize(3);
        assertThat(manager.isReconnecting()).isFalse();
    }

    @Test
    public void testConcurrentReconnectionAttempts() {
        var manager = manager(WatchOption.DEFAULT);
        var pending = new CompletableFuture<Void>();
        var attempts = new AtomicInteger();

        manager.attemptReconnection(() -> {
            attempts.incrementAndGet();
            return pending;
        }, reconnectFailure::complete);
        await().atMost(5, TimeUnit.SECONDS).until(() -> attempts.get() == 1);
        manager.attemptReconnection(() -> {
            attempts.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }, reconnectFailure::complete);

        assertThat(manager.isReconnecting()).isTrue();
        pending.complete(null);
        awaitSuccess(manager);
        assertThat(attempts).hasValue(1);
    }

    @Test
    public void testCancelReconnection() {
        var manager = manager(WatchOption.builder()
            .withMaxReconnectAttempts(10)
            .withInitialReconnectDelay(Duration.ofMillis(100))
            .withReconnectJitter(Duration.ofMillis(50))
            .build());
        var attempts = new AtomicInteger();
        var pending = new CompletableFuture<Void>();
        manager.attemptReconnection(() -> attempts.incrementAndGet() == 1
            ? CompletableFuture.failedFuture(new IllegalStateException("disconnected"))
            : pending, reconnectFailure::complete);

        await().atMost(5, TimeUnit.SECONDS).until(() -> attempts.get() == 2);
        manager.cancelReconnection();
        pending.completeExceptionally(new IllegalStateException("late failure"));
        assertThat(manager.isReconnecting()).isFalse();
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(attempts).hasValue(2);
            assertThat(reconnectFailure).isNotDone();
        });
    }

    @Test
    public void testCancelWhenNotReconnecting() {
        var manager = manager(WatchOption.DEFAULT);
        manager.cancelReconnection();
        assertThat(manager.isReconnecting()).isFalse();
    }

    @Test
    void suppressesRetryNotificationsAfterWatchCloses() throws Exception {
        var manager = manager(WatchOption.builder()
            .withMaxReconnectAttempts(3)
            .withInitialReconnectDelay(Duration.ofMillis(50))
            .withReconnectJitter(Duration.ofMillis(25))
            .build());
        var attempts = new AtomicInteger();
        manager.attemptReconnection(() -> {
            if (attempts.incrementAndGet() == 3) {
                stateMachine.close();
            }
            throw new IllegalStateException("disconnected");
        }, reconnectFailure::complete);

        reconnectFailure.get(5, TimeUnit.SECONDS);
        assertThat(attempts).hasValue(4);
        assertThat(retries).extracting(RetryContext::attemptCount).containsExactly(1, 2);
    }

    @Test
    public void testCustomReconnectionParameters() throws Exception {
        var failure = new IllegalStateException("disconnected");
        var manager = manager(WatchOption.builder()
            .withMaxReconnectAttempts(3)
            .withInitialReconnectDelay(Duration.ofMillis(100))
            .withMaxReconnectDelay(Duration.ofSeconds(5))
            .withReconnectJitter(Duration.ofMillis(50))
            .build());

        manager.attemptReconnection(() -> CompletableFuture.failedFuture(failure), reconnectFailure::complete);

        assertThat(reconnectFailure.get(5, TimeUnit.SECONDS)).isSameAs(failure);
        assertThat(retries).containsExactly(
            new RetryContext(1, 3, failure),
            new RetryContext(2, 3, failure),
            new RetryContext(3, 3, failure));
        assertThat(retries).extracting(RetryContext::isLastAttempt).containsExactly(false, false, true);
    }

    private WatchStateMachine createStateMachine() {
        return new WatchStateMachine(new WatchStateMachine.Handler() {
            @Override
            public void onConnect() {
            }

            @Override
            public void onSubscribe() {
            }

            @Override
            public void onReady() {
            }

            @Override
            public void onReconnect() {
            }

            @Override
            public void onClose() {
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onStateChange(WatchState oldState, WatchState newState) {
            }
        });
    }

    @Test
    public void testReconnectionWithJitter() {
        var attempts = new AtomicInteger();
        List<Long> retryTimestamps = new CopyOnWriteArrayList<>();
        var option = WatchOption.builder()
            .withMaxReconnectAttempts(5)
            .withInitialReconnectDelay(Duration.ofMillis(100))
            .withMaxReconnectDelay(Duration.ofMillis(200))
            .withReconnectJitter(Duration.ofMillis(50))
            .build();
        var manager = new WatchReconnectionManager(vertx.getOrCreateContext(), option,
            retry -> retryTimestamps.add(System.currentTimeMillis()), stateMachine);

        manager.attemptReconnection(() -> {
            if (attempts.incrementAndGet() < 5) {
                return CompletableFuture.failedFuture(new IllegalStateException("disconnected"));
            }
            return CompletableFuture.completedFuture(null);
        }, reconnectFailure::complete);

        awaitSuccess(manager);
        assertThat(retryTimestamps).hasSize(4);

        // Verify jitter is applied - delays should vary
        List<Long> delays = new ArrayList<>();
        for (int i = 1; i < retryTimestamps.size(); i++) {
            delays.add(retryTimestamps.get(i) - retryTimestamps.get(i - 1));
        }

        // All delays should be within expected range (100ms base + 50ms jitter = 100-150ms range)
        for (Long delay : delays) {
            assertThat(delay).isBetween(95L, 250L); // Allow some timing variance
        }

        // Delays should not all be identical (jitter adds variance)
        Set<Long> uniqueDelays = new HashSet<>(delays);
        if (delays.size() >= 3) {
            assertThat(uniqueDelays.size()).isGreaterThan(1);
        }
    }

    @Test
    public void testCustomJitterConfiguration() {
        WatchOption optionWithJitter = WatchOption.builder()
            .withReconnectJitter(Duration.ofMillis(250))
            .build();

        assertThat(optionWithJitter.reconnectJitter()).isEqualTo(Duration.ofMillis(250));
    }

    @Test
    void unlimitedRetriesHaveNoFinalAttempt() {
        var manager = manager(WatchOption.builder().withMaxReconnectAttempts(-1)
            .withInitialReconnectDelay(Duration.ofMillis(10)).withMaxReconnectDelay(Duration.ofMillis(20))
            .withReconnectJitter(Duration.ofMillis(1)).build());
        var attempts = new AtomicInteger();
        manager.attemptReconnection(() -> attempts.incrementAndGet() <= 12
            ? CompletableFuture.failedFuture(new IllegalStateException("disconnected"))
            : CompletableFuture.completedFuture(null), reconnectFailure::complete);

        awaitSuccess(manager);
        assertThat(attempts).hasValue(13);
        assertThat(retries).hasSize(12).noneMatch(RetryContext::isLastAttempt);
    }

    @Test
    public void testMinimalJitterConfiguration() {
        var option = WatchOption.builder().withReconnectJitter(Duration.ofMillis(1)).build();
        assertThat(option.reconnectJitter()).isEqualTo(Duration.ofMillis(1));
        assertThat(manager(option)).isNotNull();
    }
}
