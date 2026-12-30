// SPAKE2 and AES-CTR for adb's wireless-debugging pairing, from the BoringSSL in third_party.
//
// Why carry a crypto library: Android's libcrypto exports exactly these symbols, but it is not on
// /system/etc/public.libraries.txt, so an app cannot dlopen it — verified on an emulator, where the
// dlopen-based shim reported `library "libcrypto.so" not found`. Vendoring is the only way to run
// the pairing inside our own process; the alternative is the adb binary in the container.
//
// The exchange is AOSP's: SPAKE2 over edwards25519 with the identities "adb pair client" and
// "adb pair server", a password of the pairing code followed by 64 bytes exported from the TLS
// channel, and AES-256-CTR (zero IV, single-use key) over the peer info that follows.

#include <jni.h>
#include <openssl/curve25519.h>
#include <openssl/evp.h>

#include <cstdint>
#include <cstring>
#include <vector>

namespace {

// Both sides must agree on these; adbd uses the same two strings.
constexpr char kClientName[] = "adb pair client";
constexpr char kServerName[] = "adb pair server";

constexpr size_t kMaxMsg = 128;
constexpr size_t kMaxKey = 64;

struct Session {
    SPAKE2_CTX *spake = nullptr;
    std::vector<uint8_t> password;
    std::vector<uint8_t> msg;
    std::vector<uint8_t> key;
};

std::vector<uint8_t> to_bytes(JNIEnv *env, jbyteArray array) {
    std::vector<uint8_t> out;
    if (array == nullptr) {
        return out;
    }
    const jsize size = env->GetArrayLength(array);
    out.resize(static_cast<size_t>(size));
    env->GetByteArrayRegion(array, 0, size, reinterpret_cast<jbyte *>(out.data()));

    return out;
}

jbyteArray to_array(JNIEnv *env, const uint8_t *data, size_t size) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(size));
    if (out != nullptr && size > 0) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(size),
                                reinterpret_cast<const jbyte *>(data));
    }

    return out;
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_vyzorix_container_adb_PairingSpake2_nativeAvailable(JNIEnv *, jclass) {
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_vyzorix_container_adb_PairingSpake2_nativeDiagnostics(JNIEnv *env, jclass) {
    return env->NewStringUTF("vendored BoringSSL; SPAKE2 and AES-CTR available");
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_vyzorix_container_adb_PairingSpake2_nativeCreate(JNIEnv *env, jclass, jboolean isClient,
                                                          jbyteArray password) {
    auto *session = new Session();
    session->password = to_bytes(env, password);
    // The identities are passed as (mine, theirs), so they swap with the role. Passing the client
    // name first for both roles — which this did — binds the wrong transcript on the bob side: the
    // exchange still completes and the two sides silently derive different keys.
    const char *my_name = isClient ? kClientName : kServerName;
    const size_t my_len = (isClient ? sizeof(kClientName) : sizeof(kServerName)) - 1;
    const char *their_name = isClient ? kServerName : kClientName;
    const size_t their_len = (isClient ? sizeof(kServerName) : sizeof(kClientName)) - 1;
    session->spake = SPAKE2_CTX_new(
        isClient ? spake2_role_alice : spake2_role_bob,
        reinterpret_cast<const uint8_t *>(my_name), my_len,
        reinterpret_cast<const uint8_t *>(their_name), their_len);
    if (session->spake == nullptr) {
        delete session;

        return 0;
    }

    session->msg.resize(kMaxMsg);
    size_t out_len = 0;
    if (SPAKE2_generate_msg(session->spake, session->msg.data(), &out_len, session->msg.size(),
                            session->password.data(), session->password.size()) != 1) {
        SPAKE2_CTX_free(session->spake);
        delete session;

        return 0;
    }
    session->msg.resize(out_len);

    return reinterpret_cast<jlong>(session);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_vyzorix_container_adb_PairingSpake2_nativeMsg(JNIEnv *env, jclass, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) {
        return nullptr;
    }

    return to_array(env, session->msg.data(), session->msg.size());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_vyzorix_container_adb_PairingSpake2_nativeProcess(JNIEnv *env, jclass, jlong handle,
                                                           jbyteArray their) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) {
        return JNI_FALSE;
    }
    std::vector<uint8_t> their_msg = to_bytes(env, their);
    session->key.resize(kMaxKey);
    size_t key_len = 0;
    if (SPAKE2_process_msg(session->spake, session->key.data(), &key_len, session->key.size(),
                           their_msg.data(), their_msg.size()) != 1) {
        return JNI_FALSE;
    }
    session->key.resize(key_len);

    return JNI_TRUE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_vyzorix_container_adb_PairingSpake2_nativeCipher(JNIEnv *env, jclass, jlong handle,
                                                          jbyteArray input) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->key.empty()) {
        return nullptr;
    }
    std::vector<uint8_t> in = to_bytes(env, input);
    EVP_CIPHER_CTX *ctx = EVP_CIPHER_CTX_new();
    if (ctx == nullptr) {
        return nullptr;
    }

    uint8_t iv[16] = {0};
    std::vector<uint8_t> out(in.size() + 16);
    int written = 0;
    const bool ok =
        EVP_EncryptInit_ex(ctx, EVP_aes_256_ctr(), nullptr, session->key.data(), iv) == 1 &&
        EVP_EncryptUpdate(ctx, out.data(), &written, in.data(), static_cast<int>(in.size())) == 1;
    EVP_CIPHER_CTX_free(ctx);
    if (!ok) {
        return nullptr;
    }
    out.resize(static_cast<size_t>(written));

    return to_array(env, out.data(), out.size());
}

extern "C" JNIEXPORT void JNICALL
Java_com_vyzorix_container_adb_PairingSpake2_nativeFree(JNIEnv *, jclass, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) {
        return;
    }
    if (session->spake != nullptr) {
        SPAKE2_CTX_free(session->spake);
    }
    delete session;
}
