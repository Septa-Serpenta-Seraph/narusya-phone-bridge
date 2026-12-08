#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <algorithm>
#include <cstdint>
#include <mutex>
#include <deque>
#include <functional>
#include <cstdio>
#include <string>
#include <vector>

#include "llama.h"
#include "common.h"
#include "chat.h"
#include "sampling.h"

#define LOG_TAG "llama_jni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::mutex g_log_mutex;
static std::deque<std::string> g_logs;

static std::string g_log_file;

static void llama_jni_log(enum ggml_log_level level, const char * text, void * user_data) {
    (void) level;
    (void) user_data;
    __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "%s", text);
    if (!text) return;
    std::string line(text);
    while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) line.pop_back();
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_logs.push_back(line);
    while (g_logs.size() > 120) g_logs.pop_front();
    if (!g_log_file.empty()) {
        FILE * f = fopen(g_log_file.c_str(), "a");
        if (f) { fprintf(f, "%s\n", line.c_str()); fclose(f); }
    }
}

// Convert a Java string (UTF-16) to standard UTF-8, handling surrogate pairs.
// (GetStringUTFChars yields modified UTF-8, which mangles astral characters
// for the tokenizer; going through UTF-16 keeps emoji/codepoints intact.)
static std::string jstring_to_utf8(JNIEnv * env, jstring s) {
    if (!s) return "";
    jsize len = env->GetStringLength(s);
    const jchar * chars = env->GetStringChars(s, nullptr);
    if (!chars) return "";
    std::string out;
    out.reserve((size_t) len * 3);
    for (jint i = 0; i < len; i++) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len) {
            uint32_t lo = chars[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                i++;
            }
        }
        if (cp < 0x80) {
            out.push_back((char) cp);
        } else if (cp < 0x800) {
            out.push_back((char) (0xC0 | (cp >> 6)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back((char) (0xE0 | (cp >> 12)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        } else {
            out.push_back((char) (0xF0 | (cp >> 18)));
            out.push_back((char) (0x80 | ((cp >> 12) & 0x3F)));
            out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char) (0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(s, chars);
    return out;
}

static llama_model * g_model = nullptr;
static llama_context * g_ctx = nullptr;
static common_chat_templates_ptr g_templates;
static std::mutex g_mutex;
static std::atomic<bool> g_stop{false};
static bool g_initialized = false;
static std::string g_loaded_path;
static int g_ctx_size = 0;
static int g_last_prompt_tokens = 0;
static int g_last_completion_tokens = 0;
static int g_last_error = 0;

extern "C" JNIEXPORT jint JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeInit(JNIEnv * env, jobject thiz, jstring jlibDir, jstring jlogPath) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_initialized) return 0;
    g_log_file = jstring_to_utf8(env, jlogPath);
    llama_log_set(llama_jni_log, nullptr);
    std::string dir = jstring_to_utf8(env, jlibDir);
    ggml_backend_load_all_from_path(dir.c_str());
    {
        std::string names;
        size_t nreg = ggml_backend_reg_count();
        for (size_t i = 0; i < nreg; i++) {
            auto * reg = ggml_backend_reg_get(i);
            if (!names.empty()) names += ",";
            names += ggml_backend_reg_name(reg);
        }
        LOGI("backends (%zu): %s", nreg, names.c_str());
        std::lock_guard<std::mutex> lock(g_log_mutex);
        g_logs.push_back("backends (" + std::to_string(nreg) + ") from " + dir + ": " + names);
        while (g_logs.size() > 120) g_logs.pop_front();
    }
    llama_backend_init();
    g_initialized = true;
    LOGI("llama_jni initialized (backends from %s)", dir.c_str());
    return 0;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeLoad(JNIEnv * env, jobject thiz, jstring jpath, jint nThreads, jint nCtx) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_initialized) return 3;
    if (g_model) return 4;
    std::string path = jstring_to_utf8(env, jpath);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    g_model = llama_model_load_from_file(path.c_str(), mparams);
    if (!g_model) {
        LOGE("load attempt 1 (auto/mmap) failed, retrying with LLAMA_LOAD_MODE_NONE");
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
        g_model = llama_model_load_from_file(path.c_str(), mparams);
    }
    if (!g_model) {
        LOGE("failed to load model: %s", path.c_str());
        return 1;
    }

    int train_ctx = llama_model_n_ctx_train(g_model);
    int use_ctx = nCtx;
    if (use_ctx <= 0) use_ctx = train_ctx > 0 ? train_ctx : 4096;
    if (train_ctx > 0 && use_ctx > train_ctx) use_ctx = train_ctx;

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = (uint32_t) use_ctx;
    cparams.n_batch = 512;
    cparams.n_ubatch = 128;
    int th = nThreads > 0 ? nThreads : 4;
    cparams.n_threads = th;
    cparams.n_threads_batch = th;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (!g_ctx) {
        LOGE("failed to init context");
        llama_model_free(g_model);
        g_model = nullptr;
        return 2;
    }

    g_templates = common_chat_templates_init(g_model, "");
    g_ctx_size = use_ctx;
    g_stop = false;
    g_last_prompt_tokens = 0;
    g_last_completion_tokens = 0;
    g_loaded_path = path;
    LOGI("loaded %s ctx=%d threads=%d", path.c_str(), use_ctx, th);
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeUnload(JNIEnv * env, jobject thiz) {
    (void) env; (void) thiz;
    std::lock_guard<std::mutex> lock(g_mutex);
    g_stop = true;
    g_templates.reset();
    if (g_ctx) { llama_free(g_ctx); g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    g_loaded_path.clear();
    g_ctx_size = 0;
    g_last_prompt_tokens = 0;
    g_last_completion_tokens = 0;
    LOGI("unloaded");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeIsLoaded(JNIEnv * env, jobject thiz) {
    (void) env; (void) thiz;
    return (g_model && g_ctx) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeLoadedPath(JNIEnv * env, jobject thiz) {
    (void) thiz;
    return env->NewStringUTF(g_loaded_path.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeStop(JNIEnv * env, jobject thiz) {
    (void) env; (void) thiz;
    g_stop = true;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeLastCounts(JNIEnv * env, jobject thiz) {
    (void) thiz;
    jintArray arr = env->NewIntArray(2);
    if (!arr) return nullptr;
    jint vals[2] = { g_last_prompt_tokens, g_last_completion_tokens };
    env->SetIntArrayRegion(arr, 0, 2, vals);
    return arr;
}

static bool build_msgs(JNIEnv * env, jobjectArray jroles, jobjectArray jcontents, std::vector<common_chat_msg> & msgs) {
    if (!jroles || !jcontents) return false;
    jsize n = env->GetArrayLength(jroles);
    if (n <= 0 || env->GetArrayLength(jcontents) != n) return false;
    msgs.clear();
    msgs.reserve((size_t) n);
    for (jint i = 0; i < n; i++) {
        auto role_obj = env->GetObjectArrayElement(jroles, i);
        auto content_obj = env->GetObjectArrayElement(jcontents, i);
        common_chat_msg m;
        m.role = jstring_to_utf8(env, (jstring) role_obj);
        m.content = jstring_to_utf8(env, (jstring) content_obj);
        if (role_obj) env->DeleteLocalRef(role_obj);
        if (content_obj) env->DeleteLocalRef(content_obj);
        msgs.push_back(std::move(m));
    }
    return true;
}

static size_t utf8_valid_prefix(const std::string & s) {
    size_t i = 0;
    size_t last = 0;
    while (i < s.size()) {
        unsigned char c = (unsigned char) s[i];
        size_t need = 0;
        if (c < 0x80) need = 1;
        else if ((c >> 5) == 0x6) need = 2;
        else if ((c >> 4) == 0xE) need = 3;
        else if ((c >> 3) == 0x1E) need = 4;
        else break;
        if (i + need > s.size()) break;
        bool ok = true;
        for (size_t j = 1; j < need; j++) {
            if (((unsigned char) s[i + j] & 0xC0) != 0x80) { ok = false; break; }
        }
        if (!ok) break;
        i += need;
        last = i;
    }
    return last;
}

static bool run_generate_locked(
        JNIEnv * env,
        const std::vector<common_chat_msg> & msgs,
        float temp, float topP, int topK, int maxTokens, int seed,
        const std::function<void(const std::string &)> & onPiece,
        std::string & out) {
    (void) env;
    g_last_error = 0;
    common_chat_templates_inputs inputs;
    inputs.messages = msgs;
    inputs.add_generation_prompt = true;
    inputs.use_jinja = true;
    inputs.enable_thinking = false;

    std::string prompt;
    try {
        auto params = common_chat_templates_apply(g_templates.get(), inputs);
        prompt = params.prompt.str();
    } catch (...) {
        LOGE("chat template apply failed");
        g_last_error = 1;
        return false;
    }
    if (prompt.empty()) { g_last_error = 1; return false; }

    llama_memory_clear(llama_get_memory(g_ctx), false);

    std::vector<llama_token> tokens = common_tokenize(g_ctx, prompt, false, true);
    int limit = maxTokens > 0 ? maxTokens : 512;
    int max_prompt = g_ctx_size - limit - 16;
    if (max_prompt < 256) max_prompt = 256;
    if ((int) tokens.size() > max_prompt) {
        g_last_error = 2;
        LOGE("prompt too long: %zu tokens > max %d for ctx %d", tokens.size(), max_prompt, g_ctx_size);
        return false;
    }
    if (tokens.empty()) { g_last_error = 1; return false; }
    g_last_prompt_tokens = (int) tokens.size();

    common_batch batch(g_ctx);
    int pos = 0;
    const int BATCH = 512;
    for (int i = 0; i < (int) tokens.size(); i += BATCH) {
        int cur = std::min((int) tokens.size() - i, BATCH);
        batch.clear();
        for (int j = 0; j < cur; j++) {
            bool last = (i + j == (int) tokens.size() - 1);
            batch.add(tokens[i + j], pos++, 0, last);
        }
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            LOGE("prompt decode failed");
            g_last_error = 3;
            return false;
        }
    }

    common_params_sampling sp;
    sp.temp = temp;
    sp.top_p = topP;
    sp.top_k = topK;
    if (seed >= 0) sp.seed = (uint32_t) seed;
    sp.min_keep = 1;

    struct common_sampler * smpl = common_sampler_init(g_model, sp);
    if (!smpl) { g_last_error = 4; return false; }

    const struct llama_vocab * vocab = llama_model_get_vocab(g_model);
    out.clear();
    int completed = 0;
    g_stop = false;

    for (int step = 0; step < limit; step++) {
        if (g_stop.load()) break;
        llama_token id = common_sampler_sample(smpl, g_ctx, -1, false);
        common_sampler_accept(smpl, id, true);
        if (llama_vocab_is_eog(vocab, id)) break;
        std::string piece = common_token_to_piece(g_ctx, id);
        out += piece;
        completed++;
        if (onPiece) onPiece(piece);
        batch.clear();
        batch.add(id, pos++, 0, true);
        if (llama_process(g_ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) break;
    }

    common_sampler_free(smpl);
    g_last_completion_tokens = completed;
    LOGI("generated %d tokens (prompt %d)", completed, g_last_prompt_tokens);
    return true;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeGenerate(
        JNIEnv * env, jobject thiz,
        jobjectArray jroles, jobjectArray jcontents,
        jfloat temp, jfloat topP, jint topK, jint maxTokens, jint seed) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_ctx || !g_templates) {
        LOGE("generate called with no model loaded");
        return nullptr;
    }
    std::vector<common_chat_msg> msgs;
    if (!build_msgs(env, jroles, jcontents, msgs)) return nullptr;
    std::string out;
    std::function<void(const std::string &)> noPiece;
    if (!run_generate_locked(env, msgs, temp, topP, topK, maxTokens, seed, noPiece, out)) return nullptr;
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeGenerateStream(
        JNIEnv * env, jobject thiz,
        jobjectArray jroles, jobjectArray jcontents,
        jfloat temp, jfloat topP, jint topK, jint maxTokens, jint seed,
        jobject cb) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_model || !g_ctx || !g_templates || !cb) return -1;
    std::vector<common_chat_msg> msgs;
    if (!build_msgs(env, jroles, jcontents, msgs)) return -1;

    jclass cbCls = env->GetObjectClass(cb);
    if (!cbCls) return -1;
    jmethodID mid = env->GetMethodID(cbCls, "onToken", "(Ljava/lang/String;)V");
    if (!mid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cbCls);
        return -1;
    }

    std::string pending;
    auto emitPiece = [&](const std::string & piece) {
        pending += piece;
        size_t valid = utf8_valid_prefix(pending);
        if (valid == 0) return;
        std::string chunk = pending.substr(0, valid);
        pending.erase(0, valid);
        jstring js = env->NewStringUTF(chunk.c_str());
        if (js) {
            env->CallVoidMethod(cb, mid, js);
            env->DeleteLocalRef(js);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            g_stop = true;
        }
    };

    std::string full;
    bool ok = run_generate_locked(env, msgs, temp, topP, topK, maxTokens, seed, emitPiece, full);

    if (!pending.empty()) {
        jstring js = env->NewStringUTF(pending.c_str());
        if (js) {
            env->CallVoidMethod(cb, mid, js);
            env->DeleteLocalRef(js);
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    env->DeleteLocalRef(cbCls);
    return ok ? 0 : -1;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeLastLog(JNIEnv * env, jobject thiz) {
    (void) thiz;
    std::string joined;
    {
        std::lock_guard<std::mutex> lock(g_log_mutex);
        for (size_t i = 0; i < g_logs.size(); i++) {
            if (i) joined += "\n";
            joined += g_logs[i];
        }
    }
    return env->NewStringUTF(joined.c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_narusya_phonebridge_LlamaEngine_nativeLastErrorCode(JNIEnv * env, jobject thiz) {
    (void) env; (void) thiz;
    return g_last_error;
}
