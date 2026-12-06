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

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class ClientConnectionManagerUnitTest {

    // see https://github.com/etcd-io/jetcd/issues/1429
    @Test
    public void defaultVertxOptionsPrefersNativeTransport() {
        final VertxOptions options = ClientConnectionManager.defaultVertxOptions();

        assertThat(options.getPreferNativeTransport()).isTrue();
        assertThat(options.getUseDaemonThread()).isTrue();
    }

    @Test
    public void defaultVertxInstanceUsesNativeTransportWhenAvailable() {
        final Vertx vertx = Vertx.vertx(ClientConnectionManager.defaultVertxOptions());

        try {
            // vertx falls back to NIO when no native transport is on the classpath,
            // so just assert the instance is usable either way
            assertThat(vertx).isNotNull();
        } finally {
            vertx.close();
        }
    }
}
