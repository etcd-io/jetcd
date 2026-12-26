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

package io.etcd.jetcd;

import java.util.concurrent.CompletableFuture;

import io.etcd.jetcd.lock.LockResponse;
import io.etcd.jetcd.lock.UnlockResponse;
import io.etcd.jetcd.support.CloseableClient;

/**
 * Interface of Lock talking to etcd.
 */
public interface Lock extends CloseableClient {

    /**
     * Acquire a lock with the given name.
     *
     * <p>
     * Cancelling the returned future or letting it time out with {@code orTimeout} or
     * {@code completeOnTimeout} aborts the lock RPC. A timed
     * {@link CompletableFuture#get(long, java.util.concurrent.TimeUnit)} only limits the caller's wait.
     * If you stop waiting, cancel the original future. If acquisition already succeeded, release the lock.
     * Cleanup is best effort. Use a separate, explicit lease for each independent attempt so you
     * can revoke it if necessary without affecting another lock.
     *
     * @param  name
     *                 the identifier for the distributed shared lock to be acquired.
     * @param  leaseId
     *                 the ID of the lease that will be attached to ownership of the
     *                 lock. If the lease expires or is revoked and currently holds the
     *                 lock, the lock is automatically released. Calls to Lock with the
     *                 same lease will be treated as a single acquisition. Locking twice
     *                 with the same lease is a no-op.
     * @return         the lock response
     */
    CompletableFuture<LockResponse> lock(ByteSequence name, long leaseId);

    /**
     * Release the lock identified by the given key.
     *
     * @param  lockKey
     *                 key is the lock ownership key granted by Lock.
     * @return         the unlock response
     */
    CompletableFuture<UnlockResponse> unlock(ByteSequence lockKey);

}
