# jetcd Design

jetcd is the official Java client for etcd v3, built on Vert.x gRPC with async-first design.

## Architecture

```
Client
  └── GrpcService
        ├── GrpcClient (base)
        ├── GrpcClient (authenticated)
        └── ServiceResolver<SocketAddress>

Client Services: KV, Watch, Lease, Auth, Cluster, Maintenance, Lock, Election
```

## Design Documents

- **[API Design](design/api.md)** - ByteSequence vs String patterns, type safety
- **[Watch](design/watch.md)** - Watch implementation with auto-reconnect
- **[SSL/TLS](design/ssl.md)** - Secure client configuration
- **[DNS SRV](design/dns-srv.md)** - Dynamic service discovery
- **[Load Balancing](design/load-balancing.md)** - Client-side load balancing strategies

## Key Design Decisions

### Async-First with CompletableFuture

All operations return `CompletableFuture` for non-blocking usage. Internal implementation uses Vert.x futures, converted at API boundaries.

### Lazy Initialization

Client services (KV, Watch, etc.) are created on first access via memoizing suppliers, avoiding unnecessary resource allocation.

### Type-Safe Service Resolution

`ServiceResolver<SocketAddress>` provides strongly-typed endpoint resolution with support for static endpoints and DNS SRV discovery.

### Retry with Failsafe

Retry policies use exponential backoff and can be configured per client. Concurrent
requests share one authentication call per client. An authentication failure
invalidates the cached token only if the failing request used that cache entry.
Unary calls use etcd's gRPC status and message to identify invalid tokens and stale
auth revisions. Reads, including leader lookups, can retry transport failures. Lock and
election mutations, compaction, lease revocation
and default KV writes only retry confirmed rejection, including the two explicit
`UNAVAILABLE` messages for no address or no connection. If the outcome is
uncertain, replaying a KV write requires an explicit `autoRetry` opt-in.
Lease grants retry only after a confirmed token rejection. Timed lease grants and KV
reads use one deadline for authentication, backoff, and the RPC. Each attempt
receives only the remaining time.

Unary RPCs retain the server's status and message until the client maps the
failure. Election calls use the explicit etcd messages for no leader and not
leader. Campaigns also refresh a managed token when etcd returns `UNKNOWN` with
the exact message `etcdserver: invalid auth token`. Other `UNKNOWN` responses
retain the original status and cause without replaying the campaign.
