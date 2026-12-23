#include <jni.h>

#include <android/log.h>
#include <cstdlib>
#include <cstring>

#include <openssl/curve25519.h>
#include <openssl/evp.h>
#include <openssl/hkdf.h>

// 角色与名字必须和 adbd 完全一致，包括 sizeof 把结尾的 NUL 一起算进去：
// 这两个字符串是被混进 SPAKE2 摘要的，改一个字节就对不上。
static constexpr spake2_role_t kClientRole = spake2_role_alice;
static constexpr spake2_role_t kServerRole = spake2_role_bob;

static const uint8_t kClientName[] = "adb pair client";
static const uint8_t kServerName[] = "adb pair server";

static constexpr size_t kHkdfKeyLength = 16;
static constexpr size_t kNonceLength = 12;
static constexpr size_t kGcmTagLength = 16;

#define LOG_TAG "EtaAdbPairing"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct PairingContextNative {
    SPAKE2_CTX *spake2_ctx;
    uint8_t our_msg[SPAKE2_MAX_MSG_SIZE];
    size_t our_msg_size;

    EVP_AEAD_CTX *aes_ctx;
    uint64_t dec_sequence;
    uint64_t enc_sequence;
};

static jlong PairingContext_constructor(JNIEnv *env, jclass clazz, jboolean isClient, jbyteArray jPassword) {
    spake2_role_t role;
    const uint8_t *my_name;
    const uint8_t *their_name;
    size_t my_len;
    size_t their_len;

    if (isClient) {
        role = kClientRole;
        my_name = kClientName;
        my_len = sizeof(kClientName);
        their_name = kServerName;
        their_len = sizeof(kServerName);
    } else {
        role = kServerRole;
        my_name = kServerName;
        my_len = sizeof(kServerName);
        their_name = kClientName;
        their_len = sizeof(kClientName);
    }

    SPAKE2_CTX *spake2_ctx = SPAKE2_CTX_new(role, my_name, my_len, their_name, their_len);
    if (spake2_ctx == nullptr) {
        LOGE("SPAKE2_CTX_new failed");
        return 0;
    }

    jsize password_size = env->GetArrayLength(jPassword);
    jbyte *password = env->GetByteArrayElements(jPassword, nullptr);
    if (password == nullptr) {
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }

    uint8_t msg[SPAKE2_MAX_MSG_SIZE];
    size_t msg_size = 0;
    int status = SPAKE2_generate_msg(
        spake2_ctx, msg, &msg_size, sizeof(msg),
        reinterpret_cast<const uint8_t *>(password), static_cast<size_t>(password_size));

    env->ReleaseByteArrayElements(jPassword, password, JNI_ABORT);
    if (status != 1 || msg_size == 0 || msg_size > sizeof(msg)) {
        LOGE("SPAKE2_generate_msg failed status=%d size=%zu", status, msg_size);
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }

    auto *ctx = static_cast<PairingContextNative *>(calloc(1, sizeof(PairingContextNative)));
    if (ctx == nullptr) {
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }
    ctx->spake2_ctx = spake2_ctx;
    memcpy(ctx->our_msg, msg, msg_size);
    ctx->our_msg_size = msg_size;
    return reinterpret_cast<jlong>(ctx);
}

static jbyteArray PairingContext_msg(JNIEnv *env, jobject obj, jlong ptr) {
    auto *ctx = reinterpret_cast<PairingContextNative *>(ptr);
    jbyteArray our_msg = env->NewByteArray(static_cast<jsize>(ctx->our_msg_size));
    if (our_msg == nullptr) return nullptr;
    env->SetByteArrayRegion(our_msg, 0, static_cast<jsize>(ctx->our_msg_size),
                            reinterpret_cast<const jbyte *>(ctx->our_msg));
    return our_msg;
}

static jboolean PairingContext_initCipher(JNIEnv *env, jobject obj, jlong ptr, jbyteArray jTheirMsg) {
    auto *ctx = reinterpret_cast<PairingContextNative *>(ptr);
    jsize their_msg_size = env->GetArrayLength(jTheirMsg);
    if (their_msg_size > SPAKE2_MAX_MSG_SIZE) {
        LOGE("their_msg size=%d exceeds max=%d", their_msg_size, SPAKE2_MAX_MSG_SIZE);
        return JNI_FALSE;
    }

    jbyte *their_msg = env->GetByteArrayElements(jTheirMsg, nullptr);
    if (their_msg == nullptr) return JNI_FALSE;

    uint8_t key_material[SPAKE2_MAX_KEY_SIZE];
    size_t key_material_len = 0;
    int status = SPAKE2_process_msg(
        ctx->spake2_ctx, key_material, &key_material_len, sizeof(key_material),
        reinterpret_cast<const uint8_t *>(their_msg), static_cast<size_t>(their_msg_size));
    env->ReleaseByteArrayElements(jTheirMsg, their_msg, JNI_ABORT);

    if (status != 1) {
        LOGE("SPAKE2_process_msg failed");
        return JNI_FALSE;
    }

    const uint8_t info[] = "adb pairing_auth aes-128-gcm key";
    uint8_t aes_key[kHkdfKeyLength];
    status = HKDF(aes_key, sizeof(aes_key), EVP_sha256(), key_material, key_material_len,
                  nullptr, 0, info, sizeof(info) - 1);
    if (status != 1) {
        LOGE("HKDF failed");
        return JNI_FALSE;
    }

    ctx->aes_ctx = EVP_AEAD_CTX_new(EVP_aead_aes_128_gcm(), aes_key, sizeof(aes_key),
                                    EVP_AEAD_DEFAULT_TAG_LENGTH);
    if (ctx->aes_ctx == nullptr) {
        LOGE("EVP_AEAD_CTX_new failed");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jbyteArray PairingContext_seal(JNIEnv *env, jobject obj, jlong ptr, jbyteArray jIn) {
    auto *ctx = reinterpret_cast<PairingContextNative *>(ptr);
    if (ctx->aes_ctx == nullptr) return nullptr;

    jsize in_size = env->GetArrayLength(jIn);
    jbyte *in = env->GetByteArrayElements(jIn, nullptr);
    if (in == nullptr) return nullptr;

    size_t out_size = static_cast<size_t>(in_size) + EVP_AEAD_max_overhead(EVP_AEAD_CTX_aead(ctx->aes_ctx));
    auto *out = static_cast<uint8_t *>(malloc(out_size));
    if (out == nullptr) {
        env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);
        return nullptr;
    }

    uint8_t nonce[kNonceLength] = {0};
    memcpy(nonce, &ctx->enc_sequence, sizeof(ctx->enc_sequence));

    size_t written = 0;
    int status = EVP_AEAD_CTX_seal(
        ctx->aes_ctx, out, &written, out_size, nonce, sizeof(nonce),
        reinterpret_cast<const uint8_t *>(in), static_cast<size_t>(in_size), nullptr, 0);
    env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);

    if (status != 1) {
        LOGE("EVP_AEAD_CTX_seal failed in_size=%d", in_size);
        free(out);
        return nullptr;
    }
    ++ctx->enc_sequence;

    jbyteArray jOut = env->NewByteArray(static_cast<jsize>(written));
    if (jOut != nullptr) {
        env->SetByteArrayRegion(jOut, 0, static_cast<jsize>(written), reinterpret_cast<const jbyte *>(out));
    }
    free(out);
    return jOut;
}

static jbyteArray PairingContext_open(JNIEnv *env, jobject obj, jlong ptr, jbyteArray jIn) {
    auto *ctx = reinterpret_cast<PairingContextNative *>(ptr);
    if (ctx->aes_ctx == nullptr) return nullptr;

    jsize in_size = env->GetArrayLength(jIn);
    if (in_size < static_cast<jsize>(kGcmTagLength)) {
        LOGE("ciphertext too short size=%d", in_size);
        return nullptr;
    }

    jbyte *in = env->GetByteArrayElements(jIn, nullptr);
    if (in == nullptr) return nullptr;

    size_t out_size = static_cast<size_t>(in_size) - kGcmTagLength;
    auto *out = static_cast<uint8_t *>(malloc(out_size == 0 ? 1 : out_size));
    if (out == nullptr) {
        env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);
        return nullptr;
    }

    uint8_t nonce[kNonceLength] = {0};
    memcpy(nonce, &ctx->dec_sequence, sizeof(ctx->dec_sequence));

    size_t written = 0;
    int status = EVP_AEAD_CTX_open(
        ctx->aes_ctx, out, &written, out_size, nonce, sizeof(nonce),
        reinterpret_cast<const uint8_t *>(in), static_cast<size_t>(in_size), nullptr, 0);
    env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);

    if (status != 1) {
        LOGE("EVP_AEAD_CTX_open failed (配对码错误或对端数据损坏)");
        free(out);
        return nullptr;
    }
    ++ctx->dec_sequence;

    jbyteArray jOut = env->NewByteArray(static_cast<jsize>(written));
    if (jOut != nullptr) {
        env->SetByteArrayRegion(jOut, 0, static_cast<jsize>(written), reinterpret_cast<const jbyte *>(out));
    }
    free(out);
    return jOut;
}

static void PairingContext_destroy(JNIEnv *env, jobject obj, jlong ptr) {
    auto *ctx = reinterpret_cast<PairingContextNative *>(ptr);
    if (ctx == nullptr) return;
    if (ctx->spake2_ctx) SPAKE2_CTX_free(ctx->spake2_ctx);
    if (ctx->aes_ctx) EVP_AEAD_CTX_free(ctx->aes_ctx);
    free(ctx);
}

static const char *kPairingContextClass = "io/github/mangi/eta/agent/adb/PairingContext";

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return -1;

    jclass clazz = env->FindClass(kPairingContextClass);
    if (clazz == nullptr) return -1;

    static const JNINativeMethod methods[] = {
        {"nativeConstructor", "(Z[B)J", reinterpret_cast<void *>(PairingContext_constructor)},
        {"nativeMsg", "(J)[B", reinterpret_cast<void *>(PairingContext_msg)},
        {"nativeInitCipher", "(J[B)Z", reinterpret_cast<void *>(PairingContext_initCipher)},
        {"nativeEncrypt", "(J[B)[B", reinterpret_cast<void *>(PairingContext_seal)},
        {"nativeDecrypt", "(J[B)[B", reinterpret_cast<void *>(PairingContext_open)},
        {"nativeDestroy", "(J)V", reinterpret_cast<void *>(PairingContext_destroy)},
    };
    if (env->RegisterNatives(clazz, methods, sizeof(methods) / sizeof(methods[0])) != JNI_OK) return -1;

    return JNI_VERSION_1_6;
}
