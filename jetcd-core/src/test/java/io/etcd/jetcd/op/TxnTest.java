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

package io.etcd.jetcd.op;

import org.junit.jupiter.api.Test;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.api.TxnRequest;
import io.etcd.jetcd.options.PutOption;

import static io.etcd.jetcd.impl.TestUtil.bytesOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TxnTest {

    private static final Cmp CMP = new Cmp(bytesOf("key"), Cmp.Op.GREATER, CmpTarget.value(bytesOf("value")));
    private static final Op OP = Op.put(bytesOf("key2"), bytesOf("value2"), PutOption.DEFAULT);

    @Test
    public void testNestedTxnSnapshotsInputArrays() {
        Cmp[] conditions = { CMP };
        Op[] success = { OP };
        Op fallback = Op.put(bytesOf("fallback"), bytesOf("value"), PutOption.DEFAULT);
        Op[] failure = { fallback };
        Op nested = Op.txn(conditions, success, failure);

        conditions[0] = new Cmp(bytesOf("other"), Cmp.Op.EQUAL, CmpTarget.version(1));
        success[0] = fallback;
        failure[0] = OP;

        TxnRequest request = nested.toRequestOp(ByteSequence.EMPTY).getRequestTxn();
        assertThat(request.getCompare(0).getKey().toStringUtf8()).isEqualTo("key");
        assertThat(request.getSuccess(0).getRequestPut().getKey().toStringUtf8()).isEqualTo("key2");
        assertThat(request.getFailure(0).getRequestPut().getKey().toStringUtf8()).isEqualTo("fallback");
    }

    @Test
    public void testNestedTxnAllowsOmittedBranches() {
        TxnRequest request = Op.txn(null, new Op[] { OP }, null).toRequestOp(ByteSequence.EMPTY).getRequestTxn();
        assertThat(request.getCompareCount()).isZero();
        assertThat(request.getSuccessCount()).isOne();
        assertThat(request.getFailureCount()).isZero();
    }

    @Test
    @SuppressWarnings("FutureReturnValueIgnored") // CompletableFuture is null
    public void testIfs() {
        TxnImpl.newTxn((t) -> null).If(CMP).If(CMP).commit();
    }

    @Test
    @SuppressWarnings("FutureReturnValueIgnored") // CompletableFuture is null
    public void testThens() {
        TxnImpl.newTxn((t) -> null).Then(OP).Then(OP).commit();
    }

    @Test
    @SuppressWarnings("FutureReturnValueIgnored") // CompletableFuture is null
    public void testElses() {
        TxnImpl.newTxn((t) -> null).Else(OP).Else(OP).commit();
    }

    @Test
    public void testIfAfterThen() {
        assertThatThrownBy(() -> TxnImpl.newTxn((t) -> null).Then(OP).If(CMP).commit().get())
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot call If after Then!");
    }

    @Test
    public void testIfAfterElse() {
        assertThatThrownBy(() -> TxnImpl.newTxn((t) -> null).Else(OP).If(CMP).commit().get())
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot call If after Else!");
    }

    @Test
    public void testThenAfterElse() {
        assertThatThrownBy(() -> TxnImpl.newTxn((t) -> null).Else(OP).Then(OP).commit().get())
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot call Then after Else!");
    }
}
