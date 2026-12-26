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

import io.etcd.jetcd.watch.WatchState;

/**
 * The owning Vert.x context serializes watch state transitions.
 */
final class WatchStateMachine {

    /**
     * Handler for state transition callbacks.
     * All callbacks run on the caller's owning Vert.x context.
     */
    interface Handler {
        /**
         * Called when connection should be initiated.
         */
        void onConnect();

        /**
         * Called when stream is ready and watch should be subscribed.
         */
        void onSubscribe();

        /**
         * Called when watch is confirmed and ready to receive events.
         */
        void onReady();

        /**
         * Called when reconnection should be attempted.
         */
        void onReconnect();

        /**
         * Called when watcher should be cleaned up.
         */
        void onClose();

        /**
         * Called when an error should be reported to the listener.
         */
        void onError(Throwable error);

        /**
         * Called when the state changes.
         */
        void onStateChange(WatchState oldState, WatchState newState);
    }

    private final Handler handler;
    private volatile WatchState state = WatchState.CONNECTING;

    WatchStateMachine(Handler handler) {
        this.handler = handler;
    }

    private void transitionTo(WatchState next) {
        WatchState previous = state;
        state = next;
        handler.onStateChange(previous, next);
    }

    /**
     * Starts the state machine by initiating connection.
     */
    void start() {
        if (state == WatchState.CONNECTING) {
            handler.onConnect();
        } else {
            handler.onError(new IllegalStateException("start() called in state: " + state));
        }
    }

    /**
     * Called when the gRPC stream is ready for writing.
     */
    void streamReady() {
        if (state == WatchState.CONNECTING) {
            transitionTo(WatchState.SUBSCRIBING);
            handler.onSubscribe();
        } else if (!isClosed()) {
            handler.onError(new IllegalStateException("streamReady() called in state: " + state));
        }
    }

    /**
     * Called when the watch is created/confirmed by the server.
     */
    void watchCreated() {
        if (state == WatchState.SUBSCRIBING) {
            transitionTo(WatchState.WATCHING);
            handler.onReady();
        } else if (!isClosed()) {
            handler.onError(new IllegalStateException("watchCreated() called in state: " + state));
        }
    }

    /**
     * Called when the watch is canceled by the server.
     */
    void watchCanceled(Throwable error) {
        if (!isClosed()) {
            transitionTo(WatchState.CLOSED);
            handler.onError(error);
            handler.onClose();
        }
    }

    /**
     * Called when the stream ends normally.
     */
    void streamEnded() {
        close();
    }

    /**
     * Called when the stream encounters an error.
     */
    void streamError(Throwable error) {
        if (isClosed() || state == WatchState.RECONNECTING) {
            return;
        }
        handler.onError(error);
        transitionTo(WatchState.RECONNECTING);
        handler.onReconnect();
    }

    /**
     * Called when reconnection succeeds - restarts the connection flow.
     */
    void reconnectSucceeded() {
        if (state == WatchState.RECONNECTING) {
            transitionTo(WatchState.CONNECTING);
            handler.onConnect();
        } else if (!isClosed()) {
            handler.onError(new IllegalStateException("reconnectSucceeded() called in state: " + state));
        }
    }

    /**
     * Called when reconnection fails after max retries.
     */
    void reconnectFailed(Throwable error) {
        if (state == WatchState.RECONNECTING) {
            transitionTo(WatchState.CLOSED);
            handler.onError(error);
            handler.onClose();
        } else if (!isClosed()) {
            handler.onError(new IllegalStateException("reconnectFailed() called in state: " + state));
        }
    }

    /**
     * Called to close the watcher.
     */
    void close() {
        if (!isClosed()) {
            transitionTo(WatchState.CLOSED);
            handler.onClose();
        }
    }

    /**
     * Returns the current state.
     */
    WatchState currentState() {
        return state;
    }

    /**
     * Returns true if the watcher is closed.
     */
    boolean isClosed() {
        return state == WatchState.CLOSED;
    }

    /**
     * Returns true if the watcher is actively watching.
     */
    boolean isWatching() {
        return state == WatchState.WATCHING;
    }
}
