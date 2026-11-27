# NetMerge for Android

An Android port of [net-merge](https://github.com/net-merge/net-merge),
built for the Poco-class arm64 phones: it merges **Wi-Fi + mobile data**
by distributing connections across both links — the same model the
desktop original uses (per-connection distribution across adapters).

## How it works

```
apps ──► VpnService TUN ──► Go core (gVisor netstack, android/go/)
                              │  every TCP/UDP flow
                              ▼
                     local SOCKS5 server (Kotlin, SocksServer.kt)
                              │  Balancer picks a link per connection
                ┌─────────────┴─────────────┐
                ▼                           ▼
        socket bound to Wi-Fi      socket bound to mobile data
        (Network.bindSocket +      (network kept alive via
         VpnService.protect)        ConnectivityManager.requestNetwork)
```

- `android/go/netcore.go` — gomobile-bound TUN engine: terminates
  TCP/UDP with gVisor's netstack and forwards each flow to the local
  SOCKS5 server.
- `Links.kt` — physical network tracking + per-connection balancer
  (Balanced / Fastest / Wi-Fi only / Mobile only / Failover) and stats.
- `SocksServer.kt` — SOCKS5 (CONNECT + UDP ASSOCIATE) whose outgoing
  sockets are bound to the chosen physical network.
- `MergeVpnService.kt` — VpnService, foreground notification, sampler.
- `Ui.kt` — Persian RTL Compose UI: link cards, live speeds, chart.

## Honest limits

A single connection still travels over one link, so its speed is capped
by the fastest single link. Parallel connections (downloads, browsing,
updates) use both links together. Server-side aggregation of a single
connection is impossible without a cooperating server — for any app.

## Build

CI (`.github/workflows/android-release.yml`) builds everything on an
`android-v*` tag: gomobile builds `netcore.aar`, then Gradle builds the
signed release APK (temporary CI keystore — uninstall previous builds
before installing a new one).

Local build:

```bash
cd android/go
go get gvisor.dev/gvisor@latest && go mod tidy
gomobile bind -target=android/arm64 -androidapi 26 -o ../app/libs/netcore.aar .
cd .. && ./gradlew :app:assembleRelease
```
