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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.Lock;
import io.etcd.jetcd.api.Compare;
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
 * {@link Lock#tryLock(ByteSequence, long)} acquires the
 * lock with a transaction instead of the blocking lock service, and leaves the queue untouched on contention.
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
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @BeforeEach
    public void setUp() {
        kvService = new InMemoryKV();
        grpcServer.getServiceRegistry().addService(kvService);
        var builder = Client.builder().executorService(executor);
        lockClient = new LockImpl(new ClientConnectionManager(builder, grpcServer.getChannel()));
    }

    @AfterEach
    public void tearDown() {
        lockClient.close();
        executor.shutdownNow();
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
    public void contentionDoesNotWriteAQueueEntry() throws Exception {
        lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);
        long revision = kvService.revision();

        assertThatThrownBy(() -> lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(LockAlreadyHeldException.class);

        assertThat(kvService.revision()).isEqualTo(revision);
    }

    @Test
    public void tryLockSucceedsWhenTheSameLeaseHoldsTheLock() throws Exception {
        LockResponse first = lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);
        LockResponse second = lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);

        assertThat(second.getKey()).isEqualTo(first.getKey());
    }

    @Test
    public void cancellationBeforeDispatchSkipsTheTransaction() throws Exception {
        // Cancel on the only executor thread, before the queued transaction can run.
        var cancelled = executor.submit(() -> lockClient.tryLock(NAME, FIRST_LEASE).cancel(false));
        assertThat(cancelled.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.submit(kvService::revision).get(5, TimeUnit.SECONDS)).isZero();
        assertThat(lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS).getKey())
            .isEqualTo(lockKey(SECOND_LEASE));
    }

    @Test
    public void cancellationAfterCommitReleasesTheNewLock() throws Exception {
        var reply = kvService.holdNextReply();
        var pending = lockClient.tryLock(NAME, FIRST_LEASE);
        Runnable deliver = reply.get(5, TimeUnit.SECONDS);
        assertThat(kvService.contains(lockKey(FIRST_LEASE))).isTrue();
        assertThat(pending.cancel(false)).isTrue();
        deliver.run();

        assertThat(kvService.cleanup.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(kvService.contains(lockKey(FIRST_LEASE))).isFalse();
        assertThat(lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS).getKey())
            .isEqualTo(lockKey(SECOND_LEASE));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void lateReplyPreservesAReacquiredOrModifiedLock(boolean reacquire) throws Exception {
        var reply = kvService.holdNextReply();
        var pending = lockClient.tryLock(NAME, FIRST_LEASE);
        Runnable deliver = reply.get(5, TimeUnit.SECONDS);
        assertThat(pending.completeOnTimeout(null, 1, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS)).isNull();
        if (reacquire) {
            kvService.remove(lockKey(FIRST_LEASE));
            lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);
        } else {
            kvService.rewrite(lockKey(FIRST_LEASE));
        }
        deliver.run();

        assertThat(kvService.cleanup.get(5, TimeUnit.SECONDS)).isFalse();
        assertThat(kvService.contains(lockKey(FIRST_LEASE))).isTrue();
    }

    @Test
    public void cancellingARepeatedAcquisitionKeepsTheOriginalOwner() throws Exception {
        lockClient.tryLock(NAME, FIRST_LEASE).get(5, TimeUnit.SECONDS);
        var reply = kvService.holdNextReply();
        var pending = lockClient.tryLock(NAME, FIRST_LEASE);
        Runnable deliver = reply.get(5, TimeUnit.SECONDS);
        assertThat(pending.cancel(false)).isTrue();
        deliver.run();

        assertThatThrownBy(() -> lockClient.tryLock(NAME, SECOND_LEASE).get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(LockAlreadyHeldException.class);
        assertThat(kvService.cleanup).isNotDone();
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
     * A minimal in-memory KV that understands the compare and the put/range operations used by
     * {@code tryLock}, keeping the create revision needed to determine the lock owner.
     */
    private static final class InMemoryKV extends KVImplBase {
        private final Map<ByteString, StoredKey> keys = new HashMap<>();
        private final CompletableFuture<Boolean> cleanup = new CompletableFuture<>();
        private CompletableFuture<Runnable> heldReply;
        private long revision;

        synchronized CompletableFuture<Runnable> holdNextReply() {
            heldReply = new CompletableFuture<>();
            return heldReply;
        }

        synchronized long revision() {
            return revision;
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
                        StoredKey removed = keys.remove(op.getRequestDeleteRange().getKey());
                        responses.add(ResponseOp.newBuilder().setResponseDeleteRange(
                            DeleteRangeResponse.newBuilder().setDeleted(removed == null ? 0 : 1)).build());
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
            if (request.getCompare(0).getTarget() == Compare.CompareTarget.MOD) {
                cleanup.complete(succeeded);
            }
            Runnable deliver = () -> {
                responseObserver.onNext(response);
                responseObserver.onCompleted();
            };
            if (heldReply == null) {
                deliver.run();
            } else {
                var reply = heldReply;
                heldReply = null;
                reply.complete(deliver);
            }
        }

        synchronized boolean contains(ByteSequence key) {
            return keys.containsKey(ByteString.copyFrom(key.getBytes()));
        }

        synchronized void remove(ByteSequence key) {
            keys.remove(ByteString.copyFrom(key.getBytes()));
        }

        synchronized void rewrite(ByteSequence key) {
            keys.get(ByteString.copyFrom(key.getBytes())).modRevision = ++revision;
        }

        private boolean matches(Compare compare) {
            if (compare.getTarget() == Compare.CompareTarget.MOD && compare.getResult() == Compare.CompareResult.EQUAL) {
                StoredKey stored = keys.get(compare.getKey());
                return stored != null && stored.modRevision == compare.getModRevision();
            }
            if (compare.getTarget() != Compare.CompareTarget.CREATE
                || compare.getResult() != Compare.CompareResult.EQUAL) {
                throw new AssertionError("Unexpected compare: " + compare);
            }

            List<StoredKey> matched = matching(compare.getKey(), compare.getRangeEnd());
            return matched.isEmpty() ? compare.getCreateRevision() == 0
                : matched.stream().allMatch(stored -> stored.createRevision == compare.getCreateRevision());
        }

        private ResponseOp put(PutRequest request) {
            StoredKey stored = keys.get(request.getKey());

            if (stored == null) {
                stored = new StoredKey(request.getKey(), revision, request.getLease());
                keys.put(request.getKey(), stored);
            } else {
                stored.lease = request.getLease();
                stored.modRevision = revision;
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
        private long modRevision;
        private long lease;

        StoredKey(ByteString key, long createRevision, long lease) {
            this.key = key;
            this.createRevision = createRevision;
            this.modRevision = createRevision;
            this.lease = lease;
        }
    }
}
