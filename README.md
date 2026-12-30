# flextunnel-android

Android client for [flextunnel](https://github.com/flexaccessdev/flextunnel):
reach your own servers' private ports and networks from the phone, through a
SOCKS5-over-QUIC (iroh) tunnel. No VPN: other apps use it through

- a **SOCKS5 proxy** on a fixed loopback port (`127.0.0.1:1080` by default;
  can be turned off), and
- **port forwards**: local ports that each lead to one host and port.

Both run in one session, a foreground service with an ongoing notification, so
they keep serving while the app is in the background. Android 14+ (minSdk 34),
arm64-v8a and x86_64.

Connections are post-quantum resistant: an ML-KEM-1024 key exchange protects
the traffic end to end, and the app and the server authenticate each other
with ML-DSA-87 keys ([what post-quantum covers](https://flexaccess.dev/post-quantum)).

> **Alpha.** Every Android release is a GitHub prerelease. The app still needs
> more testing: so far it has run on the emulator, and mDNS discovery and LAN
> paths have not been checked on a real phone.
>
> **No backward compatibility.** While the version is 0.0.x, any release can
> change the stored settings, keys and formats without migrating them. After
> an update you may have to set the app up again (auth key, destinations,
> forwards).

The iOS client is [flextunnel-ios](https://github.com/flexaccessdev/flextunnel-ios).
Unlike it, this app has no in-app browser, and doesn't need one. iOS browsers
have no SOCKS5 proxy setting, no add-ons that could add one, and no well-known
browser app supports a SOCKS5 proxy, so flextunnel-ios brings its own. On
Android, Firefox can use the app's proxy through the FoxyProxy add-on.

## User guide

Installing (signing the unsigned release APK), setting up the auth key,
destinations and port forwards, and using the SOCKS5 proxy from Firefox +
FoxyProxy and other apps are covered by the guide at
<https://flexaccess.dev/flextunnel/android>:
[install](https://flexaccess.dev/flextunnel/android#install),
[setup](https://flexaccess.dev/flextunnel/android#setup),
[the SOCKS5 proxy](https://flexaccess.dev/flextunnel/android#socks5-proxy).

## Build

Needs JDK 17 and the Android SDK (`local.properties`: `sdk.dir=…`).

```sh
./gradlew :tunnelcore:test :app:testDebugUnitTest assembleDebug
```

The core, `libflextunnel.so`, comes from the pinned flextunnel release in
`gradle.properties` (`flextunnel.releaseTag` + `releaseSha256`; repin with
`scripts/bump-jnilibs.sh <tag>`). For local core work, build it in the sibling
`../flextunnel` and set `FLEXTUNNEL_LOCAL_JNILIBS=1`. Each ABI is built on a host
with its own CPU — arm64-v8a on macvm, x86_64 on an x86 machine — and
`scripts/run-device.sh` does that for the device's ABI (`CORE_BUILD_HOSTS` in
`.devtools.conf`), then installs, launches and tails logcat:

```sh
export ANDROID_ADB_SERVER_PORT=15037 ADB_SERIAL=emulator-5554   # the MBP's emulator, through FlexTunnel
scripts/run-device.sh
scripts/e2e.sh        # end to end against throwaway servers (docs/e2e.md)
```

Release builds: `scripts/build-release-apk.sh` (signed APK, `--bundle` for an AAB).
The manual release workflow (`.github/workflows/release.yml`) tags
`v<flextunnel.versionName>` and publishes the unsigned release APK. It runs no
tests, so run them first (`.github/workflows/ci.yml`, by hand, does). While the
app is alpha every release is a GitHub **prerelease** titled
`Alpha Android v<version>` (`Alpha (branch) Android v<version>` off `main`).

## Layout

- `tunnelcore/` — pure Kotlin/JVM: the destination, forward and settings model,
  the core's validation rules, the FFI JSON and snapshot decoding. Unit-tested
  on the JVM.
- `app/` — `FlextunnelNative` (the JNI surface of ../flextunnel's
  `crates/flextunnel-ffi/src/android.rs`), `TunnelService` (the session's
  foreground service), the stores (`ProfileStore`, `AuthKeyStore`, secrets
  sealed under an AndroidKeyStore key), and the Compose UI.

## Development docs

- [docs/e2e.md](docs/e2e.md) — the end-to-end tests: `scripts/e2e.sh` against
  throwaway servers on this machine.
- [docs/roadmap.md](docs/roadmap.md) — what is planned or still to try.

## License

MIT
