package com.vyzorix.container.runtime

import android.content.Context
import com.vyzorix.capability.PtyRequest
import com.vyzorix.container.ProotLauncher
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the `runsc` command line and the OCI bundle it runs.
 *
 * ## runsc runs natively — there is no proot here
 *
 * `runsc` is a **static Go binary** (ELF `ET_EXEC`, no interpreter), so Android can
 * exec it directly. An earlier revision wrapped it in proot "so it could load the
 * Debian tree"; that was wrong twice: runsc needs no such thing, and proot would put
 * a second syscall interceptor underneath a runtime whose whole job is intercepting
 * syscalls. Measured on an API 33 emulator: `runsc --version` runs from app storage
 * with nothing wrapped around it.
 *
 * The container's own userland still comes from the Debian rootfs — the gofer serves
 * it to the Sentry, which is what the sandbox is for.
 *
 * ## Why these flags, in this shape
 *
 * Each of these was required by a measured failure on the emulator, not chosen:
 *
 *  * `--platform=ptrace` — there is no `/dev/kvm` to open.
 *  * `--network=host` — gVisor's netstack would give the sandbox a network with no
 *    route off the device; host mode joins the app's.
 *  * `--ignore-cgroups` — Android has no `/dev/cpuset/<id>/cpuset.cpus` for runsc to
 *    configure, and it fails the boot without this.
 *  * the `cgroup` mount in the spec — `dockerd` exits with "Devices cgroup isn't
 *    mounted" without it.
 *  * the capability set, `CAP_SYS_RESOURCE` included — without it runc cannot raise
 *    `NPROC`/`NOFILE` above their maxima and dies with "error setting rlimit type 6".
 *  * no `pid` namespace — the kernel has none, and a container that shares the app's
 *    PID namespace is still a container.
 *
 * ## Where the bundle and state live
 *
 * App storage, not the overlay: runsc is native, so it needs ordinary writable paths
 * rather than the container's view of them. The overlay is for the container.
 */
object RunscLauncher {
    const val BINARY_IN_CONTAINER = "/usr/lib/vyzorix/runsc/runsc"

    /** podman's CLI, which also serves the Docker API (see [engineArgs]). */
    const val PODMAN_IN_CONTAINER = "/usr/bin/podman"
    const val DOCKER_SOCKET_IN_CONTAINER = "/var/run/docker.sock"
    const val DOCKER_LOG_IN_CONTAINER = "/var/log/dockerd.log"

    /**
     * The shell's container id, stable so `runsc kill`/`list` can find it by name.
     *
     * There is no second id for docker: the daemon runs *inside* this sandbox rather
     * than as its own runsc container, because the shell is the only process the
     * service starts.
     */
    const val SHELL_CONTAINER_ID = "vyzorix-shell"

    /** The runsc binary, from the container tier. */
    fun binary(context: Context): File = ContainerTier.runsc(context)

    /** The directory holding the OCI bundle. Native runsc needs an ordinary path. */
    fun bundleDir(context: Context): File = File(context.filesDir, "runsc/bundle")

    /** The directory holding runsc's own state, beside the bundle. */
    fun stateDir(context: Context): File = File(context.filesDir, "runsc/state")

    /**
     * The engine started inside the sandbox when docker is enabled.
     *
     * **podman, not dockerd.** dockerd starts fine here but cannot unpack image
     * layers: its layer helper re-executes into a chroot and calls
     * `unshare(CLONE_NEWNS)`, which the sandbox refuses, so every pull dies with
     * "failed to register layer: Error creating mount namespace before pivot".
     *
     * podman unpacks in process, and `podman system service` speaks the **Docker
     * API** on a unix socket — so the `docker` CLI works unchanged, `docker run -v`
     * included. Measured on an API 33 emulator: `docker info` reports
     * `Server: 4.3.1 driver=vfs` and `docker run -v /etc:/hostetc busybox cat
     * /hostetc/debian_version` prints `12.15`.
     *
     * `--storage-driver=vfs` because overlay2 wants a real overlayfs under the data
     * root, which the sandbox does not provide; vfs copies whole layers, which is
     * slower and the only driver that works.
     */
    fun engineArgs(): List<String> =
        listOf(
            PODMAN_IN_CONTAINER,
            "--storage-driver=vfs",
            "system",
            "service",
            "--time=0",
            "unix://$DOCKER_SOCKET_IN_CONTAINER",
        )

    /** What the docker CLI inside the container needs to find the daemon. */
    fun dockerEnv(): List<String> = listOf("DOCKER_HOST=unix://$DOCKER_SOCKET_IN_CONTAINER")

    /**
     * The `runsc` half of the command line.
     *
     * `--platform=ptrace` because there is no KVM: ptrace intercepts syscalls from
     * outside, which is slower than the KVM platform and the only one that runs on a
     * device where the app cannot open `/dev/kvm`.
     *
     * `--network=host` because the sandbox joins the device's network namespace. The
     * alternative, gVisor's own netstack, gives the sandbox a stack with no route off
     * the device, and docker is told not to build a bridge on top of it.
     *
     * `--TESTONLY-unsafe-nonroot` when the process is an app uid, which is always on a
     * stock device: there are no capabilities to chroot, mount or create namespaces
     * with, so runsc skips those steps and stands the sandbox up in the caller's
     * namespaces. Measured on the API 33 emulator: an app uid boots a sandbox and runs
     * a dynamically linked shell to exit status 0. It is emulation without isolation,
     * and the flag is named accordingly.
     */
    fun runscArgs(
        context: Context,
        containerId: String,
        unprivileged: Boolean = RuntimeProbe.unprivileged(),
    ): List<String> =
        buildList {
            add(binary(context).absolutePath)
            if (unprivileged) {
                // An app uid has no capabilities and the kernel has no user namespaces,
                // so runsc stands the sandbox up in the caller's namespaces. That is
                // syscall emulation, not isolation — the flag's name says so.
                add("--TESTONLY-unsafe-nonroot")
            }
            add("--platform=ptrace")
            add("--network=host")
            // Android has no /dev/cpuset/<id>/cpuset.cpus for runsc to configure.
            add("--ignore-cgroups")
            add("--root=" + stateDir(context).absolutePath)
            add("run")
            add("--bundle=" + bundleDir(context).absolutePath)
            add(containerId)
        }

    /**
     * The OCI runtime spec for one process.
     *
     * `root.path` is `/`: the sandbox's root is the same Debian tree proot is already
     * presenting, so the container's files are the sandbox's files and no copy is made.
     *
     * `/tmp` is deliberately **not** mounted over. The bridge socket is bound at
     * `/tmp/android.sock`, so a fresh tmpfs there would hide the socket and every API
     * call from inside the container would fail with ENOENT — the exact failure this
     * launcher exists to avoid.
     */
    fun ociSpec(
        rootPath: String,
        args: List<String>,
        env: List<String>,
        workingDir: String,
        binds: List<String> = emptyList(),
    ): JSONObject {
        val mounts =
            JSONArray()
                .put(mount("proc", "/proc", "proc"))
                .put(mount("tmpfs", "/dev", "tmpfs", "nosuid", "strictatime", "mode=755"))
                .put(mount("devpts", "/dev/pts", "devpts", "nosuid", "noexec", "newinstance"))
                .put(mount("tmpfs", "/dev/shm", "tmpfs", "nosuid", "noexec", "mode=1777"))
                .put(mount("sysfs", "/sys", "sysfs", "nosuid", "noexec", "nodev"))
                // Without a cgroup filesystem here, dockerd exits at startup with
                // "Devices cgroup isn't mounted" on Android.
                .put(
                    mount(
                        "cgroup",
                        "/sys/fs/cgroup",
                        "cgroup",
                        "nosuid",
                        "noexec",
                        "nodev",
                        "relatime",
                    ),
                )

        // The proot bind set, so the sandbox presents the same tree the supervisor
        // (and therefore the file manager) sees. `/dev`, `/proc` and `/sys` are the
        // runtime's own mounts and are skipped; everything else is the container's
        // data and configuration.
        for (bind in bindMounts(binds)) {
            val options =
                buildList {
                    add(if (bind.recursive) "rbind" else "bind")
                    add(if (bind.readOnly) "ro" else "rw")
                }
            mounts.put(mount("bind", bind.destination, bind.source, options[0], options[1]))
        }

        return JSONObject()
            .put("ociVersion", "1.0.2")
            .put(
                "process",
                JSONObject()
                    .put("terminal", true)
                    .put("user", JSONObject().put("uid", 0).put("gid", 0))
                    .put("args", JSONArray(args))
                    .put("env", JSONArray(env))
                    .put("cwd", workingDir)
                    .put("capabilities", capabilitySet()),
            ).put("root", JSONObject().put("path", rootPath).put("readonly", false))
            .put("hostname", "vyzorix")
            .put("mounts", mounts)
            .put(
                "linux",
                JSONObject()
                    // No `network` namespace: `--network=host` joins the device's, and
                    // declaring one here would have runsc create a second, empty stack.
                    .put(
                        "namespaces",
                        JSONArray(
                            listOf(
                                // No `pid`: Android is built without CONFIG_PID_NS, so
                                // asking for one makes clone(2) fail with EINVAL and the
                                // sandbox exits with an exec error. The container shares
                                // the app's PID namespace — the trade this runtime makes.
                                JSONObject().put("type", "ipc"),
                                JSONObject().put("type", "uts"),
                                JSONObject().put("type", "mount"),
                            ),
                        ),
                    ).put("maskedPaths", JSONArray(listOf("/proc/kcore", "/proc/timer_list")))
                    .put("readonlyPaths", JSONArray(listOf("/proc/bus", "/proc/fs"))),
            )
    }

    /**
     * Writes the bundle for [args] and returns its host directory.
     *
     * The write is not atomic and does not need to be: the bundle is rewritten before
     * every `runsc run`, and a half-written `config.json` is a sandbox that refuses to
     * start with a parse error rather than one that starts with the wrong settings.
     */
    fun writeBundle(
        context: Context,
        args: List<String>,
        env: List<String>,
        workingDir: String,
    ): File {
        val dir = bundleDir(context).apply { mkdirs() }
        File(dir, "config.json").writeText(
            ociSpec(
                rootPath = ContainerTier.root(context).absolutePath,
                args = args,
                env = env,
                workingDir = workingDir,
                binds = ProotLauncher.binds(context),
            ).toString(2),
        )

        return dir
    }

    /**
     * Translates proot's bind syntax (`host` or `host:container`) into OCI mounts.
     *
     * `/dev`, `/proc` and `/sys` are dropped: the runtime mounts its own, and binding
     * the host's over them would either fail or hand the sandbox kernel interfaces it
     * should not see. A directory is `rbind`; a single file (the bridge socket, DNS)
     * is `bind`, because `rbind` on a file is not portable. The device's read-only
     * trees under `/android` are mounted `ro`.
     */
    internal fun bindMounts(binds: List<String>): List<BindMount> =
        binds.mapNotNull { entry ->
            val separator = entry.indexOf(':')
            val source = if (separator >= 0) entry.substring(0, separator) else entry
            val destination = if (separator >= 0) entry.substring(separator + 1) else entry
            if (destination in PSEUDO_BINDS) return@mapNotNull null

            BindMount(
                source = source,
                destination = destination,
                readOnly = destination == "/android" || destination.startsWith("/android/"),
                recursive = File(source).isDirectory,
            )
        }

    /** One bind mount, in the shape the conformance test compares. */
    internal data class BindMount(
        val source: String,
        val destination: String,
        val readOnly: Boolean,
        val recursive: Boolean,
    )

    private val PSEUDO_BINDS = setOf("/dev", "/proc", "/sys")

    /**
     * The capabilities the sandbox's processes get.
     *
     * `CAP_SYS_RESOURCE` is the one that is easy to miss: runc raises `NPROC` and
     * `NOFILE` above their inherited maxima on start, and gVisor refuses to raise a
     * hard limit without it — reported as "error setting rlimit type 6: operation not
     * permitted", which reads as a gVisor defect rather than a missing capability.
     */
    private fun capabilitySet(): JSONObject {
        val caps =
            JSONArray(
                listOf(
                    "CAP_CHOWN",
                    "CAP_DAC_OVERRIDE",
                    "CAP_FOWNER",
                    "CAP_FSETID",
                    "CAP_KILL",
                    "CAP_SETGID",
                    "CAP_SETUID",
                    "CAP_SETFCAP",
                    "CAP_SETPCAP",
                    "CAP_NET_BIND_SERVICE",
                    "CAP_NET_RAW",
                    "CAP_NET_ADMIN",
                    "CAP_SYS_CHROOT",
                    "CAP_SYS_ADMIN",
                    "CAP_SYS_RESOURCE",
                    "CAP_MKNOD",
                    "CAP_AUDIT_WRITE",
                ),
            )

        return JSONObject()
            .put("bounding", caps)
            .put("effective", caps)
            .put("permitted", caps)
            .put("inheritable", caps)
            .put("ambient", caps)
    }

    /**
     * The environment the process sees **inside** the sandbox.
     *
     * Unlike the proot path there is no `env -i` step, so this list *is* the
     * environment — which means the bridge token belongs here and not in the outer
     * one, where runsc would inherit it and `ps` could show it.
     */
    fun innerEnv(
        token: String,
        identityJson: String?,
        docker: Boolean,
        tmux: Boolean,
    ): List<String> =
        buildList {
            add("HOME=/root")
            add("TERM=xterm-256color")
            add("LANG=C.UTF-8")
            add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            add(
                "${ProotLauncher.NODE_OPTIONS_ENV}=" +
                    "--import ${ProotLauncher.NODE_PRELUDE_IN_CONTAINER}",
            )
            add("${ProotLauncher.BRIDGE_SOCKET_ENV}=${ProotLauncher.BRIDGE_SOCKET_IN_CONTAINER}")
            add("${ProotLauncher.BRIDGE_TOKEN_ENV}=$token")
            if (identityJson != null) add("${ProotLauncher.SESSION_ENV}=$identityJson")
            // tmux needs the same TMUX_TMPDIR fix the proot path documents: its
            // compiled default ends in a slash and the realpath(3) behind it fails.
            if (tmux) add("TMUX_TMPDIR=${ProotLauncher.TMUX_TMPDIR_IN_CONTAINER}")
            if (docker) addAll(dockerEnv())
        }

    /**
     * The process the sandbox runs: a login shell, optionally with docker started first.
     *
     * The engine is started by the same process rather than by a second one because
     * the shell is the only thing the service starts; a daemon nobody supervises is
     * worse than one started here. The trade is that it is not restarted if it dies —
     * stated here rather than hidden, and [DOCKER_LOG_IN_CONTAINER] is where to look.
     */
    fun shellProcess(
        tmuxSession: String?,
        docker: Boolean,
    ): List<String> {
        val shell =
            if (tmuxSession != null) {
                listOf(
                    ProotLauncher.TMUX_BINARY,
                    "new-session",
                    "-A",
                    "-s",
                    tmuxSession,
                    "/bin/bash",
                    "--login",
                )
            } else {
                listOf("/bin/bash", "--login")
            }

        if (!docker) return shell

        val daemon =
            buildList {
                addAll(engineArgs())
                add(">$DOCKER_LOG_IN_CONTAINER")
                add("2>&1")
                add("&")
            }

        // `exec` so the shell replaces `sh` and keeps the PTY's session leader; without
        // it the terminal's window size and signals go to a process that is only
        // waiting for the shell.
        return listOf("/bin/sh", "-c", (daemon + listOf("exec") + shell).joinToString(" "))
    }

    /**
     * The full request to run a login shell inside a gVisor sandbox.
     *
     * runsc is exec'd natively. The sandbox root is the container tier (the same tree
     * the proot supervisor uses when this runtime is in effect), and the proot bind
     * list is mounted into it so both see one filesystem.
     */
    fun loginShellRequest(
        context: Context,
        token: String,
        workingDir: String = "/root",
        tmuxSession: String? = null,
        identityJson: String? = null,
        docker: Boolean = false,
    ): PtyRequest {
        val env = innerEnv(token, identityJson, docker, tmux = tmuxSession != null)
        writeBundle(context, shellProcess(tmuxSession, docker), env, workingDir)

        return PtyRequest(
            executable = binary(context).absolutePath,
            arguments = runscArgs(context, SHELL_CONTAINER_ID),
            // Nothing wrapped around it: runsc is static and reads no environment.
            environment = emptyList(),
        )
    }

    private fun mount(
        type: String,
        destination: String,
        source: String,
        vararg options: String,
    ): JSONObject =
        JSONObject()
            .put("destination", destination)
            .put("type", type)
            .put("source", source)
            .put("options", JSONArray(listOf(*options)))
}
