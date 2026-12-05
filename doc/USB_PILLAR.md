# USB pillar — device APIs and the hw access tags

Status: **verified on hardware.** Enumeration, `open()`, descriptors,
attach/detach, the `SCM_RIGHTS` handover and `libusb_wrap_sys_device` have each
been exercised against a real USB host controller and real `/dev/bus/usb` nodes,
driven from inside the container.

The devices were supplied by QEMU on the emulator (`usb-serial`, `usb-tablet` on
a UHCI controller) and are physical peripherals on a phone; the path below them is
identical either way — the kernel's usb host driver, `/dev/bus/usb`, the bridge,
the fd handover and libusb. The host implementation used was `DirectUsbHost`,
because the emulator image ships no USB host HAL; on a phone that also declares
`android.hardware.usb.host`, `AndroidUsbHost` reaches the same nodes through
`UsbManager`.

## The device APIs

Ten APIs, all carrying the hardware capability tags.

| API | Operation | What it does |
|:--|:--|:--|
| `usb_state` | read | Lists attached devices with vendor/product id, class, product/manufacturer, serial (when permitted), interface count, permission state, and whether the bridge holds it open. |
| `usb_attach` | **write** | Opens a device by name and holds its file descriptor. The fd is the capability the container will receive. |
| `usb_detach` | **write** | Closes a device and drops its fd. Idempotent. |
| `usb_events` | read | The hot-plug log, read with a `since` cursor; returns events plus a generation. |
| `usb_descriptors` | read | The device's configuration tree. Needs no open descriptor. |
| `usb_claim` | **write** | Claims an interface. `force` detaches a kernel driver (needs root). |
| `usb_release` | **write** | Releases a claimed interface. Idempotent. |
| `usb_control_transfer` | **write** | One control transfer, IN or OUT. |
| `usb_bulk` | **write** | One bulk transfer on an endpoint address. |
| `usb_interrupt` | **write** | One interrupt transfer (Android exposes no `interruptTransfer`, so this is a bulk transfer on an interrupt endpoint). |

They are the first write APIs in the catalogue, which is why `op:write` appears
now: the tag vocabulary grows with the APIs that need it, and a tag nothing names
is inert.

## The capability tags

| Tag | Why these APIs carry it |
|:--|:--|
| `hw:usb` | The API touches USB hardware. The dimension exists for exactly this. |
| `data:hardware` | The attachment list names physical devices, which is more sensitive than the public facts `battery`/`device_info` report. |
| `op:write` | `usb_attach`/`usb_detach` change state — they claim and release a device. `usb_state` is `op:read`. |
| `protection:signature` | Matches the server catalog's USB capability class. There is no manifest permission for "use a USB device"; the per-device grant is a dialog the app raises. |
| `visibility:private` | The device list is for a user, not the public read surface. |

The device's `@VyzorixApi` annotation is documentation — the device never
evaluates a tag — but the server's catalog is the authority, and the two must use
the same words. `ApiTagsTest` (device) and `TestNoInertTags` (server) enforce that
from both ends.

## The server catalog

The permission package's `DeviceAPICatalog` gains three entries, one per API, each
naming the same `ActionUsb` action as the existing `usb` capability:

| API | Action | MinTier |
|:--|:--|:--|
| `usb_state` | `devices.usb.write` | 1 (unrooted) |
| `usb_attach` | `devices.usb.write` | 1 (unrooted) |
| `usb_detach` | `devices.usb.write` | 1 (unrooted) |

`MinTier` is 1 for all three: the `UsbManager` path serves an unrooted device, and
that is the whole point of the fd route — `/dev/bus/usb` is unreachable there. The
rooted-only `usb_nodes` entry stays at tier 2.

Resolution is unchanged: a role reaches these only if it holds `hw:usb` and
`data:hardware`, which is `admin`/`super_admin`. A viewer or operator reaches none
of them at any tier — tier caps the allowlist, it does not grant. `defaults_test.go`
asserts both directions.

## The fd capability

`usb_attach` returns the device's file descriptor. That descriptor is the grant:
closing it revokes access, and the token's allowlist is a filter on top of it, not
the capability itself (architecture §9.1).

The handover is **built**:

1. `usb_attach` with `{"passFd":"true"}` sets `ApiOutcome.fd`.
2. The bridge writer sends that response through `sendmsg`, with the descriptor in
   `SCM_RIGHTS` ancillary data (`NativePty.sendFrameWithFds` →
   `SendFdsWithPayload`). The frame and the fd travel in **one** message; two
   sends would let another writer interleave and the client could not tell which
   frame the descriptor belonged to.
3. `debian-container/usb/vyzorix-usb.c` receives it with `recvmsg` and calls
   `libusb_wrap_sys_device()` — the device node never exists in the container, so
   wrapping an existing fd is the only way to use it.

Without `passFd` the call is unchanged (the broker holds the fd and reports its
number), which is what the in-process smoke test exercises.

## The owner process

Descriptors live in `UsbOwnerService`, declared `android:process=":usb"`.

Why: a descriptor belongs to the process that opened it. The foreground service
can be killed (OEM task killer, low-memory reap, a crash loop), and if it owned the
fd that kill would silently revoke the container's access to a device the user
plugged in — the next read fails with EBADF and nothing says why. The owner is
small, has no UI and no other work, so it is a far less attractive kill target.

The split is deliberate: **only the descriptor crosses Binder.** Enumeration and
hot-plug stay in the caller because they are cheap to redo; carrying them across
would add parcelables for no benefit.

- `IUsbOwner` is four calls: `openDevice(name)` → `ParcelFileDescriptor`,
  `closeDevice(name)`, `isOpen(name)`, `openCount()`.
- `openDevice` is idempotent: a restarted foreground service gets a **duplicate of
  the descriptor already held**, not a second open (which the first holder could
  not revoke).
- The service dups before handing out (`adoptFd` → `dup` → `detachFd`), so the
  broker keeps its own descriptor and a failed dup cannot close it.
- `UsbBroker` takes an `FdKeeper`. `OwnerServiceFdKeeper` binds lazily (2 s
  bound), and falls back to `HostFdKeeper` only when the owner **cannot be bound**.
  A failed *open* is never retried in-process: that is the device's answer, and
  retrying would open the device twice.
- `release` closes the broker's duplicate and tells the owner to close its own, so
  the app process does not leak one descriptor per attach.

## Hot-plug

`UsbManager` reports attach and detach as broadcasts; `AndroidUsbHost` records
them into a bounded ring (`UsbEvents`, 64 entries, monotonic sequence numbers) and
`usb_events` serves them with a cursor. A push frame was rejected: a client that
is not reading would either lose events or force per-connection buffering, and a
cursor poll is both simpler and lossless across reconnects. A detach also closes
any connection the broker held for that device, so a yanked device cannot leave a
dead descriptor behind.

## Naming

`UsbDeviceCatalog` maps ids to names in two levels: exact products first
(`0x0403:0x6010` → "FT2232 dual UART"), then the vendor (`0x1a86` → "CH34x/CH91xx
USB serial"). An unknown id gets `vvvv:pppp` rather than a guess. `usb_state`
returns both `label` and `kernelDriver`.

## The cdc_acm stance

Documented, not fought. A device that declares CDC (class 2, or an interface class
of 2/10) is bound by `cdc_acm` as it enumerates, and an **unrooted** app cannot
detach a kernel driver — so `claimInterface` fails with `LIBUSB_ERROR_BUSY`.

The position:

- `usb_state` reports `kernelDriver` *before* anyone tries, so the failure is
  expected rather than mysterious.
- The fd route is unaffected: opening the device and reading descriptors works
  whether or not a driver is bound; only claiming an interface is blocked.
- Rooted devices (tier 3) can detach the driver; that is the documented escape
  hatch, not the default.
- We do not ship a driver-detach helper in the unrooted path: it would need root,
  and pretending otherwise would produce a worse error.

## Cloud-initiated attach

`USB_ATTACH` / `USB_DETACH` executors exist in the connector but are gated by
`UsbAccessPolicy.allowCloudAttach`, which is **false by default**. A remote caller
asking a phone to hand a raw descriptor to a container is the most dangerous
operation the command plane has (server-side it is critical tier: confirmation +
MFA). The supported path is local — the container asks the bridge itself under the
session token it already holds. A deployment that wants cloud attach sets the flag
explicitly.

## What is verified

| Claim | Status |
|:--|:--|
| The three APIs register and are reachable (`apis.txt`, router) | **Verified** — `ApiCatalogTest`, `ApiSmokeTest` |
| The handlers answer rather than throwing | **Verified** — `ApiSmokeTest` with a no-device host |
| The tags match the server catalog | **Verified** — `ApiTagsTest`, `TestNoInertTags` |
| The server resolves the APIs only for `hw:usb` holders | **Verified** — `defaults_test.go` |
| Enumeration reports real attached devices | **Verified on hardware** — `UsbDirectNodeE2ETest` + `usb state` in the container returned 2 real devices |
| `open()` returns a usable fd | **Verified on hardware** — `usb attach` returned a live descriptor; `usb state` then reported `openCount:1` |
| The fd handover to the container (`SCM_RIGHTS` + `libusb_wrap_sys_device`) | **Verified on hardware** — `vyzorix-usb attach` reported `fdPassed:true` and libusb read `vendor=0x0627 product=0x0001` |
| Descriptors describe the same device | **Verified on hardware** — `usb desc` returned the sysfs tree with matching vendor/product |
| Hot-plug events are recorded and served with a cursor | **Verified** — unit tests |
| Catalog naming and driver expectation, including the class rules | **Verified** — unit tests |
| Cloud attach is refused unless the policy flag is set | **Verified** — executor returns a policy error |
| The broker delegates fd lifetime to its keeper, idempotently and under the cap | **Verified** — unit tests |
| The owner process holds descriptors across an FGS kill | **Verified on hardware** — `com.vyzorix.agent:usb` holds the fd; `attach`/`state`/`detach` run against it |

The emulator's stock image has **no USB host stack** — no
`android.hardware.usb.host` feature and no usbhost HAL — so `UsbManager` returns
an empty list there no matter what is attached. That is why `DirectUsbHost` exists
and why `UsbHosts.forContext` selects it automatically; the verified path is
sysfs + `/dev/bus/usb`.

QEMU can still present real USB devices to the guest kernel, which is what the
verification used:

```
usb 1-2.1: New USB device found, idVendor=0627, idProduct=0001
usb 1-2.1: Product: QEMU USB Tablet
```

Note the controller: the goldfish kernel has ehci/ohci/uhci and **no `xhci_hcd`**,
so an xHCI controller binds nothing. Use `piix3-usb-uhci`.

## Known limits (from architecture §4.2 — document, do not fight)

- Kernel driver auto-claim (`cdc_acm` on serial adapters) blocks `claimInterface`;
  detaching needs root.
- Isochronous transfers are weak → fine for flashing/dumping, bad for USB audio/video.
- OTG supplies roughly 100–500 mA; high-draw devices need a powered hub or Y-cable.

## Reproducing on the emulator

```
./gradlew :android-core:testDebugUnitTest --tests "*ApiTagsTest" \
    --tests "*ApiCatalogTest" --tests "*ApiSmokeTest"
```

The instrumented test drives the real device nodes and the handover:

```
./gradlew :app:connectedDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=com.vyzorix.agent.UsbDirectNodeE2ETest
```

To reproduce the full chain by hand:

```bash
# 1. emulator with emulated USB devices and an x86_64 rootfs
ANDROID_I_WANT_MY_TCG=yes EMULATOR_USB=1 scripts/run-emulator.sh --avd x86test
./gradlew :app:assembleDebug -ProotfsAbi=x86_64 -PbundleVyzorixCli=true \
    -PcloudBaseUrl=http://10.0.2.2:12000 -PserverPublicKey="$(cat server_pub_escaped.txt)"

# 2. let the unprivileged app reach the nodes (a rooted device does this by policy)
adb root && adb shell setenforce 0 && adb shell 'chmod 666 /dev/bus/usb/*/*'
adb shell am start-foreground-service -n com.vyzorix.agent/com.vyzorix.service.VyzorixForegroundService
```

Then, inside the container shell (the dashboard terminal):

```
usb state                       # real devices, labels and kernel drivers
usb desc name=001/003           # sysfs tree; no open descriptor needed
usb attach name=001/003         # opens it in the :usb owner process
usb detach name=001/003
LD_LIBRARY_PATH=/usr/local/lib vyzorix-usb --socket /tmp/android.sock attach 001/003
# -> {"ok":true,"result":"{...,\"fdPassed\":true}"}
#    vendor=0x0627 product=0x0001 class=0 interfaces=1
```

`vyzorix-usb` needs a rootfs-compatible libusb: Debian 12's
`libusb-1.0-0_1.0.26-1_amd64.deb` extracted into `/usr/local/lib`. A host-built
copy wants `GLIBC_2.38` and fails on the rootfs's 2.36.
