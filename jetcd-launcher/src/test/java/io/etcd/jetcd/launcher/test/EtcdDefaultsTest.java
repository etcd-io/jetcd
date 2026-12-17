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

import java.lang.reflect.Field;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.etcd.jetcd.launcher.Etcd;
import io.etcd.jetcd.launcher.EtcdClusterImpl;
import io.etcd.jetcd.launcher.EtcdContainer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EtcdDefaultsTest {

    @Test
    public void testDataDirectoryIsNotMountedByDefault() throws Exception {
        EtcdClusterImpl cluster = (EtcdClusterImpl) Etcd.builder().build();
        assertFalse(containerMountSetting(cluster), "the data directory should not be mounted by default");
    }

    @Test
    public void testDataDirectoryCanBeMountedOnRequest() throws Exception {
        EtcdClusterImpl cluster = (EtcdClusterImpl) Etcd.builder().withMountedDataDirectory(true).build();
        assertTrue(containerMountSetting(cluster), "the data directory should be mounted when requested");
    }

    @SuppressWarnings("unchecked")
    private static boolean containerMountSetting(EtcdClusterImpl cluster) throws Exception {
        Field containers = EtcdClusterImpl.class.getDeclaredField("containers");
        containers.setAccessible(true);
        EtcdContainer container = ((List<EtcdContainer>) containers.get(cluster)).get(0);

        Field mount = EtcdContainer.class.getDeclaredField("shouldMountDataDirectory");
        mount.setAccessible(true);
        return mount.getBoolean(container);
    }
}
