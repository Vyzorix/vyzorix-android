# USB pillar — device APIs and the hw access tags

Status: **built end to end; the hardware path is unverified.** Enumeration, the
fd handover and `libusb_wrap_sys_device` can only be confirmed on a real device
with an OTG adapter, because the emulator exposes no USB host devices. This
records what is built, what is proven, and what still needs hardware.

## The device APIs

Three APIs, all carrying the hardware capability tags.

| API | Operation | What it does |
|:--|:--|:--|
| `usb_state` | read | Lists attached devices with vendor/product id, class, product/manufacturer, serial (when permitted), interface count, permission state, and whether the bridge holds it open. |
| `usb_attach` | **write** | Opens a device by name and holds its file descriptor. The fd is the capability the container will receive. |
| `usb_detach` | **write** | Closes a device and drops its fd. Idempotent. |
| `usb_events` | read | The hot-plug log, read with a `since` cursor; returns events plus a generation. |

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

## What is verified, and what is not

| Claim | Status |
|:--|:--|
| The three APIs register and are reachable (`apis.txt`, router) | **Verified** — `ApiCatalogTest`, `ApiSmokeTest` |
| The handlers answer rather than throwing | **Verified** — `ApiSmokeTest` with a no-device host |
| The tags match the server catalog | **Verified** — `ApiTagsTest`, `TestNoInertTags` |
| The server resolves the APIs only for `hw:usb` holders | **Verified** — `defaults_test.go` |
| Enumeration reports real attached devices | **Not verified** — needs hardware |
| `openDevice()` returns a usable fd, and it survives to a control transfer | **Not verified** — needs hardware |
| The fd handover to the container (`SCM_RIGHTS` + `libusb_wrap_sys_device`) | **Built**; unverified on hardware |
| Hot-plug events are recorded and served with a cursor | **Verified** — unit tests |
| Catalog naming and driver expectation, including the class rules | **Verified** — unit tests |
| Cloud attach is refused unless the policy flag is set | **Verified** — executor returns a policy error |
| The broker delegates fd lifetime to its keeper, idempotently and under the cap | **Verified** — unit tests |
| The owner process holds descriptors across an FGS kill | **Not verified** — needs a device (Binder + real fd) |

The emulator has only root hubs (`/sys/bus/usb/devices` shows `usb1`–`usb3`, no
peripherals), so `usb_state` returns an empty list there. That is the correct
answer, not a bug — but it means the hardware path is untested until a device with
an OTG adapter is available.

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

For the on-device path, `:app`'s `ApiLiveE2ETest` calls `usb_state` through the
container like every other API; it will report `{"devices":[],"count":0}` on an
emulator.
