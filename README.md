# jetcd - A Java Client for etcd

[![Build Status](https://github.com/etcd-io/jetcd/actions/workflows/build-main.yml/badge.svg)](https://github.com/etcd-io/jetcd/actions)
[![License](https://img.shields.io/badge/Licence-Apache%202.0-blue.svg?style=flat-square)](http://www.apache.org/licenses/LICENSE-2.0.html)
[![Maven Central](https://img.shields.io/maven-central/v/io.etcd/jetcd-core.svg?style=flat-square)](https://search.maven.org/#search%7Cga%7C1%7Cio.etcd)
[![Javadocs](http://www.javadoc.io/badge/io/etcd/jetcd-core.svg)](https://javadoc.io/doc/io.etcd/jetcd-core)

jetcd is the official Java client for [etcd](https://github.com/etcd-io/etcd) v3.

## Requirements

Java 21 or later.

## Breaking changes and migration from 0.8.x

This version replaces grpc-java with Vert.x gRPC. **Recompile your application**
even if you only use the KV client. The Maven coordinate remains `io.etcd:jetcd-core`.

1. **Update the build and runtime** to Java 21 or later. Align framework or BOM
   constraints with Vert.x 5 and Netty 4.2. Remove grpc-java dependencies added
   solely for jetcd.
2. **Update client creation.** Replace `Client.builder().endpoints(url)` with
   `Client.builder(url)` and remove `useVertx()`. Configure TLS through
   `httpClientOptions(...)` and pass credentials as `SecureByteSequence` values.
3. **Update callers.** Replace gRPC `StreamObserver` callbacks with jetcd listeners
   or callback overloads. Use record accessors such as `event.keyValue()` in place
   of `event.getKeyValue()`.
4. **Recheck failure handling.** Review retries before replaying writes, cancel
   abandoned lock and election requests, and test watch recovery against your
   cluster. Test clusters now use container storage by default.

The [upgrade guide](docs/upgrade.md) maps old APIs to replacements and includes
dependency checks, TLS and authentication examples, and streaming callback changes.

## Installation

### Maven

```xml
<dependency>
  <groupId>io.etcd</groupId>
  <artifactId>jetcd-core</artifactId>
  <version>${jetcd-version}</version>
</dependency>
```

### Gradle

```groovy
implementation "io.etcd:jetcd-core:$jetcdVersion"
```

## Quick Start

```java
try (Client client = Client.builder("http://localhost:2379").build()) {
    KV kv = client.getKVClient();
    ByteSequence key = ByteSequence.from("test_key", StandardCharsets.UTF_8);
    ByteSequence value = ByteSequence.from("test_value", StandardCharsets.UTF_8);

    kv.put(key, value).get(5, TimeUnit.SECONDS);
    GetResponse response = kv.get(key).get(5, TimeUnit.SECONDS);
    kv.delete(key).get(5, TimeUnit.SECONDS);
}
```

### Read timeouts and callbacks

Use `kv.get(key, GetOption.DEFAULT, 5, TimeUnit.SECONDS)` to give the read
one deadline across authentication, retries and the RPC. When it expires,
jetcd cancels the outstanding read and reports `DEADLINE_EXCEEDED`.

A timed `CompletableFuture.get` bounds the calling thread's wait. For asynchronous reads,
`orTimeout` completes the future exceptionally when the deadline passes.
In both cases an in-flight RPC may continue. The builder's `connectTimeout`
only covers opening a connection.

Vert.x can complete requests on an event loop. Keep callbacks short and send
blocking or CPU-intensive work to an application executor. For example, with
a live client, a key and an application-owned `Executor workers`:

```java
CompletableFuture<Long> count = client.getKVClient().get(key)
    .orTimeout(5, TimeUnit.SECONDS)
    .thenApplyAsync(GetResponse::getCount, workers);
```

If your application already runs Vert.x, pass its instance to
`Client.builder(...).vertx(vertx)`. Closing jetcd leaves that instance running.

### Batch writes

Group distinct keys into transactions. This example takes a
`Map<ByteSequence, ByteSequence> entries` and waits for each commit to bound
the number of outstanding requests. Use it outside event-loop threads.

```java
KV kv = client.getKVClient();
List<Op> batch = new ArrayList<>(64);
for (var entry : entries.entrySet()) {
    batch.add(Op.put(entry.getKey(), entry.getValue(), PutOption.DEFAULT));
    if (batch.size() == 64) {
        kv.txn().Then(batch.toArray(Op[]::new)).commit().get(10, TimeUnit.SECONDS);
        batch.clear();
    }
}
if (!batch.isEmpty()) {
    kv.txn().Then(batch.toArray(Op[]::new)).commit().get(10, TimeUnit.SECONDS);
}
```

Each transaction is atomic. Earlier batches remain committed if a later one
fails. Choose the batch size to fit both the server's transaction operation
limit and request byte limit. A timeout can happen after a commit, so check
the stored state before replaying a write.

## Documentation

For detailed documentation, see **[docs/design.md](docs/design.md)**.

Key topics:
- [API Design](docs/design/api.md) - ByteSequence vs String patterns
- [SSL/TLS Configuration](docs/design/ssl.md) - Secure client setup
- [DNS SRV Resolution](docs/design/dns-srv.md) - Dynamic endpoint discovery
- [Load Balancing](docs/design/load-balancing.md) - Client-side load balancing

For etcd v3 API reference, see the [official etcd documentation](https://etcd.io/docs/current/learning/api/).

## Testing

The `io.etcd:jetcd-test` module provides utilities for integration testing:

```java
import org.junit.jupiter.api.extension.RegisterExtension;

import io.etcd.jetcd.test.EtcdClusterExtension;

@RegisterExtension
public static final EtcdClusterExtension cluster = EtcdClusterExtension.builder()
    .withNodes(1)
    .build();

Client client = Client.builder(cluster.clientEndpoints()).build();
```

Uses [Testcontainers](https://www.testcontainers.org) - see their docs for prerequisites.

## Building

```bash
./gradlew compileJava
./gradlew test
```

## Contributing

See [CONTRIBUTING](CONTRIBUTING.md) for details.

## License

Apache 2.0 - see [LICENSE](LICENSE).
