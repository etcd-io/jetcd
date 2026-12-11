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

package io.etcd.jetcd.common.exception;

/**
 * Thrown when a non-blocking lock attempt fails because the lock is held by another lease.
 */
public class LockAlreadyHeldException extends EtcdException {

    /**
     * Creates an exception for a lock held by another lease.
     *
     * @param reason the reason the attempt failed
     */
    public LockAlreadyHeldException(String reason) {
        super(ErrorCode.FAILED_PRECONDITION, reason, null);
    }
}
