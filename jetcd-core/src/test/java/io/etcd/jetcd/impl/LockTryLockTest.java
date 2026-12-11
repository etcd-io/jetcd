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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.Lock;
import io.etcd.jetcd.api.Compare;
import io.etcd.jetcd.api.DeleteRangeRequest;
import io.etcd.jetcd.api.DeleteRangeResponse;
import io.etcd.jetcd.api.KVGrpc.KVImplBase;
import io.etcd.jetcd.api.KeyValue;
import io.etcd.jetcd.api.PutRequest;
import io.etcd.jetcd.api.PutResponse;
import io.etcd.jetcd.api.RangeRequest;
import io.etcd.jetcd.api.RangeResponse;
import io.etcd.jetcd.api.RequestOp;
import io.etcd.jetcd.api.ResponseHeader;
import io.etcd.jetcd.api.ResponseOp;
import io.etcd.jetcd.api.TxnRequest;
import io.etcd.jetcd.api.TxnResponse;
import io.etcd.jetcd.common.exception.LockAlreadyHeldException;
import io.etcd.jetcd.lock.LockResponse;
import io.etcd.jetcd.test.GrpcServerExtension;
import io.grpc.stub.StreamObserver;

import com.google.protobuf.ByteString;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link Lock#tryLock(ByteSequence, long)} mirrors {@code clientv3/concurrency.Mutex.TryLock}: it acquires the
 * lock with a transaction instead of the blocking lock service, and cleans up its own key when it loses.
 */
@Timeout(value = 1, unit = TimeUnit.MINUTES)
public class LockTryLockTest {
    private static final ByteSequence NAME = ByteSequence.from("lock-name", StandardCharsets.UTF_8);
    private static final long FIRST_LEASE = 10;
    private static final long SECOND_LEASE = 20;

    @RegisterExtension
    public final GrpcServerExtension grpcServer = new GrpcServerExtension().directExecutor();

    private InMemoryKV kvService;
    private Lock lockClient;

    @BeforeEach
    public void setUp() {
        kvService = new InMemoryKV();
        grpcServer.getServiceRegistry().addService(kvService);
        lockClient = new LockImpl(new ClientConnectionManager(Client.builder(), grpcServer.getChannel()));
    }

    @AfterEach
    public void tearDown() {
        lockClient.close();
    }

    @Test
    public void tryLockAcquiresAFreeLock() throws Exception {
        LockResponse response = lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);

        assertThat(response.getKey()).isEqualTo(lockKey(FIRST_LEASE));
        assertThat(kvService.contains(lockKey(FIRST_LEASE))).isTrue();
    }

    @Test
    public void tryLockFailsWhenAnotherLeaseHoldsTheLock() throws Exception {
        lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);

        assertThatThrownBy(() -> lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(LockAlreadyHeldException.class);

        assertThat(kvService.contains(lockKey(SECOND_LEASE))).isFalse();
    }

    @Test
    public void cleanupPreservesARecreatedLockKey() throws Exception {
        lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);
        kvService.recreateAfterNextTxn(lockKey(SECOND_LEASE));

        assertThatThrownBy(() -> lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(LockAlreadyHeldException.class);

        assertThat(kvService.contains(lockKey(SECOND_LEASE))).isTrue();
    }

    @Test
    public void tryLockSucceedsWhenTheSameLeaseHoldsTheLock() throws Exception {
        LockResponse first = lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);
        LockResponse second = lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);

        assertThat(second.getKey()).isEqualTo(first.getKey());
    }

    @Test
    public void tryLockSucceedsOnceTheHolderReleasesTheLock() throws Exception {
        lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);
        assertThatThrownBy(() -> lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(LockAlreadyHeldException.class);

        kvService.remove(lockKey(FIRST_LEASE));

        assertThat(lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS).getKey())
            .isEqualTo(lockKey(SECOND_LEASE));
    }

    @Test
    public void tryLockRejectsANonPositiveLease() {
        assertThatThrownBy(() -> lockClient.tryLock(NAME, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    private static ByteSequence lockKey(long leaseId) {
        return NAME
            .concat(ByteSequence.from("/", StandardCharsets.UTF_8))
            .concat(ByteSequence.from(Long.toHexString(leaseId), StandardCharsets.UTF_8));
    }

    /**
     * A minimal in-memory KV that understands the compare and the put/range/delete operations used by
     * {@code tryLock}, keeping the create revision needed to determine the lock owner.
     */
    private static final class InMemoryKV extends KVImplBase {
        private final Map<ByteString, StoredKey> keys = new HashMap<>();
        private long revision;
        private ByteString keyToRecreate;

        synchronized void recreateAfterNextTxn(ByteSequence key) {
            keyToRecreate = ByteString.copyFrom(key.getBytes());
        }

        @Override
        public synchronized void txn(TxnRequest request, StreamObserver<TxnResponse> responseObserver) {
            final boolean succeeded = request.getCompareList().stream().allMatch(this::matches);
            final List<RequestOp> ops = succeeded ? request.getSuccessList() : request.getFailureList();
            final boolean mutates = ops.stream().anyMatch(op -> op.getRequestCase() != RequestOp.RequestCase.REQUEST_RANGE);

            if (mutates) {
                revision++;
            }

            final List<ResponseOp> responses = new ArrayList<>();

            for (RequestOp op : ops) {
                switch (op.getRequestCase()) {
                    case REQUEST_PUT:
                        responses.add(put(op.getRequestPut()));
                        break;
                    case REQUEST_RANGE:
                        responses.add(range(op.getRequestRange()));
                        break;
                    case REQUEST_DELETE_RANGE:
                        responses.add(delete(op.getRequestDeleteRange()));
                        break;
                    default:
                        throw new AssertionError("Unexpected op: " + op.getRequestCase());
                }
            }

            TxnResponse response = TxnResponse.newBuilder()
                .setHeader(header())
                .setSucceeded(succeeded)
                .addAllResponses(responses)
                .build();
            // Another caller removes and reacquires the key before the loser can clean up.
            if (keyToRecreate != null) {
                StoredKey previous = keys.get(keyToRecreate);
                keys.put(keyToRecreate, new StoredKey(keyToRecreate, ++revision, previous.lease));
                keyToRecreate = null;
            }
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        }

        synchronized boolean contains(ByteSequence key) {
            return keys.containsKey(ByteString.copyFrom(key.getBytes()));
        }

        synchronized void remove(ByteSequence key) {
            keys.remove(ByteString.copyFrom(key.getBytes()));
        }

        private boolean matches(Compare compare) {
            if (compare.getTarget() != Compare.CompareTarget.CREATE
                || compare.getResult() != Compare.CompareResult.EQUAL) {
                throw new AssertionError("Unexpected compare: " + compare);
            }

            final StoredKey stored = keys.get(compare.getKey());
            return (stored == null ? 0 : stored.createRevision) == compare.getCreateRevision();
        }

        private ResponseOp put(PutRequest request) {
            StoredKey stored = keys.get(request.getKey());

            if (stored == null) {
                stored = new StoredKey(request.getKey(), revision, request.getLease());
                keys.put(request.getKey(), stored);
            } else {
                stored.lease = request.getLease();
            }

            return ResponseOp
                .newBuilder()
                .setResponsePut(PutResponse.newBuilder().setHeader(header()).build())
                .build();
        }

        private ResponseOp range(RangeRequest request) {
            List<StoredKey> matched = matching(request.getKey(), request.getRangeEnd());

            if (request.getSortTarget() == RangeRequest.SortTarget.CREATE
                && request.getSortOrder() == RangeRequest.SortOrder.ASCEND) {
                matched.sort(Comparator.comparingLong(stored -> stored.createRevision));
            }

            final long count = matched.size();
            if (request.getLimit() > 0 && matched.size() > request.getLimit()) {
                matched = matched.subList(0, (int) request.getLimit());
            }

            RangeResponse.Builder response = RangeResponse.newBuilder().setHeader(header()).setCount(count);
            for (StoredKey stored : matched) {
                response.addKvs(
                    KeyValue
                        .newBuilder()
                        .setKey(stored.key)
                        .setCreateRevision(stored.createRevision)
                        .setLease(stored.lease)
                        .build());
            }

            return ResponseOp.newBuilder().setResponseRange(response).build();
        }

        private ResponseOp delete(DeleteRangeRequest request) {
            return ResponseOp.newBuilder().setResponseDeleteRange(deleteRange(request)).build();
        }

        private DeleteRangeResponse deleteRange(DeleteRangeRequest request) {
            final List<StoredKey> matched = matching(request.getKey(), request.getRangeEnd());
            matched.forEach(stored -> keys.remove(stored.key));

            return DeleteRangeResponse.newBuilder().setHeader(header()).setDeleted(matched.size()).build();
        }

        private List<StoredKey> matching(ByteString key, ByteString rangeEnd) {
            final List<StoredKey> matched = new ArrayList<>();

            for (StoredKey stored : keys.values()) {
                if (rangeEnd.isEmpty()) {
                    if (stored.key.equals(key)) {
                        matched.add(stored);
                    }
                } else if (compare(stored.key, key) >= 0 && compare(stored.key, rangeEnd) < 0) {
                    matched.add(stored);
                }
            }

            return matched;
        }

        private static int compare(ByteString left, ByteString right) {
            return ByteString.unsignedLexicographicalComparator().compare(left, right);
        }

        private ResponseHeader header() {
            return ResponseHeader.newBuilder().setRevision(revision).build();
        }
    }

    private static final class StoredKey {
        private final ByteString key;
        private final long createRevision;
        private long lease;

        StoredKey(ByteString key, long createRevision, long lease) {
            this.key = key;
            this.createRevision = createRevision;
            this.lease = lease;
        }
    }
}
