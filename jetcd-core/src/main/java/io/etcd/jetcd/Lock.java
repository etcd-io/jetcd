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

import io.etcd.jetcd.common.exception.LockAlreadyHeldException;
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
     * Try to acquire a lock with the given name without waiting for it to become available.
     *
     * <p>
     * This uses the same keys as {@link #lock}. A lock acquired here can be released with {@link #unlock}
     * and excludes locks acquired with either method.
     *
     * <p>
     * If the lock is free, or already held by {@code leaseId}, the returned future completes with the lock
     * response. If another lease holds the lock, the future completes exceptionally with a
     * {@link LockAlreadyHeldException}. Existing waiters retain their place in the queue.
     *
     * <p>
     * Cancelling the returned future or letting it time out with {@code orTimeout} or {@code completeOnTimeout}
     * skips any attempt still queued for dispatch. If a late reply confirms a new acquisition, jetcd tries
     * to remove the unchanged key. A timed {@code get} only limits the caller's wait.
     *
     * <p>
     * Use a separate positive lease ID for each independent attempt. Keep it alive with
     * {@link io.etcd.jetcd.Lease#keepAlive(long, io.grpc.stub.StreamObserver)}. If a reply is lost or cleanup
     * fails, expiry or revocation of the lease still releases the lock.
     *
     * @param  name
     *                 the identifier for the distributed shared lock to be acquired.
     * @param  leaseId
     *                 the ID of the lease that owns the lock if it is acquired.
     * @return         the lock response, or a future failing with {@link LockAlreadyHeldException}
     */
    default CompletableFuture<LockResponse> tryLock(ByteSequence name, long leaseId) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Non-blocking lock is not supported"));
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
