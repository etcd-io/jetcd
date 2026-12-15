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

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.ClientBuilder;
import io.grpc.netty.NettyChannelBuilder;

import static io.etcd.jetcd.impl.TestUtil.bytesOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ClientBuilderTest {

    static Stream<Arguments> namespaceProvider() {
        return Stream.of(
            // namespace setting, expected namespace
            Arguments.of(ByteSequence.EMPTY, ByteSequence.EMPTY),
            Arguments.of(bytesOf("/namespace1/"), bytesOf("/namespace1/")),
            Arguments.of(bytesOf("namespace2/"), bytesOf("namespace2/")));
    }

    static Stream<Arguments> endpointsProvider() {
        return Stream.of(
            Arguments.of(new String[] { "http://127.0.0.1:2379" }, "/127.0.0.1:2379"),
            Arguments.of(new String[] { "http://[2001:db8::1]:2379" }, "/[2001:db8::1]:2379"),
            Arguments.of(new String[] { "http://[2001:db8::1]:2379", "http://[2001:db8::2]:2380" },
                "/[2001:db8::1]:2379,[2001:db8::2]:2380"),
            Arguments.of(new String[] { "http://[::1]", "http://127.0.0.1:2379" }, "/[::1],127.0.0.1:2379"),
            Arguments.of(new String[] { "http://[::1]:2379", "http://[::1]:2379" }, "/[::1]:2379"));
    }

    @ParameterizedTest
    @MethodSource("endpointsProvider")
    public void testEndPoints_TargetUri(String[] endpoints, String expectedPath) {
        final ClientBuilder builder = Client.builder().endpoints(endpoints);
        assertThat(URI.create(builder.target()).getPath()).isEqualTo(expectedPath);

        try (Client client = builder.build()) {
            assertThat(client.getKVClient()).isNotNull();
        }
    }

    @Test
    public void testConnectTimeoutRejectsInvalidDurations() {
        ClientBuilder builder = Client.builder().connectTimeout(Duration.ofSeconds(1));
        assertThatThrownBy(() -> builder.connectTimeout(Duration.ofMillis(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.connectTimeout(Duration.ofNanos(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.connectTimeout(Duration.ofMillis(Integer.MAX_VALUE + 1L)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> builder.connectTimeout(Duration.ofSeconds(Long.MAX_VALUE)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(builder.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    public void testConnectTimeoutBoundsAndReset() {
        ClientBuilder builder = Client.builder();
        Duration max = Duration.ofMillis(Integer.MAX_VALUE);
        assertThat(builder.connectTimeout(max).connectTimeout()).isEqualTo(max);
        Duration fractional = max.plusNanos(1);
        assertThat(builder.connectTimeout(fractional).connectTimeout()).isEqualTo(fractional);
        assertThat(builder.connectTimeout(Duration.ZERO).connectTimeout()).isEqualTo(Duration.ZERO);
        assertThat(builder.connectTimeout(null).connectTimeout()).isNull();
    }

    @Test
    public void testEndPoints_WithAuthority() {
        final ClientBuilder builder = Client.builder().authority("etcd.example.org").endpoints("http://[::1]:2379");
        final URI target = URI.create(builder.target());
        assertThat(target.getAuthority()).isEqualTo("etcd.example.org");
        assertThat(target.getPath()).isEqualTo("/[::1]:2379");

        try (Client client = builder.build()) {
            assertThat(client.getKVClient()).isNotNull();
        }
    }

    @Test
    public void testEndPoints_Null() {
        assertThatThrownBy(() -> Client.builder().endpoints((URI) null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    public void testVertx_Null() {
        assertThatThrownBy(() -> Client.builder().vertx(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testEndPoints_Verify_Empty() {
        assertThatThrownBy(() -> Client.builder().endpoints(new URI(""))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testEndPoints_Verify_SomeEmpty() {
        assertThatThrownBy(() -> Client.builder().endpoints(new URI("http://127.0.0.1:2379"), new URI("")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testBuild_WithoutEndpoints() {
        assertThatThrownBy(() -> Client.builder().build()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    public void testMaxInboundMessageSize() throws URISyntaxException {
        final int value = 1024 + new Random().nextInt(10);
        final ClientBuilder builder = Client.builder().endpoints(new URI("http://127.0.0.1:2379")).maxInboundMessageSize(value);
        final NettyChannelBuilder channelBuilder = (NettyChannelBuilder) new ClientConnectionManager(builder)
            .defaultChannelBuilder();

        assertThat(channelBuilder).hasFieldOrPropertyWithValue("maxInboundMessageSize", value);
    }

    @Test
    public void testDefaultNamespace() throws URISyntaxException {
        // test default namespace setting
        final ClientBuilder builder = Client.builder().endpoints(new URI("http://127.0.0.1:2379"));
        final ClientConnectionManager connectionManager = new ClientConnectionManager(builder);
        assertThat(connectionManager.getNamespace()).isEqualTo(ByteSequence.EMPTY);
    }

    @ParameterizedTest
    @MethodSource("namespaceProvider")
    public void testNamespace(ByteSequence namespaceSetting, ByteSequence expectedNamespace) throws URISyntaxException {
        final ClientBuilder builder = Client.builder().endpoints(new URI("http://127.0.0.1:2379")).namespace(namespaceSetting);
        final ClientConnectionManager connectionManager = new ClientConnectionManager(builder);
        assertThat(connectionManager.getNamespace()).isEqualTo(expectedNamespace);
    }

}
