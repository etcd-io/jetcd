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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.etcd.jetcd.Auth;
import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.ClientBuilder;
import io.etcd.jetcd.auth.AuthDisableResponse;
import io.etcd.jetcd.kv.PutResponse;
import io.etcd.jetcd.launcher.Etcd;
import io.etcd.jetcd.test.EtcdClusterExtension;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.vertx.core.Vertx;

import static io.etcd.jetcd.impl.TestUtil.bytesOf;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class ClientConnectionManagerTest {

    private final static String ROOT_STRING = "root";
    private final static ByteSequence ROOT = bytesOf(ROOT_STRING);
    private final static ByteSequence ROOT_PASS = bytesOf("123");

    @RegisterExtension
    public static final EtcdClusterExtension cluster = EtcdClusterExtension.builder()
        .withNodes(1)
        .build();

    @Test
    public void testEndpoints() throws InterruptedException, ExecutionException, TimeoutException {
        try (Client client = Client.builder().endpoints(cluster.clientEndpoints()).build()) {
            client.getKVClient().put(bytesOf("sample_key"), bytesOf("sample_key")).get(15, TimeUnit.SECONDS);
        }
    }

    @Test
    public void closingOneClientKeepsSharedVertxAvailable() throws Exception {
        Vertx vertx = Vertx.vertx();
        try {
            ClientBuilder builder = TestUtil.client(cluster).vertx(vertx);
            try (Client otherClient = builder.build()) {
                ByteSequence key = TestUtil.randomByteSequence();
                ByteSequence value = bytesOf("shared-vertx");
                try (Client client = builder.build()) {
                    client.getKVClient().put(key, value).get(5, TimeUnit.SECONDS);
                }

                CompletableFuture<Void> task = new CompletableFuture<>();
                vertx.runOnContext(ignored -> task.complete(null));
                task.get(5, TimeUnit.SECONDS);
                assertThat(otherClient.getKVClient().get(key).get(5, TimeUnit.SECONDS).getKvs())
                    .singleElement().satisfies(kv -> assertThat(kv.getValue()).isEqualTo(value));
            }
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Disabled("Need to add a DNS server")
    @Test
    public void testEndpointsWithDns() throws InterruptedException, ExecutionException, TimeoutException {
        final int port = cluster.cluster().containers().get(0).getMappedPort(Etcd.ETCD_CLIENT_PORT);

        try (Client client = Client.builder().target("dns:///etcd0:" + port).build()) {
            client.getKVClient().put(bytesOf("sample_key"), bytesOf("sample_key")).get(15, TimeUnit.SECONDS);
        }
    }

    @Test
    public void testHeaders() throws InterruptedException, ExecutionException {
        final CountDownLatch latch = new CountDownLatch(1);

        final ClientBuilder builder = TestUtil.client(cluster)
            .header("MyHeader1", "MyHeaderVal1")
            .header("MyHeader2", "MyHeaderVal2")
            .interceptor(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                    CallOptions callOptions, Channel next) {
                    return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                        next.newCall(method, callOptions)) {
                        @Override
                        public void start(Listener<RespT> responseListener, Metadata headers) {
                            super.start(responseListener, headers);
                            assertThat(headers.get(Metadata.Key.of("MyHeader1", Metadata.ASCII_STRING_MARSHALLER)))
                                .isEqualTo("MyHeaderVal1");
                            assertThat(headers.get(Metadata.Key.of("MyHeader2", Metadata.ASCII_STRING_MARSHALLER)))
                                .isEqualTo("MyHeaderVal2");

                            latch.countDown();
                        }
                    };
                }
            });

        try (Client client = builder.build()) {
            CompletableFuture<PutResponse> future = client.getKVClient().put(bytesOf("sample_key"), bytesOf("sample_key"));
            latch.await(1, TimeUnit.MINUTES);
            future.get();
        }
    }

    @Test
    public void testAuthHeaders() throws InterruptedException, ExecutionException {
        final CountDownLatch latch = new CountDownLatch(1);
        Auth authClient = TestUtil.client(cluster).build().getAuthClient();
        authClient.userAdd(ROOT, ROOT_PASS).get();
        ByteSequence role = bytesOf("root");
        authClient.userGrantRole(ROOT, role).get();
        authClient.authEnable().get();

        final ClientBuilder builder = TestUtil.client(cluster)
            .authHeader("MyAuthHeader", "MyAuthHeaderVal").header("MyHeader2", "MyHeaderVal2")
            .user(ROOT).password(ROOT_PASS);
        assertThat(builder.authHeaders().get(Metadata.Key.of("MyAuthHeader", Metadata.ASCII_STRING_MARSHALLER)))
            .isEqualTo("MyAuthHeaderVal");
        try (Client client = builder.build()) {
            CompletableFuture<AuthDisableResponse> future = client.getAuthClient().authDisable();
            latch.await(10, TimeUnit.SECONDS);
            future.get();
        }
        authClient.userRevokeRole(ROOT, role).get();
        authClient.userDelete(ROOT).get();
    }
}
