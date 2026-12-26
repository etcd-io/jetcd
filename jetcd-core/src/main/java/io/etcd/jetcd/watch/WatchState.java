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

package io.etcd.jetcd.watch;

/**
 * Connection lifecycle of a watcher.
 */
public enum WatchState {
    /** Opening the gRPC stream. */
    CONNECTING,
    /** Waiting for etcd to confirm the subscription. */
    SUBSCRIBING,
    /** The watch is active and receiving events. */
    WATCHING,
    /** Waiting to retry after a stream failure. */
    RECONNECTING,
    /** Terminal state. The watcher will receive no further events. */
    CLOSED
}
