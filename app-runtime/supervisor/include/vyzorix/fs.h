// Filesystem operations on the supervisor's control socket.
//
// The supervisor runs inside the container, so it sees the container's `proot`
// namespace and nothing else. That is the whole point of doing this here: the file
// manager and the shell resolve the same tree because they are the same process
// view, not two replicas of a path translator.

#ifndef VYZORIX_FS_H
#define VYZORIX_FS_H

#include <string>

#include "vyzorix/vyzorix_json.h"

namespace vfs {

/**
 * Handles an `fs.*` control op.
 *
 * Returns false when `op` is not an fs op, so the caller can fall through to the
 * app operations. When it returns true, `reply` holds the complete JSON reply
 * (`{"ok":true,"result":…}` or `{"ok":false,"error":…}`).
 */
bool Handle(const std::string &op, const vjson::Value &request, std::string *reply);

} // namespace vfs

#endif // VYZORIX_FS_H
