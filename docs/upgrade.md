# Upgrade to the Vert.x gRPC client

Use this guide when upgrading an application from a grpc-java-based version of jetcd. Update the application to Java 21 or later and recompile it against the new client API. The Maven coordinate is still `io.etcd:jetcd-core`. [Transport migration issue](https://github.com/etcd-io/jetcd/issues/1372)

## Align the runtime dependencies

jetcd uses Vert.x 5, which brings Netty 4.2. If your application manages these versions through a framework, BOM, or explicit constraints, align its Vert.x and Netty modules with the versions resolved for jetcd. In particular, a Netty 4.1 constraint can cause linkage errors when Vert.x starts. Remove grpc-java dependencies that you added solely for jetcd and keep the ones required by other parts of your application. [Netty compatibility issue](https://github.com/etcd-io/jetcd/issues/1542) · [Vert.x 5 migration guide](https://vertx.io/docs/guides/vertx-5-migration-guide/)

Inspect your application's resolved runtime dependencies with Maven or Gradle.

```sh
mvn dependency:tree -Dscope=runtime '-Dincludes=io.vertx:*,io.netty:*'
./gradlew dependencyInsight --dependency io.netty --configuration runtimeClasspath
```

## Configure the client

| Previous API | Upgrade |
| --- | --- |
| `Client.builder().endpoints(...)` | Pass endpoint URLs or a collection of `URI` values to `Client.builder(...)`. |
| `Client.builder().target(...)` | Pass explicit endpoints or a `ServiceResolver` to `Client.builder(...)`. Use `ServiceResolvers.dnsSrv(...)` if your deployment publishes SRV records. |
| `loadBalancerPolicy("round_robin")` | Pass a Vert.x `LoadBalancer` to `loadBalancer(...)`. The default is `LoadBalancer.ROUND_ROBIN`. |
| `sslContext(...)` | Set Vert.x `HttpClientOptions` with `httpClientOptions(...)`. The `Ssl` helpers configure PEM certificates and ALPN. |
| `headers(Map<Metadata.Key<?>, Object>)` | Use `headers(Map<String, String>)` or `header(String, String)` for fixed text metadata. |
| `interceptor(...)`, `interceptors(...)`, `authInterceptors(...)`, `authHeaders(...)`, `authHeader(...)` | Instrument calls in your application. Fixed headers apply to client operations, while jetcd constructs automatic token requests separately. |
| `user(ByteSequence)`, `password(ByteSequence)` | Pass `SecureByteSequence` instances for credentials and close them after the client shuts down. |

Use endpoint hostnames that match the server certificate. This example uses mTLS, etcd username and password authentication, and a fixed header for KV and watch operations. `username` and `passwordChars` come from your application's credential source. [TLS configuration](design/ssl.md) · [DNS SRV configuration](design/dns-srv.md)

```java
import io.etcd.jetcd.Client;
import io.etcd.jetcd.SecureByteSequence;
import io.etcd.jetcd.common.vertx.Ssl;

try (SecureByteSequence user = SecureByteSequence.from(username);
     SecureByteSequence password = SecureByteSequence.from(passwordChars);
     Client client = Client.builder("https://etcd.example.com:2379")
         .httpClientOptions(Ssl.withTrustAndKeyManager(
             "/etc/etcd/pki/ca.crt", "/etc/etcd/pki/client.crt", "/etc/etcd/pki/client.key"))
         .header("x-client-name", "config-service")
         .user(user)
         .password(password)
         .build()) {
    // Use the client while the credentials are open.
}
```

Remove calls to `useVertx()`. When jetcd creates Vert.x, it prefers native transport if available and otherwise uses NIO. If you pass a Vert.x instance with `vertx(vertx)`, the application owns that instance. Close the jetcd client before shutting down the shared Vert.x instance.

## Update option and response accessors

Several API types are now Java records. Update the affected calls when recompiling.
Response wrappers such as `GetResponse` still use methods such as `getKvs()`.

| Type | Previous call | Replacement |
| --- | --- | --- |
| `GetOption` | `GetOption.newBuilder()` | `GetOption.builder()` |
| `GetOption` | `option.getLimit()`, `option.isPrefix()` | `option.limit()`, `option.prefix()` |
| `WatchEvent` | `event.getKeyValue()`, `event.getPrevKV()`, `event.getEventType()` | `event.keyValue()`, `event.prevKV()`, `event.eventType()` |
| `LeaderKey` | `leader.getName()`, `leader.getKey()`, `leader.getRevision()`, `leader.getLease()` | `leader.name()`, `leader.key()`, `leader.revision()`, `leader.lease()` |

## Configure connection timing

- `connectTimeout(Duration)` controls TCP connection establishment for cluster and direct member requests. It overrides the TCP timeout supplied through `httpClientOptions(...)`. Configure TLS handshake timing separately through `HttpClientOptions`. [Vert.x client options](https://vertx.io/docs/5.2.3/apidocs/io/vertx/core/http/HttpClientOptions.html)
- Remove `waitForReady(...)`. For retryable operations, use `retryMaxAttempts` and `retryMaxDuration` to configure retries after a failure. [gRPC wait-for-ready](https://grpc.io/docs/guides/wait-for-ready/)
- Use `kv.get(key, GetOption.DEFAULT, 5, TimeUnit.SECONDS)` to bound the entire read, including authentication and retries. A timeout on `CompletableFuture.get` only limits how long the caller waits.
- KV writes retry after a confirmed invalid token, stale auth revision, or an explicit no-address or no-connection rejection. Use `withAutoRetry()` on the write options if your application can safely repeat the write after a connection failure or `UNAVAILABLE`. A generic `UNKNOWN` or `INVALID_ARGUMENT` response does not trigger a retry.
- Remove `keepaliveTime(...)` and `keepaliveWithoutCalls(...)`. The Vert.x client's `setHttp2KeepAliveTimeout(...)` controls how long an idle pooled connection stays open. Periodic gRPC HTTP/2 pings have separate semantics. [gRPC keepalive](https://grpc.io/docs/guides/keepalive/) · [Vert.x HTTP/2 pool timeout](https://vertx.io/docs/5.2.3/apidocs/io/vertx/core/http/HttpClientOptions.html#setHttp2KeepAliveTimeout(int))
- Use `leaseKeepAliveTimeout(Duration)` in place of `keepaliveTimeout(Duration)` to limit the wait for the first lease renewal response.
- Lease grants retry only after a confirmed token rejection. The timeout on `grant(ttl, timeout, unit)` covers authentication, retries, and the grant response.

## Locks and elections

Use `tryLock(name, leaseId)` with a positive lease to check for immediate
ownership. Contention fails with `LockAlreadyHeldException` and leaves waiters
in place. If a `tryLock` future is cancelled or times out, jetcd skips work
that has not been dispatched. A late reply triggers cleanup only for a newly
created lock whose revision has not changed. Lease expiry or revocation is
the fallback if the reply is lost or cleanup fails.

For a queued `lock` or `campaign`, cancel the returned future if you
stop waiting. A timed `get` alone leaves the request running. Calling
`orTimeout` or `completeOnTimeout` on the original future cancels the queued
RPC when the timeout fires. If a late grant
is received, jetcd attempts to unlock or resign. If the reply is lost, the
lease still controls ownership.

Use a separate lease for each independent acquisition. With password authentication,
jetcd also tries to remove an abandoned waiter using the caller's credentials.
This requires read access to the queue and delete access to the waiter key.
Cleanup leaves the lease intact and skips keys that may have become owners.

Use `observeWithCancel(name, listener)` to close an individual observation.
Closing the handle or the client completes the listener normally.

## Migrate streaming callbacks

Replace `StreamObserver<LeaseKeepAliveResponse>` with `Lease.Listener` or the callback overload of `keepAlive`. Keep the registration handle and close it when you no longer need automatic renewal.

```java
import io.etcd.jetcd.support.CloseableClient;

CloseableClient keepAlive = client.getLeaseClient().keepAlive(
    leaseId,
    response -> System.out.println(response.getTTL()),
    error -> System.err.println(error.getMessage()),
    () -> System.out.println("Lease keepalive completed"));
```

Jetcd delivers callbacks serially for each lease registration on Vert.x workers. A slow listener may skip intermediate heartbeats and reconnect errors while the client continues renewing the lease. Terminal notifications follow the callbacks still pending for the registration. Use `keepAliveOnce(leaseId)` when you need a single renewal response.
These calls share a separate stream and never start periodic renewals.
Transient transport failures follow the retry policy. If etcd rejects a managed
token as invalid or stale, pending renewals share a refreshed token and retry
on a new stream within the same retry budget. A clean end without a
reply fails pending calls with `UNAVAILABLE`. Cancel the future to stop queued
work and retries. A renewal already sent can still take effect.

Other streaming APIs use the same listener pattern. Migrate `snapshot(StreamObserver<SnapshotResponse>)` to `snapshot(Maintenance.Listener)` or the callback overload. If you only need to write a backup, use `snapshot(OutputStream)` and close the caller-owned stream after the future completes. For a watch that must observe a subsequent write, use `watchAsync(...)` and chain the write after etcd confirms the watch. Keep the returned watcher so you can close it. [Watch behavior](design/watch.md)

If you used an earlier Vert.x snapshot, recompile watch listeners against the
`WatchState` enum. Replace record checks such as `state instanceof WatchState.Watching`
with `state == WatchState.WATCHING`.

Watch reconnection callbacks now report the retry number, retry limit and cause.
If you constructed retry contexts in an earlier snapshot, use
`new RetryContext(attemptCount, maxAttempts, cause)` in place of the builder.
Remove calls to `type()` and `nextDelay()`. Only reconnections trigger
`onRetry`, and the callback never supplied a delay.

If your application inspected `io.grpc.Status` for etcd operation failures, handle `EtcdException` and its `getErrorCode()` instead. A failed `CompletableFuture` may wrap the exception.

Election calls report `NoLeaderException` or `NotLeaderException` for the corresponding etcd response. Any other RPC failure carries its original status, server message, and cause in an `EtcdException`.

## Test cluster storage

Test clusters now keep etcd data inside each container by default. For tests that
need a host data directory, opt in with `Etcd.builder().withMountedDataDirectory(true)` or
`EtcdClusterExtension.builder().withMountDirectory(true)`. Standalone
`EtcdContainer` instances use the same default. Call
`withShouldMountDataDirectory(true)` before `start()` to mount a host directory.
