// Filesystem operations — see fs.h.

#include "vyzorix/fs.h"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <vector>

#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace vfs {
namespace {

constexpr std::size_t kDefaultReadBytes = 64 * 1024;
constexpr std::size_t kMaxReadBytes = 256 * 1024;
constexpr std::size_t kMaxWriteBytes = 256 * 1024;
constexpr std::size_t kMaxListEntries = 4096;

std::string Quote(const std::string &raw) {
    return "\"" + vjson::Escape(raw) + "\"";
}

std::string ReplyOk(const std::string &resultJson) {
    return std::string("{\"ok\":true,\"result\":") + resultJson + "}";
}

std::string ReplyError(const std::string &message) {
    return std::string("{\"ok\":false,\"error\":") + Quote(message) + "}";
}

std::string StringArg(const vjson::Value &request, const char *key) {
    const vjson::Value *value = request.Find(key);

    return value != nullptr && value->IsString() ? value->string : std::string();
}

std::int64_t NumberArg(const vjson::Value &request, const char *key, std::int64_t fallback) {
    const vjson::Value *value = request.Find(key);
    if (value == nullptr || value->type != vjson::Value::Type::Number) {
        return fallback;
    }

    return static_cast<std::int64_t>(value->number);
}

bool BoolArg(const vjson::Value &request, const char *key, bool fallback) {
    const vjson::Value *value = request.Find(key);
    if (value == nullptr || value->type != vjson::Value::Type::Bool) {
        return fallback;
    }

    return value->boolean;
}

std::string BaseName(const std::string &path) {
    if (path == "/") {
        return "/";
    }

    const std::size_t slash = path.find_last_of('/');

    return slash == std::string::npos ? path : path.substr(slash + 1);
}

std::string Join(const std::string &dir, const std::string &name) {
    if (dir.empty() || dir == "/") {
        return "/" + name;
    }
    if (dir.back() == '/') {
        return dir + name;
    }

    return dir + "/" + name;
}

const char *TypeName(mode_t mode) {
    if (S_ISDIR(mode)) return "dir";
    if (S_ISREG(mode)) return "file";
    if (S_ISLNK(mode)) return "symlink";
    if (S_ISSOCK(mode)) return "socket";
    if (S_ISCHR(mode)) return "char";
    if (S_ISBLK(mode)) return "block";
    if (S_ISFIFO(mode)) return "fifo";

    return "other";
}

std::string ModeString(mode_t mode) {
    char buffer[8];
    std::snprintf(buffer, sizeof(buffer), "%04o", static_cast<unsigned>(mode & 07777));

    return buffer;
}

bool IsPseudo(const std::string &path) {
    return path == "/proc" || path.rfind("/proc/", 0) == 0 || path == "/sys" ||
           path.rfind("/sys/", 0) == 0 || path == "/dev" || path.rfind("/dev/", 0) == 0;
}

std::string ValidatePath(const std::string &path) {
    if (path.empty()) {
        return "path is required";
    }
    if (path[0] != '/') {
        return "path must be absolute";
    }

    std::size_t start = 0;
    while (start < path.size()) {
        const std::size_t slash = path.find('/', start);
        const std::string component =
            path.substr(start, slash == std::string::npos ? std::string::npos : slash - start);
        if (component == "..") {
            return "path traversal is refused";
        }
        if (slash == std::string::npos) {
            break;
        }
        start = slash + 1;
    }

    if (IsPseudo(path)) {
        return "pseudo-filesystems are not browsable";
    }

    return std::string();
}

int Base64Value(char c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;

    return -1;
}

std::string Base64Encode(const std::string &in) {
    static const char kAlphabet[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    std::string out;
    out.reserve(((in.size() + 2) / 3) * 4);

    std::size_t i = 0;
    while (i + 2 < in.size()) {
        const unsigned n = (static_cast<unsigned char>(in[i]) << 16) |
                           (static_cast<unsigned char>(in[i + 1]) << 8) |
                           static_cast<unsigned char>(in[i + 2]);
        out.push_back(kAlphabet[(n >> 18) & 63]);
        out.push_back(kAlphabet[(n >> 12) & 63]);
        out.push_back(kAlphabet[(n >> 6) & 63]);
        out.push_back(kAlphabet[n & 63]);
        i += 3;
    }

    if (i < in.size()) {
        unsigned n = static_cast<unsigned char>(in[i]) << 16;
        if (i + 1 < in.size()) {
            n |= static_cast<unsigned char>(in[i + 1]) << 8;
        }
        out.push_back(kAlphabet[(n >> 18) & 63]);
        out.push_back(kAlphabet[(n >> 12) & 63]);
        out.push_back(i + 1 < in.size() ? kAlphabet[(n >> 6) & 63] : '=');
        out.push_back('=');
    }

    return out;
}

bool Base64Decode(const std::string &in, std::string *out) {
    out->clear();
    unsigned buffer = 0;
    int bits = 0;

    for (char c : in) {
        if (c == '=' || c == '\n' || c == '\r' || c == ' ') {
            continue;
        }
        const int value = Base64Value(c);
        if (value < 0) {
            return false;
        }
        buffer = (buffer << 6) | static_cast<unsigned>(value);
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            out->push_back(static_cast<char>((buffer >> bits) & 0xff));
        }
    }

    return true;
}

bool EnsureDir(const std::string &path) {
    if (path.empty()) {
        return true;
    }

    std::string built;
    std::size_t start = 0;
    if (path[0] == '/') {
        built = "/";
        start = 1;
    }

    while (start <= path.size()) {
        const std::size_t slash = path.find('/', start);
        const std::string component =
            path.substr(start, slash == std::string::npos ? std::string::npos : slash - start);

        if (!component.empty()) {
            if (!built.empty() && built.back() != '/') {
                built.push_back('/');
            }
            built += component;

            if (::mkdir(built.c_str(), 0755) != 0 && errno != EEXIST) {
                return false;
            }
        }

        if (slash == std::string::npos) {
            break;
        }
        start = slash + 1;
    }

    return true;
}

bool RemoveTree(const std::string &path, std::string *error) {
    struct stat st;
    if (::lstat(path.c_str(), &st) != 0) {
        *error = std::string("cannot stat ") + path + ": " + std::strerror(errno);

        return false;
    }

    if (!S_ISDIR(st.st_mode) || S_ISLNK(st.st_mode)) {
        if (::unlink(path.c_str()) != 0) {
            *error = std::string("cannot remove ") + path + ": " + std::strerror(errno);

            return false;
        }

        return true;
    }

    DIR *dir = ::opendir(path.c_str());
    if (dir == nullptr) {
        *error = std::string("cannot open ") + path + ": " + std::strerror(errno);

        return false;
    }

    struct dirent *entry = nullptr;
    while ((entry = ::readdir(dir)) != nullptr) {
        const std::string name = entry->d_name;
        if (name == "." || name == "..") {
            continue;
        }
        if (!RemoveTree(Join(path, name), error)) {
            ::closedir(dir);

            return false;
        }
    }
    ::closedir(dir);

    if (::rmdir(path.c_str()) != 0) {
        *error = std::string("cannot remove ") + path + ": " + std::strerror(errno);

        return false;
    }

    return true;
}

bool ResolvesIntoPseudo(const std::string &path) {
    char resolved[PATH_MAX];
    if (::realpath(path.c_str(), resolved) == nullptr) {
        return false;
    }

    return IsPseudo(std::string(resolved));
}

bool IsSecretName(const std::string &path) {
    const std::string name = BaseName(path);

    return name == ".env" || name.rfind(".env.", 0) == 0;
}

bool IsSecret(const std::string &path, const struct stat &st) {
    if (IsSecretName(path)) {
        return true;
    }

    return S_ISREG(st.st_mode) && (st.st_mode & 077) == 0;
}

std::string CheckPrecondition(const std::string &path, std::int64_t expectedMtime,
                              std::int64_t expectedSize) {
    if (expectedMtime < 0 && expectedSize < 0) {
        return std::string();
    }

    struct stat st;
    if (::lstat(path.c_str(), &st) != 0) {
        if (expectedMtime > 0 || expectedSize > 0) {
            return "conflict: file changed since it was read";
        }

        return std::string();
    }
    if (expectedMtime >= 0 && static_cast<std::int64_t>(st.st_mtime) != expectedMtime) {
        return "conflict: file changed since it was read";
    }
    if (expectedSize >= 0 && static_cast<std::int64_t>(st.st_size) != expectedSize) {
        return "conflict: file changed since it was read";
    }

    return std::string();
}

std::string EntryJson(const std::string &path, const std::string &name, const struct stat &st) {
    const std::int64_t size = S_ISDIR(st.st_mode) ? 0 : static_cast<std::int64_t>(st.st_size);

    return "{\"name\":" + Quote(name) + ",\"type\":" + Quote(TypeName(st.st_mode)) +
           ",\"size\":" + std::to_string(static_cast<long long>(size)) +
           ",\"mode\":" + Quote(ModeString(st.st_mode)) +
           ",\"mtime\":" + std::to_string(static_cast<long long>(st.st_mtime)) +
           ",\"secret\":" + (IsSecret(path, st) ? "true" : "false") + "}";
}

std::string HandleList(const std::string &path) {
    if (ResolvesIntoPseudo(path)) {
        return ReplyError("pseudo-filesystems are not browsable");
    }

    DIR *dir = ::opendir(path.c_str());
    if (dir == nullptr) {
        return ReplyError(std::string("cannot open ") + path + ": " + std::strerror(errno));
    }

    struct Entry {
        std::string name;
        struct stat st;
        bool isDir;
    };
    std::vector<Entry> entries;

    struct dirent *entry = nullptr;
    while ((entry = ::readdir(dir)) != nullptr) {
        const std::string name = entry->d_name;
        if (name == "." || name == "..") {
            continue;
        }
        struct stat st;
        if (::stat(Join(path, name).c_str(), &st) != 0 &&
            ::lstat(Join(path, name).c_str(), &st) != 0) {
            continue;
        }
        entries.push_back({name, st, S_ISDIR(st.st_mode)});
    }
    ::closedir(dir);

    std::sort(entries.begin(), entries.end(), [](const Entry &a, const Entry &b) {
        if (a.isDir != b.isDir) {
            return a.isDir;
        }

        return a.name < b.name;
    });

    bool truncated = false;
    if (entries.size() > kMaxListEntries) {
        entries.resize(kMaxListEntries);
        truncated = true;
    }

    std::string json = "{\"path\":" + Quote(path) +
                       ",\"truncated\":" + (truncated ? "true" : "false") + ",\"entries\":[";
    for (std::size_t i = 0; i < entries.size(); i++) {
        if (i > 0) {
            json.push_back(',');
        }
        json += EntryJson(Join(path, entries[i].name), entries[i].name, entries[i].st);
    }
    json += "]}";

    return ReplyOk(json);
}

std::string HandleStat(const std::string &path) {
    if (ResolvesIntoPseudo(path)) {
        return ReplyError("pseudo-filesystems are not browsable");
    }

    struct stat st;
    if (::stat(path.c_str(), &st) != 0 && ::lstat(path.c_str(), &st) != 0) {
        return ReplyError(std::string("cannot stat ") + path + ": " + std::strerror(errno));
    }

    return ReplyOk("{\"path\":" + Quote(path) + ",\"name\":" + Quote(BaseName(path)) +
                   ",\"type\":" + Quote(TypeName(st.st_mode)) + ",\"size\":" +
                   std::to_string(static_cast<long long>(
                       S_ISDIR(st.st_mode) ? 0 : static_cast<std::int64_t>(st.st_size))) +
                   ",\"mode\":" + Quote(ModeString(st.st_mode)) +
                   ",\"mtime\":" + std::to_string(static_cast<long long>(st.st_mtime)) +
                   ",\"secret\":" + (IsSecret(path, st) ? "true" : "false") + "}");
}

std::string HandleRead(const std::string &path, std::int64_t offset, std::size_t length,
                       bool confirm) {
    if (ResolvesIntoPseudo(path)) {
        return ReplyError("pseudo-filesystems are not browsable");
    }

    struct stat st;
    if (::stat(path.c_str(), &st) != 0) {
        return ReplyError(std::string("cannot stat ") + path + ": " + std::strerror(errno));
    }
    if (!S_ISREG(st.st_mode)) {
        return ReplyError("not a regular file: " + path);
    }
    if (IsSecret(path, st) && !confirm) {
        return ReplyError("secret file requires confirmation");
    }
    if (offset < 0) {
        offset = 0;
    }
    if (length == 0) {
        length = kDefaultReadBytes;
    }
    if (length > kMaxReadBytes) {
        length = kMaxReadBytes;
    }

    const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return ReplyError(std::string("cannot open ") + path + ": " + std::strerror(errno));
    }
    if (::lseek(fd, static_cast<off_t>(offset), SEEK_SET) < 0) {
        ::close(fd);

        return ReplyError("cannot seek in " + path);
    }

    std::string data(length, '\0');
    std::size_t total = 0;
    while (total < length) {
        const ssize_t n = ::read(fd, &data[total], length - total);
        if (n <= 0) {
            break;
        }
        total += static_cast<std::size_t>(n);
    }
    ::close(fd);
    data.resize(total);

    const bool eof =
        offset + static_cast<std::int64_t>(total) >= static_cast<std::int64_t>(st.st_size);

    return ReplyOk("{\"data\":" + Quote(Base64Encode(data)) +
                   ",\"eof\":" + (eof ? "true" : "false") +
                   ",\"size\":" + std::to_string(static_cast<long long>(st.st_size)) + "}");
}

std::string HandleWrite(const std::string &path, const std::string &dataBase64, std::int64_t offset,
                        bool truncate, bool append, bool confirm, std::int64_t expectedMtime,
                        std::int64_t expectedSize) {
    std::string data;
    if (!Base64Decode(dataBase64, &data)) {
        return ReplyError("data is not valid base64");
    }
    if (data.size() > kMaxWriteBytes) {
        return ReplyError("write exceeds the per-request limit");
    }

    struct stat existing;
    const bool exists = ::lstat(path.c_str(), &existing) == 0;
    if (((exists && IsSecret(path, existing)) || IsSecretName(path)) && !confirm) {
        return ReplyError("secret file requires confirmation");
    }

    if (truncate && offset == 0) {
        const std::string conflict = CheckPrecondition(path, expectedMtime, expectedSize);
        if (!conflict.empty()) {
            return ReplyError(conflict);
        }

        std::string target = path;
        if (exists && S_ISLNK(existing.st_mode)) {
            char resolved[PATH_MAX];
            if (::realpath(path.c_str(), resolved) == nullptr) {
                return ReplyError(std::string("cannot resolve ") + path + ": " +
                                  std::strerror(errno));
            }
            target = resolved;
        }
        if (ResolvesIntoPseudo(target)) {
            return ReplyError("pseudo-filesystems are not browsable");
        }

        const std::string temp =
            target + ".vyzorix-tmp-" + std::to_string(static_cast<long long>(::getpid()));
        ::unlink(temp.c_str());

        const int tempFd = ::open(temp.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
        if (tempFd < 0) {
            return ReplyError(std::string("cannot open ") + temp + ": " + std::strerror(errno));
        }

        std::size_t written = 0;
        while (written < data.size()) {
            const ssize_t n = ::write(tempFd, data.data() + written, data.size() - written);
            if (n <= 0) {
                ::close(tempFd);
                ::unlink(temp.c_str());

                return ReplyError(std::string("write failed: ") + std::strerror(errno));
            }
            written += static_cast<std::size_t>(n);
        }
        ::fsync(tempFd);
        ::fchmod(tempFd, exists ? (existing.st_mode & 07777) : 0644);
        ::close(tempFd);

        if (::rename(temp.c_str(), target.c_str()) != 0) {
            ::unlink(temp.c_str());

            return ReplyError(std::string("cannot replace ") + target + ": " +
                              std::strerror(errno));
        }

        struct stat writtenStat;
        if (::stat(target.c_str(), &writtenStat) != 0) {
            return ReplyError(std::string("cannot stat ") + target + ": " + std::strerror(errno));
        }

        return ReplyOk("{\"written\":" + std::to_string(static_cast<long long>(written)) +
                       ",\"size\":" + std::to_string(static_cast<long long>(writtenStat.st_size)) +
                       ",\"mtime\":" +
                       std::to_string(static_cast<long long>(writtenStat.st_mtime)) + "}");
    }

    int flags = O_WRONLY | O_CREAT | O_CLOEXEC;
    if (append) {
        flags |= O_APPEND;
    }

    const int fd = ::open(path.c_str(), flags, 0644);
    if (fd < 0) {
        return ReplyError(std::string("cannot open ") + path + ": " + std::strerror(errno));
    }

    if (!append && offset > 0 && ::lseek(fd, static_cast<off_t>(offset), SEEK_SET) < 0) {
        ::close(fd);

        return ReplyError("cannot seek in " + path);
    }

    std::size_t total = 0;
    while (total < data.size()) {
        const ssize_t n = ::write(fd, data.data() + total, data.size() - total);
        if (n <= 0) {
            ::close(fd);

            return ReplyError(std::string("write failed: ") + std::strerror(errno));
        }
        total += static_cast<std::size_t>(n);
    }
    ::close(fd);

    struct stat writtenStat;
    if (::stat(path.c_str(), &writtenStat) != 0) {
        return ReplyError(std::string("cannot stat ") + path + ": " + std::strerror(errno));
    }

    return ReplyOk("{\"written\":" + std::to_string(static_cast<long long>(total)) +
                   ",\"size\":" + std::to_string(static_cast<long long>(writtenStat.st_size)) +
                   ",\"mtime\":" + std::to_string(static_cast<long long>(writtenStat.st_mtime)) + "}");
}

std::string HandleMkdir(const std::string &path, bool recursive) {
    if (recursive) {
        if (!EnsureDir(path)) {
            return ReplyError(std::string("cannot create ") + path + ": " + std::strerror(errno));
        }

        return ReplyOk("{\"created\":true}");
    }

    if (::mkdir(path.c_str(), 0755) != 0) {
        return ReplyError(std::string("cannot create ") + path + ": " + std::strerror(errno));
    }

    return ReplyOk("{\"created\":true}");
}

std::string HandleRemove(const std::string &path, bool recursive) {
    if (path == "/") {
        return ReplyError("refusing to remove /");
    }

    if (recursive) {
        std::string error;
        if (!RemoveTree(path, &error)) {
            return ReplyError(error);
        }

        return ReplyOk("{\"removed\":true}");
    }

    struct stat st;
    if (::lstat(path.c_str(), &st) != 0) {
        return ReplyError(std::string("cannot stat ") + path + ": " + std::strerror(errno));
    }

    const int result = S_ISDIR(st.st_mode) ? ::rmdir(path.c_str()) : ::unlink(path.c_str());
    if (result != 0) {
        return ReplyError(std::string("cannot remove ") + path + ": " + std::strerror(errno));
    }

    return ReplyOk("{\"removed\":true}");
}

std::string HandleRename(const std::string &from, const std::string &to, std::int64_t expectedMtime,
                         std::int64_t expectedSize, bool confirm) {
    struct stat source;
    struct stat destination;
    const bool secretSource =
        IsSecretName(from) || (::lstat(from.c_str(), &source) == 0 && IsSecret(from, source));
    const bool secretDestination =
        IsSecretName(to) || (::lstat(to.c_str(), &destination) == 0 && IsSecret(to, destination));
    if ((secretSource || secretDestination) && !confirm) {
        return ReplyError("secret file requires confirmation");
    }

    const std::string conflict = CheckPrecondition(from, expectedMtime, expectedSize);
    if (!conflict.empty()) {
        return ReplyError(conflict);
    }

    if (::rename(from.c_str(), to.c_str()) != 0) {
        return ReplyError(std::string("cannot rename ") + from + ": " + std::strerror(errno));
    }

    return ReplyOk("{\"renamed\":true}");
}

std::string HandleCopy(const std::string &from, const std::string &to, bool overwrite, bool confirm) {
    if (ResolvesIntoPseudo(from) || ResolvesIntoPseudo(to)) {
        return ReplyError("pseudo-filesystems are not browsable");
    }

    struct stat st;
    if (::stat(from.c_str(), &st) != 0) {
        return ReplyError(std::string("cannot stat ") + from + ": " + std::strerror(errno));
    }
    if (!S_ISREG(st.st_mode)) {
        return ReplyError("only regular files can be copied");
    }
    if ((IsSecret(from, st) || IsSecretName(to)) && !confirm) {
        return ReplyError("secret file requires confirmation");
    }

    struct stat dst;
    if (::lstat(to.c_str(), &dst) == 0 && !overwrite) {
        return ReplyError("destination exists");
    }

    const int in = ::open(from.c_str(), O_RDONLY | O_CLOEXEC);
    if (in < 0) {
        return ReplyError(std::string("cannot open ") + from + ": " + std::strerror(errno));
    }
    const int out = ::open(to.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (out < 0) {
        ::close(in);

        return ReplyError(std::string("cannot open ") + to + ": " + std::strerror(errno));
    }

    std::vector<char> buffer(64 * 1024);
    for (;;) {
        const ssize_t n = ::read(in, buffer.data(), buffer.size());
        if (n < 0) {
            ::close(in);
            ::close(out);

            return ReplyError(std::string("read failed: ") + std::strerror(errno));
        }
        if (n == 0) {
            break;
        }

        std::size_t written = 0;
        while (written < static_cast<std::size_t>(n)) {
            const ssize_t w = ::write(out, buffer.data() + written,
                                      static_cast<std::size_t>(n) - written);
            if (w <= 0) {
                ::close(in);
                ::close(out);

                return ReplyError(std::string("write failed: ") + std::strerror(errno));
            }
            written += static_cast<std::size_t>(w);
        }
    }

    ::fsync(out);
    ::fchmod(out, st.st_mode & 07777);
    ::close(in);
    ::close(out);

    struct stat writtenStat;
    if (::stat(to.c_str(), &writtenStat) != 0) {
        return ReplyError(std::string("cannot stat ") + to + ": " + std::strerror(errno));
    }

    return ReplyOk("{\"copied\":true,\"size\":" +
                   std::to_string(static_cast<long long>(writtenStat.st_size)) +
                   ",\"mtime\":" + std::to_string(static_cast<long long>(writtenStat.st_mtime)) + "}");
}

} // namespace

bool Handle(const std::string &op, const vjson::Value &request, std::string *reply) {
    if (op.rfind("fs.", 0) != 0) {
        return false;
    }

    const std::string path = StringArg(request, "path");
    const std::string from = StringArg(request, "from");
    const std::string to = StringArg(request, "to");

    const bool confirm = BoolArg(request, "confirm", false);
    const std::int64_t expectedMtime = NumberArg(request, "expectedMtime", -1);
    const std::int64_t expectedSize = NumberArg(request, "expectedSize", -1);

    if (op == "fs.rename" || op == "fs.copy") {
        const std::string fromError = ValidatePath(from);
        if (!fromError.empty()) {
            *reply = ReplyError(fromError);

            return true;
        }
        const std::string toError = ValidatePath(to);
        if (!toError.empty()) {
            *reply = ReplyError(toError);

            return true;
        }
        if (op == "fs.rename") {
            *reply = HandleRename(from, to, expectedMtime, expectedSize, confirm);
        } else {
            *reply = HandleCopy(from, to, BoolArg(request, "overwrite", false), confirm);
        }

        return true;
    }

    const std::string pathError = ValidatePath(path);
    if (!pathError.empty()) {
        *reply = ReplyError(pathError);

        return true;
    }

    if (op == "fs.list") {
        *reply = HandleList(path);
    } else if (op == "fs.stat") {
        *reply = HandleStat(path);
    } else if (op == "fs.read") {
        *reply = HandleRead(path, NumberArg(request, "offset", 0),
                            static_cast<std::size_t>(NumberArg(request, "length", 0)), confirm);
    } else if (op == "fs.write") {
        *reply = HandleWrite(path, StringArg(request, "data"), NumberArg(request, "offset", 0),
                             BoolArg(request, "truncate", false), BoolArg(request, "append", false),
                             confirm, expectedMtime, expectedSize);
    } else if (op == "fs.mkdir") {
        *reply = HandleMkdir(path, BoolArg(request, "recursive", true));
    } else if (op == "fs.remove") {
        *reply = HandleRemove(path, BoolArg(request, "recursive", false));
    } else {
        *reply = ReplyError("unknown fs op '" + op + "'");
    }

    return true;
}

} // namespace vfs
