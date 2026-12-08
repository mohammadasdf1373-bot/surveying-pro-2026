#include <jni.h>
#include <dwg.h>
#include <dwg_api.h>
#include <cstdint>
#include <string>

namespace {
jstring toJava(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_dwg_NativeDwgBridge_openDwg(JNIEnv* env, jclass, jstring pathValue) {
    if (pathValue == nullptr) return toJava(env, "{\"ok\":false,\"error\":\"empty_path\"}");
    const char* rawPath = env->GetStringUTFChars(pathValue, nullptr);
    if (rawPath == nullptr) return toJava(env, "{\"ok\":false,\"error\":\"jni_string_error\"}");
    const std::string path(rawPath);
    env->ReleaseStringUTFChars(pathValue, rawPath);

    Dwg_Data data{};
    const int error = dwg_read_file(path.c_str(), &data);
    const bool ok = error < DWG_ERR_CRITICAL;
    std::uint64_t layers = 0;
    if (ok && data.object != nullptr) {
        for (BITCODE_BL i = 0; i < data.num_objects; ++i) {
            if (data.object[i].fixedtype == DWG_TYPE_LAYER) ++layers;
        }
    }

    const unsigned long long entities = ok ? static_cast<unsigned long long>(data.num_entities) : 0ULL;
    const unsigned long long layerCount = static_cast<unsigned long long>(layers);
    const std::string result =
        std::string("{\"ok\":") + (ok ? "true" : "false") +
        ",\"error_code\":" + std::to_string(static_cast<unsigned int>(error)) +
        ",\"entity_count\":" + std::to_string(entities) +
        ",\"layer_count\":" + std::to_string(layerCount) + "}";

    dwg_free(&data);
    return toJava(env, result);
}
