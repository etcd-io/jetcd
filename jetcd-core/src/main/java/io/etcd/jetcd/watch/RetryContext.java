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
 * A watch reconnection attempt.
 *
 * @param attemptCount current retry number, starting at one
 * @param maxAttempts  configured retry limit, or -1 for unlimited retries
 * @param cause        failure that triggered this retry
 */
public record RetryContext(int attemptCount, int maxAttempts, Throwable cause) {

    /**
     * Checks whether this retry reaches the configured limit.
     *
     * @return true for the last retry, always false for unlimited retries
     */
    public boolean isLastAttempt() {
        return maxAttempts >= 0 && attemptCount >= maxAttempts;
    }
}
