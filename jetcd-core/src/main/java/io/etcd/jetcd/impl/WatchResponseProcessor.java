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

import io.etcd.jetcd.common.exception.ErrorCode;
import io.etcd.jetcd.common.exception.EtcdException;
import io.etcd.jetcd.common.exception.EtcdExceptionFactory;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.support.Errors;
import io.etcd.jetcd.watch.WatchResponse;

/**
 * Processes etcd WatchResponse messages and classifies them into result types.
 * This class contains pure logic for response classification, separate from
 * the stateful WatchConnection that handles the actual actions.
 */
final class WatchResponseProcessor {

    /**
     * Result of processing a WatchResponse.
     */
    sealed interface Result {

        /**
         * Watch was created successfully.
         */
        record Created(long revision, boolean shouldNotify) implements Result {
        }

        /**
         * Watch was canceled - includes error details.
         */
        record Canceled(EtcdException error) implements Result {
        }

        /**
         * Progress notification.
         */
        record Progress(long revision) implements Result {
        }

        /**
         * Events received.
         */
        record Events(long newRevision) implements Result {
        }

        /**
         * Response was not recognized or should be ignored.
         */
        record Ignored() implements Result {
        }
    }

    private final boolean createdNotify;
    private final boolean progressNotify;

    WatchResponseProcessor(WatchOption option) {
        this.createdNotify = option.createdNotify();
        this.progressNotify = option.progressNotify();
    }

    /**
     * Process a WatchResponse and return the classification result.
     *
     * @param  response the response to process
     * @return          the processing result
     */
    Result process(io.etcd.jetcd.api.WatchResponse response) {
        if (response.getCanceled()) {
            return new Result.Canceled(cancellationError(response));
        }

        if (response.getCreated()) {
            if (response.getWatchId() == -1) {
                return new Result.Canceled(
                    EtcdExceptionFactory.newEtcdException(ErrorCode.INTERNAL, "etcd server failed to create watch id"));
            }

            return new Result.Created(response.getHeader().getRevision(), createdNotify);
        }

        int count = response.getEventsCount();
        if (count > 0) {
            long revision = response.getEvents(count - 1).getKv().getModRevision();
            return new Result.Events(revision + 1);
        }

        if (progressNotify || WatchResponse.isProgressNotify(response)) {
            return new Result.Progress(response.getHeader().getRevision());
        }

        return new Result.Ignored();
    }

    private static EtcdException cancellationError(io.etcd.jetcd.api.WatchResponse response) {
        if (response.getCompactRevision() != 0) {
            return EtcdExceptionFactory.newCompactedException(response.getCompactRevision());
        }

        String reason = response.getCancelReason();
        if (response.getCreated() && Errors.isPermissionDenied(reason)) {
            return EtcdExceptionFactory.newEtcdException(ErrorCode.PERMISSION_DENIED, reason);
        }
        if (response.getCreated() && Errors.isInvalidAuthToken(reason)) {
            return EtcdExceptionFactory.newEtcdException(ErrorCode.UNAUTHENTICATED, reason);
        }
        if (reason.isEmpty()) {
            return EtcdExceptionFactory.newEtcdException(ErrorCode.OUT_OF_RANGE,
                "etcdserver: mvcc: required revision is a future revision");
        }

        return EtcdExceptionFactory.newEtcdException(ErrorCode.FAILED_PRECONDITION, reason);
    }
}
