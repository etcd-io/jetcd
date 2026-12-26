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
import java.util.concurrent.TimeUnit;

import io.etcd.jetcd.kv.CompactResponse;
import io.etcd.jetcd.kv.DeleteResponse;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.PutResponse;
import io.etcd.jetcd.options.CompactOption;
import io.etcd.jetcd.options.DeleteOption;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.options.TxnOption;
import io.etcd.jetcd.support.CloseableClient;

/**
 * Interface of kv client talking to etcd.
 */
public interface KV extends CloseableClient {

    /**
     * put a key-value pair into etcd.
     *
     * @param  key   key in ByteSequence
     * @param  value value in ByteSequence
     * @return       PutResponse
     */
    CompletableFuture<PutResponse> put(ByteSequence key, ByteSequence value);

    /**
     * put a key-value pair into etcd with option.
     *
     * @param  key    key in ByteSequence
     * @param  value  value in ByteSequence
     * @param  option PutOption
     * @return        PutResponse
     */
    CompletableFuture<PutResponse> put(ByteSequence key, ByteSequence value, PutOption option);

    /**
     * Retrieve the value for the given key. Use a timed {@code CompletableFuture.get} to bound
     * the caller's wait or {@code orTimeout} to time out the future. For an RPC deadline, use
     * {@link #get(ByteSequence, GetOption, long, TimeUnit)}.
     *
     * @param  key key in ByteSequence
     * @return     GetResponse
     */
    CompletableFuture<GetResponse> get(ByteSequence key);

    /**
     * Retrieve keys with GetOption. See {@link #get(ByteSequence)} for timeout behavior.
     *
     * @param  key    key in ByteSequence
     * @param  option GetOption
     * @return        GetResponse
     */
    CompletableFuture<GetResponse> get(ByteSequence key, GetOption option);

    /**
     * Retrieve keys with one deadline for authentication, retries and the range RPC.
     * Expiry cancels the outstanding read and fails the future with
     * {@link io.etcd.jetcd.common.exception.ErrorCode#DEADLINE_EXCEEDED}.
     *
     * @param  key     key in ByteSequence
     * @param  option  range options, or {@link GetOption#DEFAULT} for a single key
     * @param  timeout total time allowed, with nonpositive values expiring immediately
     * @param  unit    timeout unit
     * @return         the read result
     */
    CompletableFuture<GetResponse> get(ByteSequence key, GetOption option, long timeout, TimeUnit unit);

    /**
     * delete a key.
     *
     * @param  key key in ByteSequence
     * @return     DeleteResponse
     */
    CompletableFuture<DeleteResponse> delete(ByteSequence key);

    /**
     * delete a key or range with option.
     *
     * @param  key    key in ByteSequence
     * @param  option DeleteOption
     * @return        DeleteResponse
     */
    CompletableFuture<DeleteResponse> delete(ByteSequence key, DeleteOption option);

    /**
     * compact etcd KV history before the given rev.
     *
     * <p>
     * All superseded keys with a revision less than the compaction revision will be removed.
     *
     * @param  rev the revision to compact.
     * @return     CompactResponse
     */
    CompletableFuture<CompactResponse> compact(long rev);

    /**
     * compact etcd KV history before the given rev with option.
     *
     * <p>
     * All superseded keys with a revision less than the compaction revision will be removed.
     *
     * @param  rev    etcd revision
     * @param  option CompactOption
     * @return        CompactResponse
     */
    CompletableFuture<CompactResponse> compact(long rev, CompactOption option);

    /**
     * creates a transaction.
     *
     * @return a Txn
     */
    Txn txn();

    /**
     * creates a transaction.
     *
     * @param  option TxnOption
     * @return        a Txn
     */
    Txn txn(TxnOption option);
}
