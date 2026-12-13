# TincLink Android Phase 0

This is an isolated native Android client prototype. It does not replace the Windows/Linux
desktop clients and does not yet contain a Tinc protocol engine.

## What Phase 0 proves

- The app asks Android for VPN consent through `VpnService.prepare`.
- Server origin, access code, and password are validated locally. A separate login probe sends
  them to `/api/tinc/client/login` and displays only the returned node identity. The token is
  validated then discarded. The route snapshot is checked and its count displayed, but no
  operating-system route is installed; this login does not start a VPN session.
- The Debug build permits explicitly selected HTTP origins for isolated testing; release builds
  require HTTPS. Never enter a production password over HTTP.
- A separate probe logs in, downloads the ZIP with that one-time token, and checks the two-file
  allowlist in memory, binds Name to the logged-in node, requires Router/IPv4/server_master,
  and validates the gateway host shape and 2048–8192-bit PKCS#1 RSA public key using JCA.
  It discards the token and archive. Data-plane compatibility is not yet verified on Android.
- A foreground `VpnService` creates a non-blocking TUN file descriptor.
- Only `192.0.2.1/32` (a documentation-only address) is routed to the Phase 0 TUN.
- The descriptor is retained by the service and closed on user stop, service teardown, or
  system revocation.
- A repository-owned JNI bridge passes the TUN through a private in-process Unix socket
  pair using SCM_RIGHTS, checks raw-IP flags on the received copy, and closes only that copy.
  It creates unconnected TCP/UDP test sockets, asks the
  service to protect them, then closes them. No packet is read, written or sent by this probe.
  A bridge failure stops startup and releases the service-owned TUN.
- The UI and notification explicitly distinguish "TUN ready" from "Tinc connected".
- Login and download probes lock the input fields while running. Leaving the Activity cancels
  their local HTTP connections and clears the password; late callbacks cannot overwrite a newer
  probe. Cancellation does not undo a login already processed by the server.
- **登录并准备本机密钥（仅本地保存）** authenticates then requires positive numeric Network ID
  and Node ID. RSA-3072 private keys are encrypted with an Android Keystore AES-256-GCM key
  and atomically stored under `noBackupFilesDir/node-keys`. Server origin and stable IDs scope
  the file and authenticated encryption. Existing keys are reused; corruption or loss of the
  wrapping key fails closed. This button does not upload keys; automatic replacement and rotation
  are not implemented.
  The UI shows only SHA-256 of the canonical PKCS#1 public PEM. Stored private material uses
  encrypted PKCS#8; a future engine adapter must explicitly handle its required input format.

Phase 0 does **not** prove gateway reachability, Tinc authentication, packet transport, or
Android-to-Windows/Linux connectivity.

## Required local toolchain

- JDK 17 or newer (the repository machine currently has JDK 21)
- Android Studio or the official Android SDK command-line tools with SDK Platform 36
- Android SDK Build-Tools 35.0.0 or newer and Platform-Tools (`adb`)
- Gradle 8.13, downloaded and checksum-verified by the committed Gradle wrapper
- NDK 28.2.13676358 and CMake 3.22.1 (installed by SDK Manager under the SDK license)

## Build and test

```text
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
./gradlew assembleDebugAndroidTest
```

On Windows, use `gradlew.bat` in place of `./gradlew`.

Expected APK:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## Real-device Phase 0 acceptance

1. Enable USB debugging and confirm the test device is visible with `adb devices`.
2. Install with `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
3. Open TincLink Android and press **申请权限并创建 TUN**.
4. Accept the Android system VPN dialog.
5. Confirm the UI says `TUN_READY`, the foreground notification is visible, and Android shows
   the VPN indicator. This build requires native FD and socket-protection checks to pass first.
6. Press **关闭并释放 TUN** and confirm the indicator and notification disappear.
7. Collect evidence without credentials:

```text
adb shell dumpsys vpn
adb logcat -d -s AndroidRuntime ActivityManager Vpn
```

Do not reuse a Windows/Linux node ID, virtual IP, private key, or profile for this test.
To test login separately, enter an Android-specific access code and password, press
**测试服务端登录（不启动 VPN）**, and confirm the displayed node name and IP. This does not
prove VPN connectivity.

**登录并监测授权** starts a separate foreground-only control session. Keep the page open
for at least 25 seconds to observe the first renewal. Check the route count, remaining lease
and renewal counter. Heartbeats send only the node SID and token, at most once every 20 seconds
with no overlap. The app uses elapsed time from response receipt. Transient errors never extend
the current lease. Lost authorization, invalid snapshots, conflicting contents under the same
revision and expiration stop monitoring. Press **停止授权监测** or leave the page to cancel.
This stops local renewal only. It does not revoke the server token, configure the TUN, install
routes or start Tinc. A new monitor always requires another login.

The **测试配置下载（不保存或启动）** button checks ZIP paths, sizes and the supported Tinc content.
It does not install Tinc configuration or establish a tunnel.
Use a dedicated Android node for key preparation. Repeat preparation and verify the same public
fingerprint. App uninstall/data clear removes the local identity; there is no key backup or
automatic recovery. Cancellation may occur after a local key has been durably saved; the next
attempt reuses that key. Device Keystore/storage tests must run on Android, not a host JVM.

**登录、交换公钥并监测授权（不启动 VPN）** uses one authenticated session to download and validate the ZIP,
then prepares or reuses the independent local key and uploads only the assigned `/32` Subnet
and PKCS#1 RSA public PEM to `/api/tinc/client/key/upload` (`action=exchangeFile`). The response
must be HTTP 200, `text/plain`, and a valid gateway Host. The same session continues monitoring
without another login. Time spent downloading and preparing keys counts against the login lease.
The session retains only the profile reference, public fingerprint and parsed gateway parameters
for node preparation. It never writes the token or downloaded ZIP to disk. Check the displayed
gateway subnet, fingerprint and renewal counter. Stopping or leaving the page ends local monitoring.
The separate monitor-only action does not access the key store or upload a key.
Errors never rotate the local key. A timeout/cancellation may follow a server-side write, so retry
uses the same key; this client does not undo a key already accepted by the server. Use a dedicated
Android node: uploading a different device's key to an existing node may affect that device.
This operation does not prove gateway deployment or Tinc handshake and does not start a VPN.
During a slow probe, switch to another app and return. Confirm cancellation is displayed and
the fields are editable. A subsequent probe must not be overwritten by the cancelled result.

Native negative-path tests require an emulator or device:

```text
./gradlew connectedDebugAndroidTest
```

These tests reject invalid FDs and pipes, and check that rejecting a pipe does not close
the borrowed descriptor or invoke the engine launcher. They do not automatically grant
VPN consent or prove TUN/P2P traffic.

## Native descriptor handoff

`NativeTunBridge.handoff` is a worker-thread entry point for a future bundled child process.
It validates a duplicate of the service TUN, creates a fresh abstract Unix listener and supplies
the launcher with a local `@name` for `Device` (with `DeviceType = fd`). The launcher must
return a trusted live child PID without waiting for Tinc initialization. The first peer must
match that PID and the app UID via SO_PEERCRED. The native accept wait is capped at five
seconds. Failure closes the temporary descriptors. The launcher must serialize service teardown
and stop and reap the child on all exit paths, including failure after delivery. A successful
send does not confirm the receiver has started. No child is launched by this APK.

Run the Linux host regression from `apps/android` with a C11 compiler and glibc:

```sh
cc -std=c11 -Wall -Wextra -Werror -Iapp/src/main/cpp app/src/main/cpp/tun_handoff.c \
  app/src/test/cpp/tun_handoff_test.c -o /tmp/tinclink-handoff-test
/tmp/tinclink-handoff-test
```

This uses a pipe and a child process on Linux. It exercises descriptor passing, wrong-PID
rejection, timeout, independent ownership and descriptor counts. Android socket policy,
the real TUN and interoperability with an actual Tinc binary still require device tests.

## Next integration boundary

The future Tinc engine must accept the `VpnService` TUN descriptor without root, protect its
underlying transport sockets from VPN recursion, and close or return descriptor ownership on
every failure path. The current server uses Tinc 1.0.x-compatible router configuration, while
rootless Android file-descriptor support is a Tinc 1.1 capability. Protocol, configuration,
licensing, and real gateway compatibility must be validated before bundling any engine.

Upstream source investigation (not a bundled engine):

- [tinc fd_device.c](https://github.com/gsliepen/tinc/blob/1.1/src/fd_device.c) accepts an FD
  or receives one over a Unix socket, handles raw-IP packets, and closes its owned FD on shutdown.
  A future engine must receive a duplicate with explicit ownership, not the service-owned FD.
- [tinc COPYING](https://github.com/gsliepen/tinc/blob/1.1/COPYING) identifies GPL-2.0-or-later.
  Distribution scope, matching source, notices and dependency licenses need review before
  incorporating the engine. No third-party Tinc/Android app source is copied into this bridge.
- [Android VpnService](https://developer.android.com/reference/android/net/VpnService)
  documents `protect()` for transport sockets. The real engine must protect every created
  transport socket, including reconnects; this one-off probe does not implement that hook.
- [Android 16 KB guidance](https://developer.android.com/guide/practices/page-sizes) notes
  NDK r28 defaults to 16 KB ELF alignment. Native runtime behavior still needs device testing.

Next gates: pin and review a Tinc engine revision and native dependencies; build the engine
for Android; connect the launcher to FD handoff and implement per-socket protection; integrate independent Android
identity/keys and move lease handling into the VPN service; validate handshake against an
isolated 1.0.x gateway.
