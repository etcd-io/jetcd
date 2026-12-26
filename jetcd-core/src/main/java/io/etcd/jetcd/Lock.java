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
     * Cancelling the returned future requests cancellation of a pending acquisition.
     * If a successful response arrives after cancellation, jetcd attempts to unlock.
     * If no response reaches the client, lease expiry still bounds ownership.
     *
     * @param  name
     *                 the identifier for the distributed shared lock to be acquired.
     * @param  leaseId
     *                 the ID of the lease that will be attached to ownership of the
     *                 lock. If the lease expires or is revoked and currently holds the
     *                 lock, the lock is automatically released. Calls to Lock with the
     *                 same lease will be treated as a single acquistion; locking twice
     *                 with the same lease is a no-op.
     * @return         the lock response
     */
    CompletableFuture<LockResponse> lock(ByteSequence name, long leaseId);

    /**
     * Acquire a free lock or return the existing lock for this lease without joining the queue.
     * The caller must keep the positive lease ID alive. Release the key with {@link #unlock}.
     * Contention fails the future with {@link io.etcd.jetcd.common.exception.LockAlreadyHeldException}.
     * If cancellation or a future timeout wins the race with a new grant, jetcd tries to remove
     * only the unchanged key created by that attempt. A lost reply or failed cleanup leaves the
     * lock in place until the lease expires or is revoked.
     *
     * @param  name    lock name
     * @param  leaseId caller's lease
     * @return         the acquired lock
     */
    default CompletableFuture<LockResponse> tryLock(ByteSequence name, long leaseId) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("tryLock"));
    }

    /**
     * Release the lock identified by the given key.
     *
     * @param  lockKey
     *                 key is the lock ownership key granted by Lock.
     * @return         the unlock response
     */
    CompletableFuture<UnlockResponse> unlock(ByteSequence lockKey);

}
