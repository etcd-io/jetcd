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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.test.EtcdClusterExtension;

import static io.etcd.jetcd.impl.TestUtil.bytesOf;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class WaiterCleanupTest {
    @RegisterExtension
    static final EtcdClusterExtension cluster = EtcdClusterExtension.builder().withNodes(1).build();

    private static final ByteSequence NAME = bytesOf("queue");
    private static final ByteSequence VALUE = bytesOf("waiter");
    private Client client;
    private KV kv;
    private KeyValue owner;
    private KeyValue waiter;

    @BeforeEach
    void setUp() throws Exception {
        client = TestUtil.client(cluster).namespace(TestUtil.randomByteSequence()).build();
        kv = client.getKVClient();
        owner = enqueue(bytesOf("owner"));
        waiter = enqueue(VALUE);
    }

    private KeyValue enqueue(ByteSequence value) throws Exception {
        long lease = client.getLeaseClient().grant(60).get().getID();
        ByteSequence key = NAME.concat(bytesOf("/" + Long.toHexString(lease)));
        kv.put(key, value, PutOption.builder().withLeaseId(lease).build()).get();
        return kv.get(key).get().getKvs().get(0);
    }

    @AfterEach
    void tearDown() throws Exception {
        try (Client current = client) {
            if (waiter != null) {
                current.getLeaseClient().revoke(waiter.getLease()).get();
            }
            if (owner != null) {
                current.getLeaseClient().revoke(owner.getLease()).get();
            }
        }
    }

    @Test
    void removesOnlyTheWaiterAndKeepsItsLease() throws Exception {
        ByteSequence other = bytesOf("other");
        kv.put(other, VALUE, PutOption.builder().withLeaseId(waiter.getLease()).build()).get();
        assertThat(WaiterCleanup.removeIfQueued(kv, NAME, waiter.getLease(), VALUE).get()).isTrue();
        assertThat(kv.get(waiter.getKey()).get().getCount()).isZero();
        assertThat(kv.get(owner.getKey()).get().getCount()).isOne();
        assertThat(kv.get(other).get().getCount()).isOne();
    }

    @Test
    void preservesExistingOwnerAndUnrelatedValues() throws Exception {
        assertThat(WaiterCleanup.removeIfQueued(kv, NAME, owner.getLease(), owner.getValue()).get()).isFalse();
        assertThat(WaiterCleanup.removeIfQueued(kv, NAME, waiter.getLease(), bytesOf("other")).get()).isFalse();
        assertThat(kv.get(owner.getKey()).get().getCount()).isOne();
        assertThat(kv.get(waiter.getKey()).get().getCount()).isOne();
    }

    @Test
    void preservesKeyAttachedToAnotherLease() throws Exception {
        kv.delete(waiter.getKey()).get();
        kv.put(waiter.getKey(), VALUE, PutOption.builder().withLeaseId(owner.getLease()).build()).get();
        assertThat(WaiterCleanup.removeIfQueued(kv, NAME, waiter.getLease(), VALUE).get()).isFalse();
        assertThat(kv.get(waiter.getKey()).get().getCount()).isOne();
    }

    @Test
    void preservesModifiedWaiterEvenIfTheValueMatches() throws Exception {
        kv.put(waiter.getKey(), VALUE, PutOption.builder().withLeaseId(waiter.getLease()).build()).get();
        assertThat(WaiterCleanup.removeIfQueued(kv, NAME, waiter.getLease(), VALUE).get()).isFalse();
        assertThat(kv.get(waiter.getKey()).get().getCount()).isOne();
    }

    @Test
    void preservesWaiterPromotedAfterTheRead() throws Exception {
        kv.delete(owner.getKey()).get();
        assertThat(WaiterCleanup.removeIfUnchanged(kv, owner, waiter).get()).isFalse();
        assertThat(kv.get(waiter.getKey()).get().getCount()).isOne();
    }

    @Test
    void preservesWaiterRecreatedAfterTheRead() throws Exception {
        kv.delete(waiter.getKey()).get();
        kv.put(waiter.getKey(), VALUE, PutOption.builder().withLeaseId(waiter.getLease()).build()).get();
        assertThat(WaiterCleanup.removeIfUnchanged(kv, owner, waiter).get()).isFalse();
        assertThat(kv.get(waiter.getKey()).get().getCount()).isOne();
    }
}
