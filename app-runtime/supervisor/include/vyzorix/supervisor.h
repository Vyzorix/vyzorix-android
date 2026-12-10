// The app manager: the part of the supervisor that starts, watches and restarts
// apps, with no socket and no event loop of its own.
//
// Separated from `main` so it can be tested on the host. Everything that talks to
// the outside world — spawning, killing, reading the clock, sleeping — goes through
// [Host], so a test drives a fake host and the backoff/lifecycle logic is exercised
// without forking anything.
//
// The rules it implements: fork/exec, autostart, crash
// restart with backoff, and PID validation by start-time token.

#ifndef VYZORIX_SUPERVISOR_H
#define VYZORIX_SUPERVISOR_H

#include <cstdint>
#include <deque>
#include <map>
#include <memory>
#include <string>
#include <vector>

#include "vyzorix/app_http_proxy.h"
#include "vyzorix/app_registry.h"

namespace vsup {

/** How an app exited, as far as the manager cares. */
enum class ExitKind {
    /** Exited on its own with this code. */
    Exited,
    /** Killed by a signal. */
    Signaled,
    /** Not running: no pid record, or the recorded process is gone. */
    NotRunning,
};

/** One immutable app lifecycle or control event, for the console timeline. */
struct AppEvent {
    std::string id;
    std::string type;
    std::string actor;
    std::string detail;
    std::string exitKind;
    std::int64_t atMs = 0;
    std::int64_t nextStartMs = 0;
    int pid = 0;
    int exitCode = 0;
};

/** The last observed exit of an app, for the status read. */
struct LastExit {
    bool present = false;
    std::string kind;
    std::int64_t atMs = 0;
    int code = 0;
};

/** A running app's process, as the manager tracks it. */
struct Running {
    int pid = 0;
    std::uint64_t startTicks = 0;

    /** Monotonic time the process was started, for backoff bookkeeping. */
    std::int64_t startedAtMs = 0;
};

/**
 * The outside world, injected.
 *
 * Every method a test needs to control is here. Production uses the system
 * implementation in `host_system.cpp`; tests use a fake. This is the seam that
 * makes "restart with backoff" testable without waiting on real time or forking
 * real processes.
 */
class Host {
public:
    virtual ~Host() = default;

    /**
     * Spawns `cmd` in `dir` with `env` added to the environment, in its own process
     * group, with stdout/stderr appended to `logPath`.
     *
     * Returns the child's pid, or -1 on failure. The child is **not** waited for;
     * the manager polls [Exited].
     */
    virtual int Spawn(const std::string &cmd, const std::string &dir,
                      const std::map<std::string, std::string> &env,
                      const std::string &logPath) = 0;

    /** True when `pid` has exited; on true, fills `kind` and `code`. */
    virtual bool Exited(int pid, ExitKind *kind, int *code) = 0;

    /** Sends SIGTERM to `pid`'s process group. */
    virtual void Terminate(int pid) = 0;

    /** Kills `pid`'s process group outright. */
    virtual void Kill(int pid) = 0;

    /** The start-time token for `pid`, or 0 when it does not exist. */
    virtual std::uint64_t StartTicks(int pid) = 0;

    /** Monotonic milliseconds. Used for backoff, never for wall-clock time. */
    virtual std::int64_t NowMs() = 0;

    /** Sleeps, interruptibly enough for a supervisor loop. */
    virtual void SleepMs(std::int64_t ms) = 0;
};

/**
 * The lifecycle policy: which apps run, when to restart, when to give up.
 *
 * The manager holds no lock of its own and is not thread-safe: the caller
 * serialises access (the supervisor's loop is single-threaded, and the control
 * socket hands work to it rather than acting directly).
 */
class Manager {
public:
    Manager(vapps::Registry registry, std::string registryPath, std::string logDir,
            std::string metaDir, Host *host);

    /** Starts every app marked `autostart`, skipping ones already running. */
    void StartAutostart();

    /**
     * Starts `name`. Returns false when the app is unknown or the spawn failed.
     *
     * A start clears the app's failure count, because an explicit start is a fresh
     * attempt, not a retry.
     */
    bool Start(const std::string &name, bool explicitStart = false);

    /** Stops `name`: SIGTERM, then SIGKILL if it does not go. Idempotent. */
    bool Stop(const std::string &name);

    /**
     * Adopts processes the *previous* supervisor started.
     *
     * The running table is in memory, so after a restart the supervisor knows
     * nothing about apps that are still alive: it would not reap them, would not
     * restart them on a crash, and `StartAutostart` would spawn a second copy. The
     * registry holds each app's pid record, so a live process whose start ticks still
     * match is adopted back into the table. Call once, before [StartAutostart].
     */
    void AdoptRunning();

    /** Stops then starts. */
    bool Restart(const std::string &name);

    /**
     * Reaps exited apps and schedules restarts.
     *
     * Called from the supervisor's loop. For each app whose process has exited it
     * records the exit, decides whether the app should come back, and if so records
     * the time its next start may run.
     */
    void Poll();

    /** True when the app has a live process (checked, not assumed). */
    bool IsRunning(const std::string &name);

    /** The names of the running apps, sorted. */
    std::vector<std::string> RunningNames();

    const vapps::Registry &registry() const {
        return registry_;
    }

    /**
     * Mutable access, for the control ops that edit the registry (`create`,
     * `remove`). The caller must call [Persist] afterwards: this does not, because a
     * batch of edits should be one write.
     */
    vapps::Registry &mutableRegistry() {
        return registry_;
    }

    const std::string &registryPath() const {
        return registryPath_;
    }

    /** The log file for `name`. */
    std::string LogPathFor(const std::string &name) const;

    /** The metadata directory: `meta/`, beside `logs/`. */
    [[nodiscard]] const std::string &metaDir() const {
        return metaDir_;
    }

    /**
     * Starts a proxy for `name`'s app, or stops the one it has.
     *
     * Returns false when the app is unknown, has no port, or the proxy was refused —
     * a non-loopback bind with no token. The refusal reason is written to `error` so
     * the operator sees why rather than just "failed".
     */
    bool Expose(const std::string &name, const std::string &bind, const std::string &token,
                std::string *error);

    /** Stops `name`'s proxy, if it has one. Returns whether one was stopped. */
    bool Unexpose(const std::string &name);

    /** The bind address `name`'s proxy is listening on, or empty when not exposed. */
    [[nodiscard]] std::string ExposedAddress(const std::string &name) const;

    /**
     * Starts the proxies for every app the metadata says is exposed.
     *
     * Called at startup: an exposed app stays exposed across a supervisor restart,
     * because the metadata is on disk. Without this, a reboot would silently drop
     * every expose.
     */
    void StartExposed();

    /** The registry as JSON, for `app-list --json`. */
    std::string RegistryJson() const {
        return registry_.ToJson();
    }

    /** The runtime snapshot: state, start age, restarts, last exit, exposure. */
    std::string StatusJson();

    /** One app's event timeline, newest first, capped and cursor-aware. */
    std::string EventsJson(const std::string &name, int limit, const std::string &before);

    /** The app's plain env and its secret names, never secret values. */
    std::string EnvJson(const std::string &name);

    /** Replaces an app's plain env and persists the registry. */
    bool SetEnv(const std::string &name, const std::map<std::string, std::string> &env);

    /** Writes the registry. Called after any change to a pid record. */
    void Persist() const;

    /**
     * True when the registry file differs from what this manager holds in memory.
     *
     * The control loop calls it after an inotify event: after the manager's own write
     * the two match, so the event is skipped; an operator's edit makes them differ,
     * so the reload runs. Without it, a control op that writes the registry (a stop)
     * is reloaded and StartAutostart restarts the app the operator just stopped.
     */
    [[nodiscard]] bool RegistryOnDiskDiffers() const;

    /**
     * Re-reads the registry from disk, keeping running state.
     *
     * Used by the inotify path: a manifest changed, so the set of apps may have.
     * Running processes are left alone — a registry edit must not kill an app.
     */
    void Reload();

    /**
     * Rotates any app log that has grown past the cap.
     *
     * Called from [Poll], so it costs one `stat` per running app per tick. The child
     * holds the log descriptor and the supervisor never sees its writes, so this is
     * the only place a runaway log can be bounded — an app that prints in a loop
     * would otherwise fill `/data` and take the device with it.
     */
    void RotateLogs();

private:
    vapps::Registry registry_;
    std::string registryPath_;
    std::string logDir_;
    std::string metaDir_;
    Host *host_;

    /** Live processes, keyed by app name. */
    std::map<std::string, Running> running_;

    /**
     * Live proxies, keyed by app name.
     *
     * Owned here rather than by the control server: the proxy outlives a client, and
     * an expose is a property of the app, not of the connection that requested it.
     */
    std::map<std::string, std::unique_ptr<vproxy::Proxy>> proxies_;

    /**
     * Consecutive crash count per app, independent of whether it is running.
     *
     * Separate from [running_] on purpose: the count has to survive the moment a
     * process is reaped, which is exactly when `running_` loses the entry. Keeping
     * it here is what makes the backoff actually grow instead of resetting to the
     * first step on every restart.
     */
    std::map<std::string, int> failures_;

    /** Apps waiting out a backoff, keyed by name: the time the next start may run. */
    std::map<std::string, std::int64_t> backoffUntil_;

    /** The last observed exit per app, for the status read. */
    std::map<std::string, LastExit> lastExit_;

    /** Restarts since the last explicit start, per app. */
    std::map<std::string, int> restarts_;

    /** Bounded in-memory event timeline per app. */
    std::map<std::string, std::deque<AppEvent>> events_;

    /** Monotonic sequence used to keep event ids unique across a restart. */
    std::uint64_t eventSeq_ = 0;

    /** Appends one event to the ring and the JSONL store. */
    void RecordEvent(const std::string &name, const std::string &type, const std::string &actor,
                     const std::string &detail, int pid = 0, const std::string &exitKind = "",
                     int exitCode = 0, std::int64_t nextStartMs = 0);

    /** Loads the persisted timeline at construction. */
    void LoadEvents();

    /** The per-app event file. */
    std::string EventsPathFor(const std::string &name) const;
};

/** The backoff schedule, exposed so the test and the doc agree on it. */
std::int64_t BackoffMsFor(int failures);

/** The number of consecutive failures after which an app is left stopped. */
constexpr int kMaxFailures = 5;

/** How long a process must run to count as "started cleanly" and reset backoff. */
constexpr std::int64_t kHealthyRunMs = 10'000;

} // namespace vsup

#endif // VYZORIX_SUPERVISOR_H
