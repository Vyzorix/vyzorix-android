# Container runtime: proot or gVisor

How the container executes, how the choice is toggled, and why docker needs the
second option.

## The problem this solves

The container runs on **proot**, which is a path translator: it rewrites paths and
fakes uid 0. It does not provide a kernel. `mount(2)` returns `EPERM`, and so does
everything built on it.

That is fine for apt, git, node and a shell — and it is the only reason a container
works at all inside an unprivileged Android app. It is not fine for docker:
`dockerd` needs a mount namespace it can populate, a place to unpack image layers,
and a network stack it can decline to manage.

The usual workaround on a rooted device is to mount a FUSE overlay from an `adb`
shell. A service has no `adb` shell, which is what makes this a feature and not an
user instruction.

## The layering

```
Android app process (app uid on stock, root if available)
└── runsc                 static Go binary, exec'd natively — no proot
    └── Sentry            gVisor's user-space kernel
        └── podman        unpacks images in-process, runs OCI containers
            └── busybox   with `-v /etc:/hostetc` mounted by gVisor
```

**There is no proot in this path.** `runsc` is a static binary and Android execs it
directly; an earlier revision wrapped it in proot on the theory that it needed the
Debian tree to load, which was wrong twice over — and proot would have put a second
syscall interceptor underneath the one whose whole job is intercepting syscalls.

`runsc` runs with `--platform=ptrace` (no `/dev/kvm` to open), `--network=host` (gVisor's
netstack has no route off the device), `--ignore-cgroups` (Android has no
`/dev/cpuset/<id>/cpuset.cpus`), and `--TESTONLY-unsafe-nonroot` when the process is an
app uid — which on a stock device it always is.

## Prerequisites

Every row is a failure that was measured, not a guess.

| Requirement | Checked by | If missing |
|:--|:--|:--|
| `runsc` at `/usr/lib/vyzorix/runsc/runsc` in the rootfs | `RuntimeProbe` | `runsc is not installed in the rootfs` |
| The binary actually runs | `runsc --version` | `runsc is installed but did not run: …` |
| `--TESTONLY-unsafe-nonroot` when the process is not root | the launcher | `unable to run a rootless container without userns` |
| `--ignore-cgroups` | the launcher | `cannot set up cgroup … /dev/cpuset/…` |
| A `cgroup` mount at `/sys/fs/cgroup` | the OCI spec | `dockerd: Devices cgroup isn't mounted` |
| `CAP_SYS_RESOURCE` in the capability set | the OCI spec | `error setting rlimit type 6: operation not permitted` |
| No `pid` namespace in the spec | the OCI spec | `error creating mount namespace before pivot` |

Android has `cgroup mnt net uts` under `/proc/self/ns` and nothing else: `CONFIG_USER_NS`
and `CONFIG_PID_NS` are not set in the kernel. That is why the launcher passes
`--TESTONLY-unsafe-nonroot` on an app uid: runsc then skips namespace creation, the
chroot and the capability work, and stands the sandbox up in the caller's namespaces.
The probe reports which mode is in effect (`unprivileged` in the API) instead of
refusing, because both modes run.

`runsc` is not in the core rootfs; it ships in the opt-in container tier.

The probe does **not** boot a sandbox: that costs seconds and a sandbox's worth of
memory, which a status call must not spend.

## The toggle

### Configuration

`filesDir/runtime/container-runtime.json`:

```json
{ "runtime": "proot", "docker": false }
```

A file rather than SharedPreferences because everything else this app persists is a
file under `filesDir`, readable from inside the container for diagnosis. Writes are
atomic (write beside, rename over), so a crash mid-write leaves the previous choice.

Reads never throw and never guess. An unreadable, truncated, or unknown file is the
**default** (`proot`), because that is the only setting guaranteed to work everywhere.
An unknown runtime name is treated as corruption, not as a request for the default: a
server sending `gvisor` (the product's older name) must not look like it succeeded.

### API

Both are bridge APIs, reachable from the container as `wruntime` / `wruntime set`.

**`container_runtime`** — read-only. No args.

| Field | Meaning |
|:--|:--|
| `runtime` | what was asked for |
| `runtimeEffective` | what a shell would start on right now |
| `docker`, `dockerActive` | the request, and whether it will actually happen |
| `fellBack` | true when `runtimeEffective` ≠ `runtime` |
| `available`, `reason` | the probe's verdict, in a sentence a user can act on |
| `runscVersion`, `runscPath` | what was found |
| `bundlePath`, `statePath`, `settingsPath` | where the pieces are |
| `dockerArgs` | the daemon flags, so "why no bridge" is answerable from the API |

**`container_runtime_set`** — write. Args `runtime` (`proot`/`runsc`) and/or `docker`
(`true`/`false`); at least one is required. Returns the read shape plus `changed` and
`restartRequired`.

## On-demand assets, and the one-call toggle

Nothing about docker ships in the APK. Three artifacts are fetched from the public
release when the runtime is switched on, and installed in order:

| Step | Asset | Installs to |
|:--|:--|:--|
| 1 | the container rootfs (core tier) | `files/rootfs` |
| 2 | `runsc-<abi>.tar.gz` (~15 MB) | `<rootfs>/usr/lib/vyzorix/runsc` |
| 3 | `docker-<abi>.tar.gz` (~40 MB) | `<rootfs>/usr/bin`, `/etc/containers`, `/usr/share/containers` |
| 4 | the setting | `files/runtime/container-runtime.json` |

The setting is written **last**, so a failed download never leaves a device
configured for a runtime it cannot start. Each fetch is verified against a SHA-256
baked into the build, and an empty checksum disables the asset rather than fetching
it unverified.

### From inside the device

```bash
vyzorix container_runtime_set runtime=runsc docker=true
vyzorix container_runtime            # provisioning.state: running → ready
```

`container_runtime` reports `provisioning: {state, step, done, error}` and
`provisioningSupported`. The supervisor and every shell are pinned to the rootfs
chosen at service start; the next service start uses the new runtime.

### From the server

The same provisioning is reachable as an estate operation, because a user has no
shell on the device:

```
PUT  /v1/device/:imei/docker   {"enabled": true}    → 202, dispatchId
GET  /v1/device/:imei/docker                        → state: pending|provisioning|ready|failed|disabled
```

The server dispatches `DOCKER_ENABLE` / `DOCKER_DISABLE` through the signed command
plane; the device runs the four steps and reports the result, which the read half
returns verbatim (including the failed step). The deploy CLI wraps both:

```bash
vyzorix docker --device DEV on      # waits until the server reports ready
vyzorix docker --device DEV status
vyzorix docker --device DEV off
```

## Failure policy

Two different rules, on purpose.

*Setting* is **fail-closed**. Enabling `runsc` on a device that cannot run it is
refused with the probe's own sentence, and nothing is written. Accepting it would
leave the shell falling back to proot while the caller believed docker was on.

*Running* is **fail-open, and reported**. If a device is already configured for `runsc`
and the binary later disappears (a rootfs reinstall), the shell opens on proot rather
than not opening at all. `fellBack` and `reason` say so, which is the difference
between a degraded device and a mysterious one.

The supervisor and every shell are pinned to the rootfs chosen at service start, so
the file manager and the shell cannot disagree about which tree they are on. The new
runtime takes effect on the next service start; the API reports `restartRequired`
rather than restarting behind the caller's back.

## The docker specifics

`dockerd` is started with four refusals, each a feature the sandbox does not have:

| Flag | Why |
|:--|:--|
| `--storage-driver=vfs` | overlay2 wants a real overlayfs under `/var/lib/docker`; vfs copies whole layers. Slower and hungrier, and the only driver that works without the host cooperating. |
| `--iptables=false`, `--ip6tables=false` | docker would rewrite the host's netfilter rules. It cannot, and trying is what makes dockerd exit at startup with an opaque error. |
| `--bridge=none`, `--ip-forward=false` | no bridge to create, nothing to forward; containers use the host namespace the sandbox joined. |

Two details that are easy to get wrong and are asserted in tests:

- **`/tmp` is not mounted over** in the OCI spec. The bridge socket is bound at
  `/tmp/android.sock`; a fresh tmpfs there would hide it and every API call from
  inside the container would fail with `ENOENT`.
- **No `network` namespace** is declared, because `--network=host` joins the device's.
  Declaring one would have runsc create a second, empty stack.

The daemon is started by the same process that starts the shell
(`dockerd … & exec bash --login`), because the shell is the only process the service
starts. The trade: dockerd is not restarted if it dies. Its log is
`/var/log/dockerd.log`.

## What the tests assert

`tests/android-core/unit/...`, enforced by `./gradlew gate`:

- runsc is exec'd **natively** — the executable is the binary itself, proot appears
  nowhere, and nothing is passed in the outer environment;
- the argv carries `--platform=ptrace`, `--network=host`, `--ignore-cgroups`, and the
  state and bundle paths, which live in app storage rather than the overlay;
- the bridge token rides in the sandbox environment and never in argv;
- the OCI spec does not mount `/tmp` (the bridge socket lives there), mounts
  `/sys/fs/cgroup`, roots the sandbox at the Debian tree, and declares no `pid`,
  `network` or `user` namespace;
- the capability set carries `CAP_SYS_RESOURCE` and `CAP_SYS_ADMIN` in all five sets;
- the docker flags above, and that `dockerd` is backgrounded before `exec`;
- the store's corruption, unknown-name and atomic-write behaviour;
- the probe's two refusals — no binary, and a binary that does not run — each with the
  reason a user can act on; and that an app uid is *available* but reported as
  unprivileged, while uid 0 is not;
- the launcher passes `--TESTONLY-unsafe-nonroot` for an app uid and not for root;
- the API: refusals write nothing, acceptance becomes effective, and a deleted binary
  is reported as a fallback rather than as success.

## Measured on the emulator: it runs

Android 13 (API 33) x86_64 emulator, Debian 12 rootfs, run as root:

```
$ runsc --platform=ptrace --network=host --ignore-cgroups --root=… run --bundle=… vyz
12.15                                   # /etc/debian_version
Linux vyz 4.19.0-gvisor #1 SMP …        # gVisor's own kernel
Docker version 20.10.24+dfsg1           # docker CLI
podman version 4.3.1
```

and the thing the feature exists for:

```
$ podman run --rm --network=host --ulimit nofile=1024:1024 \
      -v /etc:/hostetc:z docker.io/library/busybox cat /hostetc/debian_version
host /etc/debian_version = 12.15
```

A bind mount, inside a container, inside gVisor, on Android.

### The `docker` CLI works, on podman's engine

dockerd starts, but it cannot unpack image layers here: its layer helper re-executes
into a chroot and calls `unshare(CLONE_NEWNS)`, and every pull dies with

```
failed to register layer: Error creating mount namespace before pivot
```

That is not something the launcher can work around — it is inside docker's own image
path. podman unpacks in process, and `podman system service` serves the **Docker API**
on a unix socket, so the `docker` CLI is unchanged:

```
$ docker info --format 'Server: {{.ServerVersion}} driver={{.Driver}}'
Server: 4.3.1 driver=vfs

$ docker run --rm --network=host -v /etc:/hostetc busybox cat /hostetc/debian_version
12.15
```

So the launcher starts `podman system service --time=0 unix:///var/run/docker.sock`
when docker is enabled, and sets `DOCKER_HOST` to it. `docker run -v` is a bind mount
performed by gVisor.

### The gVisor fork

Patches in `VinnsEdesigner/gvisor` (master; `ANDROID.md` describes them in order):

1. an absent `/proc/self/{uid,gid}_map` is the identity mapping, not an error;
2. `startInNS` skips namespaces the kernel lacks, and `MaybeRunAsRoot` says so
   instead of returning `EINVAL`;
3. every capability-gated step on the non-root path is skipped under
   `--TESTONLY-unsafe-nonroot` — `SetupRootFS`, the chroot, cap resolution/apply, the
   pidfd probe, `chown` of stdios;
4. the Sentry's own seccomp filter is not installed in non-root mode. It is a
   whitelist whose default action is `SECCOMP_RET_KILL_PROCESS`; the non-root path
   takes syscalls the root-mode policy does not cover, and the first one killed the
   sandbox with `SIGSYS` and no log. (This was the "Android's seccomp policy" red
   herring: the audit code `0x80000000` is gVisor's own default action.)
5. the gofer serves the bundle rootfs by path in non-root mode. It is not chrooted
   there, so the hardcoded `mountPath: "/"` served the *device* root instead, and
   DirectFS got no host FD — reported as `creating root file system: invalid
   argument`.

## Without root: works, without isolation

Verified on the API 33 emulator as an ordinary app (`u0_a126`, `CapEff 0`, no user
namespace, app-domain SELinux), with the launcher's exact flags and OCI spec and a
dynamically linked glibc `/bin/sh` in the rootfs:

```
$ run-as com.vyzorix.agent sh -c 'cd files/rt && ./runsc \
    --TESTONLY-unsafe-nonroot --platform=ptrace --network=host --ignore-cgroups \
    --root=$PWD/state run --bundle=$PWD/bundle dbg'
dyn-ok
W sandbox.go:3174] sandbox "dbg" exited with status 0
```

What was required was in gVisor, not in the app: the capability-gated setup steps are
skipped, the Sentry's own seccomp filter is not installed, and the gofer serves the
bundle rootfs by path. The details are in `ANDROID.md` in the fork.

Docker itself works in that sandbox: `podman system service` inside it, the `docker`
CLI pointed at the socket, `docker pull busybox`, `docker run busybox echo`, and
`docker run -v /hostetc:/hostetc busybox cat /hostetc/marker` all succeed, exit 0.
The one requirement is `--network=host` on the inner container: podman's default CNI
network wants iptables, which the sandbox does not provide.

What this is **not** is a boundary. Without user namespaces the sandbox shares the
app's namespaces and root, so an escape lands at the app's uid. It is gVisor's syscall
emulation with the app's own privileges: containers work, isolation does not. The
`container_runtime` API reports this as `unprivileged: true` so the caller is not
misled.

Root remains better where it is available: the same binary, without the flag, keeps
gVisor's host-side setup and the Sentry's seccomp filter.

## Follow-ups

1. An optional rootfs tier carrying `runsc`, so the probe can succeed on a device
   that never had it.
2. Supervision for `dockerd` — a restart policy, or a supervisor entry, instead of a
   single backgrounded process.
3. `wruntime` reporting the sandbox state (`runsc list`) once a sandbox has been
   started at least once.
