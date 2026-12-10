// Unit tests for the control protocol's request handler.
//
// `HandleRequest` is pure — a JSON string in, a JSON string out — so the op
// semantics are pinned here without a socket or a process. The one that matters
// most is `expose`: refusing a non-loopback bind without a token is the difference
// between "reachable on this phone" and "reachable by everyone on the hotspot", and
// it is a refusal, not a warning, so it is tested as one.

#include <cstdlib>
#include <fstream>
#include <iostream>
#include <set>
#include <string>
#include <sys/stat.h>

#include <unistd.h>

#include "vyzorix/app_registry.h"
#include "vyzorix/control.h"
#include "vyzorix/supervisor.h"
#include "vyzorix/vyzorix_json.h"

using namespace vsup;

namespace {

int failures = 0;

void Check(bool condition, const std::string &what) {
    if (!condition) {
        std::cerr << "FAIL: " << what << "\n";
        failures++;
    }
}

/** A manager over a temp registry, with a host that spawns nothing. */
class NullHost : public Host {
public:
    int Spawn(const std::string &, const std::string &, const std::map<std::string, std::string> &,
              const std::string &) override {
        const int pid = next_++;
        alive_.insert(pid);

        return pid;
    }

    bool Exited(int pid, ExitKind *kind, int *code) override {
        if (alive_.count(pid) == 0) {
            *kind = ExitKind::NotRunning;
            *code = 0;

            return true;
        }
        *kind = ExitKind::Exited;
        *code = 0;

        return false;
    }

    // A well-behaved app dies on SIGTERM, so Stop() does not have to wait out its
    // grace period. Without this the stop path polls until the deadline, which in a
    // test with a frozen clock is forever.
    void Terminate(int pid) override {
        alive_.erase(pid);
    }
    void Kill(int pid) override {
        alive_.erase(pid);
    }

    std::uint64_t StartTicks(int pid) override {
        return alive_.count(pid) != 0 ? static_cast<std::uint64_t>(pid) : 0;
    }

    // Advances on every read, so any deadline in the code under test is reachable.
    std::int64_t NowMs() override {
        return now_++;
    }
    void SleepMs(std::int64_t ms) override {
        now_ += ms;
    }

private:
    int next_ = 100;
    std::set<int> alive_;
    std::int64_t now_ = 0;
};

struct Fixture {
    NullHost host;
    std::string base = "/tmp/vyzorix-control-test-" + std::to_string(::getpid());
    std::string path = base + "/apps.json";
    std::string dir = base;
    Manager manager;

    Fixture() : manager(vapps::Registry(), path, base, base, &host) {
        ::mkdir(base.c_str(), 0755);
        ::unlink(path.c_str());

        vapps::App app;
        app.name = "flasher";
        app.cmd = "sleep 1000";
        app.port = 3000;
        app.autostart = false;
        app.env["A"] = "1";
        manager.mutableRegistry().Upsert(app);
        manager.Persist();
    }

    ~Fixture() {
        ::unlink(path.c_str());
        ::rmdir(base.c_str());
    }

    std::string Request(const std::string &json) {
        return HandleRequest(&manager, json);
    }

    /** True when the reply says ok. */
    static bool IsOk(const std::string &reply) {
        const vjson::Value parsed = vjson::Parse(reply);
        const vjson::Value *ok = parsed.Find("ok");

        return ok != nullptr && ok->boolean;
    }

    static std::string ErrorText(const std::string &reply) {
        const vjson::Value parsed = vjson::Parse(reply);
        const vjson::Value *error = parsed.Find("error");

        return error != nullptr && error->IsString() ? error->string : std::string();
    }
};

// --------------------------------------------------------------------------

void TestPing() {
    Fixture f;

    Check(Fixture::IsOk(f.Request("{\"op\":\"ping\"}")), "ping is ok");
}

void TestUnknownOpIsRefused() {
    Fixture f;

    const std::string reply = f.Request("{\"op\":\"frobnicate\",\"name\":\"flasher\"}");
    Check(!Fixture::IsOk(reply), "an unknown op is refused, not ignored");
    Check(Fixture::ErrorText(reply).find("unknown op") != std::string::npos,
          "the error names the unknown op");
}

void TestMissingOpIsRefused() {
    Fixture f;

    Check(!Fixture::IsOk(f.Request("{}")), "a request with no op is refused");
}

void TestMalformedRequestIsRefused() {
    Fixture f;

    Check(!Fixture::IsOk(f.Request("{not json")), "malformed JSON is refused");
}

void TestNamedOpsRequireAName() {
    Fixture f;

    for (const char *op : {"start", "stop", "restart", "logs", "env", "create", "expose"}) {
        const std::string reply = f.Request(std::string("{\"op\":\"") + op + "\"}");
        Check(!Fixture::IsOk(reply), std::string(op) + " without a name is refused");
    }
}

void TestListReturnsTheRegistry() {
    Fixture f;

    const std::string reply = f.Request("{\"op\":\"list\"}");
    Check(Fixture::IsOk(reply), "list is ok");
    Check(reply.find("flasher") != std::string::npos, "list includes the app");
    Check(reply.find("\"port\":3000") != std::string::npos, "list includes the port");
}

void TestStartStopRestart() {
    Fixture f;

    Check(Fixture::IsOk(f.Request("{\"op\":\"start\",\"name\":\"flasher\"}")), "start is ok");
    Check(Fixture::IsOk(f.Request("{\"op\":\"stop\",\"name\":\"flasher\"}")), "stop is ok");
    Check(Fixture::IsOk(f.Request("{\"op\":\"restart\",\"name\":\"flasher\"}")), "restart is ok");

    const std::string unknown = f.Request("{\"op\":\"start\",\"name\":\"nope\"}");
    Check(!Fixture::IsOk(unknown), "starting an unknown app is refused");
}

void TestEnvReturnsTheAppEnvironment() {
    Fixture f;

    const std::string reply = f.Request("{\"op\":\"env\",\"name\":\"flasher\"}");
    Check(Fixture::IsOk(reply), "env is ok");
    Check(reply.find("\"A\":\"1\"") != std::string::npos, "env carries the app's variables");
}

void TestCreateAndRemove() {
    Fixture f;

    const std::string created =
        f.Request("{\"op\":\"create\",\"name\":\"newapp\",\"cmd\":\"sleep 5\",\"port\":8080,"
                  "\"autostart\":true,\"dir\":\"" +
                  f.dir + "/newapp\"}");
    Check(Fixture::IsOk(created), "create is ok");
    Check(f.manager.registry().Find("newapp") != nullptr, "create added the app");

    const vapps::App *app = f.manager.registry().Find("newapp");
    Check(app->port == 8080, "create kept the port");
    Check(app->autostart, "create kept autostart");
    Check(app->dir == f.dir + "/newapp", "create kept the directory");

    // create makes the app's directory, so a following start can chdir into it.
    Check(::access(app->dir.c_str(), F_OK) == 0, "create made the app directory");

    Check(!Fixture::IsOk(f.Request("{\"op\":\"create\",\"name\":\"x\"}")),
          "create without a cmd is refused");

    Check(Fixture::IsOk(f.Request("{\"op\":\"remove\",\"name\":\"newapp\"}")), "remove is ok");
    Check(f.manager.registry().Find("newapp") == nullptr, "remove removed the app");
    Check(!Fixture::IsOk(f.Request("{\"op\":\"remove\",\"name\":\"newapp\"}")),
          "removing a missing app is refused");
}

void TestCreatePersists() {
    Fixture f;

    f.Request("{\"op\":\"create\",\"name\":\"persisted\",\"cmd\":\"sleep 5\",\"dir\":\"" + f.dir +
              "/persisted\"}");

    // Re-read from disk: a create that only changed memory would be lost on the
    // next restart, which is the whole point of the registry being a file.
    const vapps::Registry reloaded = vapps::Registry::Load(f.path);
    Check(reloaded.Find("persisted") != nullptr, "create survived a reload from disk");
}

void TestExposeRefusesNonLoopbackWithoutToken() {
    Fixture f;

    // The security requirement. 0.0.0.0 is every interface, so this must be a
    // refusal, not a warning.
    const std::string reply =
        f.Request("{\"op\":\"expose\",\"name\":\"flasher\",\"bind\":\"0.0.0.0\"}");
    Check(!Fixture::IsOk(reply), "expose on 0.0.0.0 without a token is refused");
    Check(Fixture::ErrorText(reply).find("token") != std::string::npos,
          "the refusal explains that a token is required");
}

void TestExposeAllowsNonLoopbackWithToken() {
    Fixture f;

    const std::string reply = f.Request(
        "{\"op\":\"expose\",\"name\":\"flasher\",\"bind\":\"0.0.0.0\",\"token\":\"s3cret\"}");
    Check(Fixture::IsOk(reply), "expose on 0.0.0.0 with a token is allowed");
}

void TestExposeAllowsLoopbackWithoutToken() {
    Fixture f;

    // The default bind needs no token: it is reachable only from the phone itself.
    const std::string reply = f.Request("{\"op\":\"expose\",\"name\":\"flasher\"}");
    Check(Fixture::IsOk(reply), "expose on the loopback needs no token");
    Check(reply.find("127.0.0.1:") != std::string::npos, "the reply names the URL");
}

void TestLogsReturnsTheTail() {
    Fixture f;

    // Write a log for the app, then read it back through the protocol.
    const std::string logPath = f.manager.LogPathFor("flasher");
    {
        std::ofstream out(logPath);
        out << "line one\nline two\n";
    }

    const std::string reply = f.Request("{\"op\":\"logs\",\"name\":\"flasher\"}");
    Check(Fixture::IsOk(reply), "logs is ok");
    Check(reply.find("line two") != std::string::npos, "logs returns the content");

    ::unlink(logPath.c_str());
}

void TestLogsOnAMissingLogIsEmptyNotAnError() {
    Fixture f;

    // An app that has never run has no log. That is not a failure.
    ::unlink(f.manager.LogPathFor("flasher").c_str());
    const std::string reply = f.Request("{\"op\":\"logs\",\"name\":\"flasher\"}");
    Check(Fixture::IsOk(reply), "a missing log is an empty result, not an error");
}

void TestFsOps() {
    Fixture f;
    const std::string root = f.dir + "/fsroot";
    ::mkdir(root.c_str(), 0755);

    Check(Fixture::IsOk(
              f.Request("{\"op\":\"fs.mkdir\",\"path\":\"" + root + "/sub\",\"recursive\":true}")),
          "fs.mkdir creates a tree");

    const std::string file = root + "/note.txt";
    Check(Fixture::IsOk(f.Request("{\"op\":\"fs.write\",\"path\":\"" + file +
                                  "\",\"data\":\"aGVsbG8gd29ybGQ=\",\"truncate\":true}")),
          "fs.write writes base64");

    const std::string list = f.Request("{\"op\":\"fs.list\",\"path\":\"" + root + "\"}");
    Check(Fixture::IsOk(list), "fs.list is ok");
    Check(list.find("note.txt") != std::string::npos, "fs.list includes the file");
    Check(list.find("sub") != std::string::npos, "fs.list includes the directory");

    const std::string stat = f.Request("{\"op\":\"fs.stat\",\"path\":\"" + file + "\"}");
    Check(Fixture::IsOk(stat), "fs.stat is ok");
    Check(stat.find("\"size\":11") != std::string::npos, "fs.stat reports the size");
    Check(stat.find("\"type\":\"file\"") != std::string::npos, "fs.stat reports the type");

    const std::string read = f.Request("{\"op\":\"fs.read\",\"path\":\"" + file + "\"}");
    Check(Fixture::IsOk(read), "fs.read is ok");
    Check(read.find("aGVsbG8gd29ybGQ=") != std::string::npos, "fs.read returns the bytes");
    Check(read.find("\"eof\":true") != std::string::npos, "fs.read reports eof");

    Check(!Fixture::IsOk(f.Request("{\"op\":\"fs.read\",\"path\":\"" + root + "\"}")),
          "fs.read refuses a directory");

    const std::string renamed = file + ".bak";
    Check(Fixture::IsOk(f.Request("{\"op\":\"fs.rename\",\"from\":\"" + file + "\",\"to\":\"" +
                                  renamed + "\"}")),
          "fs.rename is ok");
    Check(::access(renamed.c_str(), F_OK) == 0, "fs.rename moved the file");

    Check(Fixture::IsOk(
              f.Request("{\"op\":\"fs.remove\",\"path\":\"" + root + "\",\"recursive\":true}")),
          "fs.remove removes a tree");
    Check(::access(root.c_str(), F_OK) != 0, "fs.remove removed the directory");

    Check(!Fixture::IsOk(f.Request("{\"op\":\"fs.list\",\"path\":\"/proc\"}")),
          "fs.list refuses a pseudo-filesystem");
    Check(!Fixture::IsOk(f.Request("{\"op\":\"fs.read\",\"path\":\"/etc/../etc/passwd\"}")),
          "fs.read refuses traversal");
    Check(!Fixture::IsOk(f.Request("{\"op\":\"fs.read\",\"path\":\"" + root + "\"}")),
          "fs.read refuses a missing path");
}


std::string FsWrite(Fixture &f, const std::string &path, const std::string &base64,
                    const std::string &extra = "") {
    return f.Request("{\"op\":\"fs.write\",\"path\":\"" + path + "\",\"data\":\"" + base64 +
                     "\",\"truncate\":true" + extra + "}");
}

void TestFsWriteIsAtomicAndChecksPrecondition() {
    Fixture f;
    const std::string root = f.dir + "/atomicroot";
    ::mkdir(root.c_str(), 0755);
    const std::string file = root + "/note.txt";

    Check(Fixture::IsOk(FsWrite(f, file, "aGVsbG8=")), "fs.write creates the file");

    const std::string good = FsWrite(f, file, "d29ybGQ=", ",\"expectedSize\":5");
    Check(Fixture::IsOk(good), "fs.write accepts a matching size precondition");

    const std::string conflict = FsWrite(f, file, "eA==", ",\"expectedSize\":4");
    Check(!Fixture::IsOk(conflict), "fs.write refuses a stale size precondition");
    Check(Fixture::ErrorText(conflict).find("conflict") != std::string::npos,
          "the conflict is named");

    const std::string list = f.Request("{\"op\":\"fs.list\",\"path\":\"" + root + "\"}");
    Check(list.find("vyzorix-tmp") == std::string::npos, "no temp file is left behind");
}

void TestFsSecretNeedsConfirmation() {
    Fixture f;
    const std::string root = f.dir + "/secrets";
    ::mkdir(root.c_str(), 0755);
    const std::string env = root + "/.env";

    Check(Fixture::IsOk(FsWrite(f, env, "U0VDUkVUPWdv", ",\"confirm\":true")),
          "a secret file can be created with confirmation");

    const std::string list = f.Request("{\"op\":\"fs.list\",\"path\":\"" + root + "\"}");
    Check(list.find("\"secret\":true") != std::string::npos, "fs.list flags the secret");

    const std::string denied = f.Request("{\"op\":\"fs.read\",\"path\":\"" + env + "\"}");
    Check(!Fixture::IsOk(denied), "fs.read refuses a secret without confirmation");
    Check(Fixture::ErrorText(denied).find("secret") != std::string::npos,
          "the refusal names the secret policy");

    const std::string allowed =
        f.Request("{\"op\":\"fs.read\",\"path\":\"" + env + "\",\"confirm\":true}");
    Check(Fixture::IsOk(allowed), "fs.read allows a confirmed secret");

    const std::string copyDenied = f.Request("{\"op\":\"fs.copy\",\"from\":\"" + env +
                                             "\",\"to\":\"" + root + "/copy.env\"}");
    Check(!Fixture::IsOk(copyDenied), "fs.copy refuses an unconfirmed secret");
}

void TestFsCopyCopiesBytes() {
    Fixture f;
    const std::string root = f.dir + "/copyroot";
    ::mkdir(root.c_str(), 0755);
    const std::string src = root + "/src.txt";
    const std::string dst = root + "/dst.txt";

    Check(Fixture::IsOk(FsWrite(f, src, "aGVsbG8=")), "fs.write creates the copy source");

    Check(Fixture::IsOk(f.Request("{\"op\":\"fs.copy\",\"from\":\"" + src + "\",\"to\":\"" +
                                  dst + "\"}")),
          "fs.copy copies a file");

    const std::string read = f.Request("{\"op\":\"fs.read\",\"path\":\"" + dst + "\"}");
    Check(Fixture::IsOk(read) && read.find("aGVsbG8=") != std::string::npos,
          "fs.copy preserves the bytes");

    Check(!Fixture::IsOk(f.Request("{\"op\":\"fs.copy\",\"from\":\"" + src + "\",\"to\":\"" +
                                   dst + "\"}")),
          "fs.copy refuses to overwrite without the flag");
    Check(Fixture::IsOk(f.Request("{\"op\":\"fs.copy\",\"from\":\"" + src + "\",\"to\":\"" +
                                  dst + "\",\"overwrite\":true}")),
          "fs.copy overwrites with the flag");
}

void TestFsShellAndManagerAgreeOnPaths() {
    Fixture f;
    const std::string root = f.dir + "/conform";
    ::mkdir(root.c_str(), 0755);
    const std::string file = root + "/a.txt";
    const std::string dir = root + "/d";
    ::mkdir(dir.c_str(), 0755);
    {
        std::ofstream out(file);
        out << "hello\n";
    }
    ::symlink("d", (root + "/linkdir").c_str());
    ::symlink("a.txt", (root + "/linkfile").c_str());

    const std::string corpus[] = {file, dir, root + "/linkdir", root + "/linkfile",
                                  root + "/missing"};

    for (const std::string &path : corpus) {
        const bool shellExists = std::system(("test -e '" + path + "'").c_str()) == 0;
        const bool shellDir = std::system(("test -d '" + path + "'").c_str()) == 0;

        const std::string reply = f.Request("{\"op\":\"fs.stat\",\"path\":\"" + path + "\"}");
        const bool managerExists = Fixture::IsOk(reply);
        Check(shellExists == managerExists, "shell and manager agree on existence: " + path);
        if (managerExists) {
            const bool managerDir = reply.find("\"type\":\"dir\"") != std::string::npos;
            Check(shellDir == managerDir, "shell and manager agree on directory type: " + path);
        }
    }
}

} // namespace

int main() {
    TestPing();
    TestUnknownOpIsRefused();
    TestMissingOpIsRefused();
    TestMalformedRequestIsRefused();
    TestNamedOpsRequireAName();
    TestListReturnsTheRegistry();
    TestStartStopRestart();
    TestEnvReturnsTheAppEnvironment();
    TestCreateAndRemove();
    TestCreatePersists();
    TestExposeRefusesNonLoopbackWithoutToken();
    TestExposeAllowsNonLoopbackWithToken();
    TestExposeAllowsLoopbackWithoutToken();
    TestLogsReturnsTheTail();
    TestLogsOnAMissingLogIsEmptyNotAnError();
    TestFsOps();
    TestFsWriteIsAtomicAndChecksPrecondition();
    TestFsSecretNeedsConfirmation();
    TestFsCopyCopiesBytes();
    TestFsShellAndManagerAgreeOnPaths();

    if (failures == 0) {
        std::cout << "control_test: all checks passed\n";

        return 0;
    }

    std::cerr << "control_test: " << failures << " failure(s)\n";

    return 1;
}
