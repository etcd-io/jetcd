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

package io.etcd.jetcd.launcher.test;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.etcd.jetcd.launcher.Etcd;
import io.etcd.jetcd.launcher.EtcdCluster;
import io.etcd.jetcd.launcher.EtcdContainer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EtcdClusterStartTest {

    @Test
    public void testStandaloneContainerWithoutMountByDefault() {
        String image = System.getenv().getOrDefault("ETCD_IMAGE", Etcd.CONTAINER_IMAGE);
        try (EtcdContainer container = new EtcdContainer(image, "etcd0", List.of())) {
            container.start();
            assertFalse(container.hasDataDirectoryMounted(), "Data directory was mounted");
        }
    }

    @Test
    public void testStartEtcdWithoutMountByDefault() {
        try (EtcdCluster etcd = Etcd.builder().withClusterName(getClass().getSimpleName()).build()) {
            etcd.start();

            var containers = etcd.containers();
            assertFalse(containers.isEmpty(), "Expected the etcd container to start");
            containers.forEach(container -> assertFalse(container.hasDataDirectoryMounted(), "Data directory was mounted"));
        }
    }

    @Test
    public void testStartEtcdWithAdditionalArguments() throws Exception {
        try (EtcdCluster etcd = Etcd.builder().withClusterName(getClass().getSimpleName())
            .withAdditionalArgs("--max-txn-ops", "1024").build()) {
            etcd.start();
        }
    }

    @Test
    public void testContainerShouldMountDirectory() {
        try (EtcdCluster etcd = Etcd.builder().withClusterName(getClass().getSimpleName()).withMountedDataDirectory(true)
            .build()) {
            etcd.start();

            var containers = etcd.containers();

            containers.forEach(container -> assertTrue(container.hasDataDirectoryMounted(), "Data directory was not mounted"));
        }
    }

    @Test
    public void testContainerShouldNotMountDirectory() {
        try (EtcdCluster etcd = Etcd.builder().withClusterName(getClass().getSimpleName()).withMountedDataDirectory(false)
            .build()) {
            etcd.start();

            var containers = etcd.containers();

            containers.forEach(container -> assertFalse(container.hasDataDirectoryMounted(), "Data directory was mounted"));
        }
    }

}
