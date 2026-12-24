// Minimal JNI bridge: load a GGUF model and complete one prompt at a time.
// The caller (LocalModel.kt) guarantees single-threaded access.
#include <jni.h>
#include <atomic>
#include <string>
#include <vector>
#include "llama.h"
#include "ggml-backend.h"

namespace {
llama_model *model = nullptr;
llama_context *context = nullptr;
constexpr int kContext = 1024;
std::atomic<bool> stopped{false}; // the only thing another thread may touch

void unload() {
    if (context) llama_free(context);
    if (model) llama_model_free(model);
    context = nullptr;
    model = nullptr;
}
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_screentranslator_LocalModel_nativeLoad(JNIEnv *env, jobject, jstring path, jstring libDir, jint threads) {
    static bool ready = false;
    if (!ready) {
        const char *dir = env->GetStringUTFChars(libDir, nullptr);
        if (*dir) ggml_backend_load_all_from_path(dir); // picks the best CPU variant for this phone
        env->ReleaseStringUTFChars(libDir, dir);
        llama_backend_init();
        ready = true;
    }
    unload();
    const char *file = env->GetStringUTFChars(path, nullptr);
    model = llama_model_load_from_file(file, llama_model_default_params());
    env->ReleaseStringUTFChars(path, file);
    if (!model) return JNI_FALSE;
    auto params = llama_context_default_params();
    params.n_ctx = kContext;
    params.n_batch = kContext;
    params.n_threads = threads;
    params.n_threads_batch = threads;
    params.abort_callback = [](void *) { return stopped.load(); }; // also stops in the middle of a long prompt
    context = llama_init_from_model(model, params);
    if (!context) unload();
    return context ? JNI_TRUE : JNI_FALSE;
}

// Bytes in and out: JNI's own string encoding is not real UTF-8 and breaks on emoji.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_screentranslator_LocalModel_nativeComplete(JNIEnv *env, jobject, jbyteArray prompt, jint maxTokens) {
    if (!context) return nullptr;
    std::string text(env->GetArrayLength(prompt), '\0');
    env->GetByteArrayRegion(prompt, 0, (jsize) text.size(), reinterpret_cast<jbyte *>(&text[0]));

    const llama_vocab *vocab = llama_model_get_vocab(model);
    std::vector<llama_token> tokens(text.size() + 8);
    int n = llama_tokenize(vocab, text.data(), (int) text.size(), tokens.data(), (int) tokens.size(), false, true);
    if (n <= 0 || n + maxTokens > kContext) return nullptr;
    tokens.resize(n);

    llama_memory_clear(llama_get_memory(context), true);
    llama_sampler *sampler = llama_sampler_init_greedy();
    std::string out;
    bool finished = false;
    llama_batch batch = llama_batch_get_one(tokens.data(), n);
    llama_token next = 0;
    for (int i = 0; i < maxTokens; i++) {
        if (stopped || llama_decode(context, batch) != 0) break;
        next = llama_sampler_sample(sampler, context, -1);
        if (llama_vocab_is_eog(vocab, next)) { finished = true; break; }
        char piece[256];
        int len = llama_token_to_piece(vocab, next, piece, sizeof piece, 0, false);
        if (len > 0) out.append(piece, len);
        batch = llama_batch_get_one(&next, 1);
    }
    llama_sampler_free(sampler);
    if (!finished) return nullptr; // cut off or failed: never show half a sentence
    jbyteArray result = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(result, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_app_screentranslator_LocalModel_nativeStop(JNIEnv *, jobject, jboolean stop) { stopped = stop; }

extern "C" JNIEXPORT void JNICALL
Java_app_screentranslator_LocalModel_nativeUnload(JNIEnv *, jobject) { unload(); }
