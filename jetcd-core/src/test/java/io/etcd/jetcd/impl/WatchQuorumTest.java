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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.etcd.jetcd.Client;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.test.EtcdClusterExtension;
import io.etcd.jetcd.watch.WatchEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("watch")
@Timeout(60)
class WatchQuorumTest {
    @RegisterExtension
    static final EtcdClusterExtension CLUSTER = EtcdClusterExtension.builder().withNodes(3).withMountDirectory(false).build();

    @Test
    void resumesOnTheIsolatedMemberAfterQuorumReturns() throws Exception {
        var members = CLUSTER.cluster().containers();
        var docker = members.getFirst().getDockerClient();
        var second = members.get(1).getContainerId();
        var third = members.get(2).getContainerId();
        var key = TestUtil.randomByteSequence();
        var events = new LinkedBlockingQueue<WatchEvent>();
        var lostLeader = new CompletableFuture<Throwable>();
        var option = WatchOption.builder().withRequireLeader(true).build();
        try (Client client = Client.builder(CLUSTER.clientEndpoints().getFirst()).build();
            var watcher = client.getWatchClient().watchAsync(key, option,
                Watch.listener(response -> events.addAll(response.getEvents()), lostLeader::complete))
                .get(10, TimeUnit.SECONDS)) {
            // Leave the watched member running, but deprive it of a majority.
            docker.pauseContainerCmd(second).exec();
            try {
                docker.pauseContainerCmd(third).exec();
                try {
                    assertThat(lostLeader.get(15, TimeUnit.SECONDS)).isNotNull();
                } finally {
                    docker.unpauseContainerCmd(third).exec();
                }
            } finally {
                docker.unpauseContainerCmd(second).exec();
            }
            var value = TestUtil.randomByteSequence();
            try (Client writer = TestUtil.client(CLUSTER).retryMaxAttempts(5).build()) {
                writer.getKVClient().put(key, value, PutOption.builder().withAutoRetry().build())
                    .get(15, TimeUnit.SECONDS);
            }
            var event = events.poll(15, TimeUnit.SECONDS);
            assertThat(event).isNotNull();
            assertThat(event.keyValue().getValue()).isEqualTo(value);
            assertThat(watcher.isClosed()).isFalse();
        }
    }
}
