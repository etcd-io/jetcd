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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.Watch.Watcher;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.test.EtcdClusterExtension;
import io.etcd.jetcd.watch.WatchEvent.EventType;
import io.etcd.jetcd.watch.WatchResponse;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(value = 180, unit = TimeUnit.SECONDS)
public class WatchResumeTest {

    @RegisterExtension
    public static final EtcdClusterExtension cluster = EtcdClusterExtension.builder()
        .withNodes(3)
        // A resumed watch needs the same revision history after the containers are recreated.
        .withMountDirectory(true)
        .build();

    @ParameterizedTest
    @ValueSource(ints = { 0, 10, 30, 50, 60 })
    public void testWatchOnPut(int delaySec) throws Exception {
        try (Client client = TestUtil.client(cluster).build()) {
            assertWatchResumes(client.getWatchClient(), client.getKVClient(), TestUtil.randomByteSequence(), 0,
                () -> cluster.restart(delaySec, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "test-namespace/" })
    public void testWatchFutureRevisionIsNotOverwrittenOnCreation(String namespace) throws Exception {
        var endpoint = cluster.clientEndpoints().get(0);
        ByteSequence prefix = TestUtil.bytesOf(namespace);
        // Drop only the watch connection. The writer and etcd's revision history stay available.
        try (TcpProxy proxy = new TcpProxy(endpoint.getHost(), endpoint.getPort());
            Client writer = TestUtil.client(cluster).namespace(prefix).build();
            Client reader = Client.builder().endpoints(proxy.endpoint()).namespace(prefix).build()) {
            proxy.startForwarding();
            ByteSequence key = TestUtil.randomByteSequence();
            KV kv = writer.getKVClient();
            long revision = kv.put(key, TestUtil.randomByteSequence()).get().getHeader().getRevision();
            assertWatchResumes(reader.getWatchClient(), kv, key, revision + 1, proxy::disconnect);
        }
    }

    private static void assertWatchResumes(Watch watch, KV kv, ByteSequence key, long startRevision, Runnable disconnect)
        throws Exception {
        CountDownLatch created = new CountDownLatch(1);
        CompletableFuture<WatchResponse> firstUpdate = new CompletableFuture<>();
        WatchOption option = WatchOption.builder().withRevision(startRevision).withCreateNotify(true).build();
        try (Watcher watcher = watch.watch(key, option, response -> {
            if (response.isCreatedNotify()) {
                created.countDown();
            } else {
                firstUpdate.complete(response);
            }
        })) {
            assertThat(created.await(10, TimeUnit.SECONDS)).as("watch creation before disconnect").isTrue();
            disconnect.run();

            ByteSequence value = TestUtil.randomByteSequence();
            long revision = kv.put(key, value).get().getHeader().getRevision();
            assertThat(revision).isGreaterThanOrEqualTo(startRevision);

            // A replay of the old value must not be masked by the subsequent PUT.
            assertThat(firstUpdate.get(30, TimeUnit.SECONDS).getEvents()).singleElement().satisfies(event -> {
                assertThat(event.getEventType()).isEqualTo(EventType.PUT);
                assertThat(event.getKeyValue().getKey()).isEqualTo(key);
                assertThat(event.getKeyValue().getValue()).isEqualTo(value);
                assertThat(event.getKeyValue().getModRevision()).isEqualTo(revision);
            });
        }
    }
}
