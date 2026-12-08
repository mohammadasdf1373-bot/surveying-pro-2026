#include <jni.h>
#include <dwg.h>
extern "C" {
#include <bits.h>
#include <out_dxf.h>
}
#include <cstdio>
#include <string>

namespace {
jstring toJava(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_surveyingpro_dwg_NativeDwgBridge_convertDwg(
    JNIEnv* env, jclass, jstring inputValue, jstring outputValue) {
    if (inputValue == nullptr || outputValue == nullptr) {
        return toJava(env, "{\"ok\":false,\"error\":\"empty_path\"}");
    }
    const char* inputChars = env->GetStringUTFChars(inputValue, nullptr);
    if (inputChars == nullptr) return toJava(env, "{\"ok\":false,\"error\":\"jni_input_error\"}");
    const char* outputChars = env->GetStringUTFChars(outputValue, nullptr);
    if (outputChars == nullptr) {
        env->ReleaseStringUTFChars(inputValue, inputChars);
        return toJava(env, "{\"ok\":false,\"error\":\"jni_output_error\"}");
    }
    const std::string inputPath(inputChars);
    const std::string outputPath(outputChars);
    env->ReleaseStringUTFChars(inputValue, inputChars);
    env->ReleaseStringUTFChars(outputValue, outputChars);

    Dwg_Data data{};
    const int readError = dwg_read_file(inputPath.c_str(), &data);
    if (readError >= DWG_ERR_CRITICAL) {
        dwg_free(&data);
        return toJava(env, std::string("{\"ok\":false,\"read_error\":") +
            std::to_string(readError) + ",\"write_error\":-1}");
    }

    FILE* output = std::fopen(outputPath.c_str(), "wb");
    if (output == nullptr) {
        dwg_free(&data);
        return toJava(env, "{\"ok\":false,\"error\":\"output_open_failed\"}");
    }

    Bit_Chain chain{};
    chain.fh = output;
    chain.version = data.header.version;
    chain.from_version = data.header.version;
    chain.codepage = data.header.codepage;
    chain.opts = data.opts;
    const int writeError = dwg_write_dxf(&chain, &data);
    const int closeError = std::fclose(output);
    const bool ok = writeError < DWG_ERR_CRITICAL && closeError == 0;
    if (!ok) std::remove(outputPath.c_str());
    dwg_free(&data);

    return toJava(env, std::string("{\"ok\":") + (ok ? "true" : "false") +
        ",\"read_error\":" + std::to_string(readError) +
        ",\"write_error\":" + std::to_string(writeError) + "}");
}
