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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.etcd.jetcd.watch.WatchState;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for WatchStateMachine state transitions.
 */
@Tag("watch")
class WatchStateMachineTest {

    private TestHandler handler;
    private WatchStateMachine stateMachine;

    @BeforeEach
    void setUp() {
        handler = new TestHandler();
        stateMachine = new WatchStateMachine(handler);
    }

    @Test
    void testHappyPath() {
        // Initial state
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.CONNECTING);

        // Start
        stateMachine.start();
        assertThat(handler.events).containsExactly("onConnect");
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.CONNECTING);

        // Stream ready
        handler.clear();
        stateMachine.streamReady();
        assertThat(handler.events).containsExactly("onStateChange", "onSubscribe");
        assertThat(handler.lastOldState).isEqualTo(WatchState.CONNECTING);
        assertThat(handler.lastNewState).isEqualTo(WatchState.SUBSCRIBING);
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.SUBSCRIBING);

        // Watch created
        handler.clear();
        stateMachine.watchCreated();
        assertThat(handler.events).containsExactly("onStateChange", "onReady");
        assertThat(handler.lastOldState).isEqualTo(WatchState.SUBSCRIBING);
        assertThat(handler.lastNewState).isEqualTo(WatchState.WATCHING);
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.WATCHING);
        assertThat(stateMachine.isWatching()).isTrue();
    }

    @Test
    void testReconnectionFlow() {
        // Get to WATCHING state
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        handler.clear();

        // Transport failure
        stateMachine.streamError(new RuntimeException("connection lost"));
        assertThat(handler.events).containsExactly("onError", "onStateChange", "onReconnect");
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.RECONNECTING);
        assertThat(handler.lastOldState).isEqualTo(WatchState.WATCHING);
        assertThat(handler.lastNewState).isEqualTo(WatchState.RECONNECTING);

        // Reconnect succeeds
        handler.clear();
        stateMachine.reconnectSucceeded();
        assertThat(handler.events).containsExactly("onStateChange", "onConnect");
        assertThat(handler.lastOldState).isEqualTo(WatchState.RECONNECTING);
        assertThat(handler.lastNewState).isEqualTo(WatchState.CONNECTING);
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.CONNECTING);
    }

    @Test
    void testStreamErrorTriggersReconnectOnlyOnce() {
        // Get to WATCHING state
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        handler.clear();

        // Stream error
        RuntimeException error = new RuntimeException("connection lost");
        stateMachine.streamError(error);
        stateMachine.streamError(new RuntimeException("duplicate failure"));
        assertThat(handler.events).containsExactly("onError", "onStateChange", "onReconnect");
        assertThat(handler.lastError).isEqualTo(error);
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.RECONNECTING);
    }

    @Test
    void testReconnectFailed() {
        // Get to RECONNECTING state
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        stateMachine.streamError(new RuntimeException("connection lost"));
        handler.clear();

        // Reconnect fails
        RuntimeException error = new RuntimeException("max retries exceeded");
        stateMachine.reconnectFailed(error);
        assertThat(handler.events).containsExactly("onStateChange", "onError", "onClose");
        assertThat(handler.lastError).isEqualTo(error);
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.CLOSED);
        assertThat(stateMachine.isClosed()).isTrue();
    }

    @Test
    void testWatchCanceled() {
        // Get to WATCHING state
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        handler.clear();

        // Watch canceled by server
        RuntimeException error = new RuntimeException("watch canceled");
        stateMachine.watchCanceled(error);
        assertThat(handler.events).containsExactly("onStateChange", "onError", "onClose");
        assertThat(handler.lastError).isEqualTo(error);
        assertThat(stateMachine.currentState()).isEqualTo(WatchState.CLOSED);
    }

    @Test
    void testCloseFromConnecting() {
        stateMachine.start();
        handler.clear();

        stateMachine.close();
        assertThat(handler.events).containsExactly("onStateChange", "onClose");
        assertThat(stateMachine.isClosed()).isTrue();
    }

    @Test
    void testCloseFromWatching() {
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        handler.clear();

        stateMachine.close();
        assertThat(handler.events).containsExactly("onStateChange", "onClose");
        assertThat(stateMachine.isClosed()).isTrue();
    }

    @Test
    void testCloseFromReconnecting() {
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        stateMachine.streamError(new RuntimeException("connection lost"));
        handler.clear();

        stateMachine.close();
        assertThat(handler.events).containsExactly("onStateChange", "onClose");
        assertThat(stateMachine.isClosed()).isTrue();
    }

    @Test
    void testDoubleCloseIsIgnored() {
        stateMachine.start();
        stateMachine.close();
        handler.clear();

        stateMachine.close();
        assertThat(handler.events).isEmpty();
    }

    @Test
    void testInvalidStateTransitionStreamReady() {
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        handler.clear();

        // streamReady in WATCHING state is invalid
        stateMachine.streamReady();
        assertThat(handler.events).containsExactly("onError");
        assertThat(handler.lastError).isInstanceOf(IllegalStateException.class);
        assertThat(handler.lastError.getMessage()).contains("streamReady()").contains("WATCHING");
    }

    @Test
    void testInvalidStateTransitionWatchCreated() {
        stateMachine.start();
        handler.clear();

        // watchCreated in CONNECTING state is invalid
        stateMachine.watchCreated();
        assertThat(handler.events).containsExactly("onError");
        assertThat(handler.lastError).isInstanceOf(IllegalStateException.class);
        assertThat(handler.lastError.getMessage()).contains("watchCreated()").contains("CONNECTING");
    }

    @Test
    void testInvalidStateTransitionReconnectSucceeded() {
        stateMachine.start();
        stateMachine.streamReady();
        stateMachine.watchCreated();
        handler.clear();

        // reconnectSucceeded in WATCHING state is invalid
        stateMachine.reconnectSucceeded();
        assertThat(handler.events).containsExactly("onError");
        assertThat(handler.lastError).isInstanceOf(IllegalStateException.class);
        assertThat(handler.lastError.getMessage()).contains("reconnectSucceeded()").contains("WATCHING");
    }

    @Test
    void testEventsIgnoredWhenClosed() {
        stateMachine.start();
        stateMachine.close();
        handler.clear();

        // All these should be ignored when closed
        stateMachine.streamReady();
        stateMachine.watchCreated();
        stateMachine.streamEnded();
        stateMachine.streamError(new RuntimeException());
        stateMachine.reconnectSucceeded();
        stateMachine.reconnectFailed(new RuntimeException());

        assertThat(handler.events).isEmpty();
    }

    @Test
    void testStreamEndedFromConnecting() {
        stateMachine.start();
        handler.clear();

        // Stream can end before fully connected
        stateMachine.streamEnded();
        assertThat(handler.events).containsExactly("onStateChange", "onClose");
        assertThat(stateMachine.isClosed()).isTrue();
    }

    @Test
    void testStreamEndedFromSubscribing() {
        stateMachine.start();
        stateMachine.streamReady();
        handler.clear();

        stateMachine.streamEnded();
        assertThat(handler.events).containsExactly("onStateChange", "onClose");
        assertThat(stateMachine.isClosed()).isTrue();
    }

    /**
     * Test handler that records events for verification.
     */
    private static class TestHandler implements WatchStateMachine.Handler {
        final List<String> events = new ArrayList<>();
        volatile Throwable lastError;
        volatile WatchState lastOldState;
        volatile WatchState lastNewState;

        void clear() {
            events.clear();
            lastError = null;
            lastOldState = null;
            lastNewState = null;
        }

        @Override
        public void onConnect() {
            events.add("onConnect");
        }

        @Override
        public void onSubscribe() {
            events.add("onSubscribe");
        }

        @Override
        public void onReady() {
            events.add("onReady");
        }

        @Override
        public void onReconnect() {
            events.add("onReconnect");
        }

        @Override
        public void onClose() {
            events.add("onClose");
        }

        @Override
        public void onError(Throwable error) {
            events.add("onError");
            lastError = error;
        }

        @Override
        public void onStateChange(WatchState oldState, WatchState newState) {
            events.add("onStateChange");
            lastOldState = oldState;
            lastNewState = newState;
        }
    }
}
